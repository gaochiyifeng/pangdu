package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal

data class PricingCatalog(
    val sourceLabel: String,
    val groups: List<PricingGroup>,
    val skipped: Int = 0,
    val notes: List<String> = emptyList()
)

/** Rules already include multiplier. The UI must not multiply them again. */
data class PricingGroup(
    val id: String,
    val label: String,
    val rules: List<PriceRule>,
    val multiplier: BigDecimal? = null,
    val notes: List<String> = emptyList()
)

class PricingCatalogException(message: String) : Exception(message)

/** Imports only published, explicit per-token schemas; never infers units from a number's size. */
object PricingCatalogParser {
    const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_RULES_PER_GROUP = 500
    private const val MAX_GROUPS = 200
    private val MILLION = BigDecimal("1000000")
    private val MAX_PRICE = BigDecimal("1000000000000")

    fun parse(
        text: String,
        connection: Connection,
        modelIds: Set<String>,
        sourceLabel: String,
        importedAt: Long = System.currentTimeMillis()
    ): PricingCatalog {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) throw PricingCatalogException("价格文件超过 8 MiB，未导入。")
        if (modelIds.isEmpty()) throw PricingCatalogException("请先同步当前连接的模型列表，再导入价格。")
        if (importedAt !in 0..253402300799999L) throw PricingCatalogException("导入时间无效。")
        checkDepth(text)
        val input = try {
            val tokener = JSONTokener(text.removePrefix("\uFEFF"))
            val value = tokener.nextValue()
            if (tokener.nextClean() != '\u0000') throw PricingCatalogException("价格 JSON 后存在额外内容，未导入。")
            value
        } catch (e: PricingCatalogException) { throw e }
        catch (_: Exception) { throw PricingCatalogException("价格文件不是有效 JSON；支持 sub2api 目录、模型广场和渠道定价 JSON。") }
        val root = unwrap(input)
        if (root is JSONObject && present(root, "currency") && root.optString("currency") != "USD") {
            throw PricingCatalogException("此价格文件声明了非 USD 币种，当前导入器不会将其转换或标成美元。")
        }
        val context = ParseContext(connection, modelIds, clean(sourceLabel, connection).ifBlank { "导入价格表" }, importedAt)
        // Optional explicit merchant export mapping. No prefix stripping, family fallback, chains,
        // or inferred V4.1 -> V4 mapping. The resulting rule stays credential-scoped.
        if (root is JSONObject && !root.has("groups") && !root.has("model_pricing")) {
            root.optJSONObject("model_aliases")?.let { aliases -> modelIds.forEach { requested ->
                val mapping = aliases.optJSONObject(requested) ?: return@forEach
                if (root.has(requested)) return@forEach
                val target = mapping.optString("billing_model_id")
                val source = mapping.optString("source")
                val version = mapping.optString("version")
                val row = root.optJSONObject(target)
                if (target.isBlank() || target.length > 180 || aliases.has(target) || row == null || source.isBlank() || version.isBlank() ||
                    source.length > 300 || version.length > 80 || (source+version+target).any(Char::isISOControl)) {
                    context.skipped++; return@forEach
                }
                context.explicitMappings[requested] = target to clean("导入价表显式映射：$source · 版本 $version（未验证商家实扣）",connection,500)
                root.put(requested,JSONObject(row.toString()))
            } }
        }
        val result = when {
            root is JSONObject && root.opt("groups") is JSONArray -> parsePlaza(root, context)
            root is JSONObject && root.opt("model_pricing") is JSONArray -> parseChannel(root.getJSONArray("model_pricing"), context)
            root is JSONArray -> parseChannel(root, context)
            root is JSONObject -> parseLiteLlm(root, context)
            else -> throw PricingCatalogException("未识别价格结构；需要以模型 ID 为键的目录，或 sub2api 模型广场／渠道 JSON。")
        }
        val notes = result.notes + listOf(
            "匹配当前连接完整型号；仅允许唯一的大小写拼写归一化并记录来源，不猜测型号代际、后缀或商家别名。",
            "价格单位已从 USD / token 转为 USD / 百万 token；导入结果用于本地估算，不等同于服务商最终账单。"
        ) + if (result.groups.isEmpty()) listOf("没有找到可导入的精确模型价格；请检查模型 ID 与文件来源。") else emptyList()
        return result.copy(sourceLabel = context.sourceLabel, skipped = context.skipped, notes = notes.distinct())
    }

    private class ParseContext(val connection: Connection, val modelIds: Set<String>, val sourceLabel: String, val importedAt: Long) {
        val scope = PriceScope.forConnection(connection)
        var skipped = 0
        var recognized = false
        val explicitMappings = mutableMapOf<String,Pair<String,String>>()
        fun requestId(model: String): String? = if (model in modelIds) model else modelIds.singleOrNull { it.equals(model, ignoreCase = true) }
        fun match(model: String): Boolean {
            if (requestId(model) == null || model.isBlank() || model.length > 180 || model.any(Char::isISOControl)) {
                skipped++
                return false
            }
            return true
        }
    }

    private fun unwrap(input: Any?): Any? {
        if (input !is JSONObject || !input.has("code")) return input
        val code = input.opt("code")?.toString()?.toBigDecimalOrNull()
        if (code == null || code.compareTo(BigDecimal.ZERO) != 0) throw PricingCatalogException("价格接口返回失败状态，未导入。")
        return input.opt("data") ?: throw PricingCatalogException("价格接口缺少 data 内容。")
    }

    private fun parseLiteLlm(root: JSONObject, context: ParseContext): PricingCatalog {
        val rules = linkedMapOf<String, PriceRule>()
        for (model in root.keys()) {
            if (model == "sample_spec") continue
            val row = root.optJSONObject(model) ?: continue
            if (!row.has("input_cost_per_token") && !row.has("output_cost_per_token")) continue
            context.recognized = true
            if (!context.match(model)) continue
            if (row.has("mode") && row.optString("mode") !in setOf("chat", "completion", "responses")) { context.skipped++; continue }
            // An exact source key wins over a spelling-normalized key; ambiguous case collisions
            // never select an arbitrary price from map iteration order.
            val requestId = context.requestId(model) ?: continue
            if (model != requestId && (root.has(requestId) || root.keys().asSequence().count { it.equals(model, true) } > 1)) continue
            val rule = makeRule(model, row, context, "litellm", "目录参考价 · ${context.sourceLabel}", BigDecimal.ONE, emptyList(), lite = true)
            if (rule == null) context.skipped++ else addRule(rules, model, rule)
        }
        if (!context.recognized) throw PricingCatalogException("未识别到 input_cost_per_token / output_cost_per_token，不能推测价格单位。")
        return PricingCatalog(context.sourceLabel, if (rules.isEmpty()) emptyList() else listOf(
            PricingGroup("catalog", "目录参考价", rules.values.toList(), notes = listOf("目录不含当前站点的分组／个人倍率和自定义价格。"))
        ), notes = listOf("这是目录参考价，未验证为当前站点售价；目录更新也不保证旧模型价格已更新。"))
    }

    private fun parsePlaza(root: JSONObject, context: ParseContext): PricingCatalog {
        val rows = root.getJSONArray("groups")
        if (rows.length() > MAX_GROUPS) throw PricingCatalogException("模型广场超过 200 个分组，请导出需要的分组后再导入。")
        val groups = mutableListOf<PricingGroup>()
        val seenGroups = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val group = rows.optJSONObject(i)
            if (group == null) { context.skipped++; continue }
            if (present(group, "currency") && group.optString("currency") != "USD") throw PricingCatalogException("分组声明了非 USD 币种，未导入此价格文件。")
            val id = group.opt("id")?.toString()?.takeIf { Regex("[0-9]{1,19}").matches(it) }
            if (id == null) { context.skipped++; continue }
            if (!seenGroups.add(id)) throw PricingCatalogException("价格表含重复分组 ID，无法安全选择。")
            val label = clean(group.optString("name", "分组 $id"), context.connection, 80).ifBlank { "分组 $id" }
            val modelRows = group.optJSONArray("models")
            if (modelRows == null) { context.skipped++; continue }
            val groupReasons = mutableListOf<String>()
            val multiplier = try {
                if (present(group, "user_rate_multiplier")) number(group, "user_rate_multiplier") else number(group, "rate_multiplier")
            } catch (_: InvalidPrice) { null }
            if (multiplier == null) groupReasons += "分组倍率缺失或无效，只有基础参考价"
            if (group.optBoolean("peak_rate_enabled", false)) groupReasons += "包含高峰时段倍率，当前版本无法按请求时点核算"
            val rules = linkedMapOf<String, PriceRule>()
            val duplicates = mutableSetOf<String>()
            for (j in 0 until modelRows.length()) {
                val modelRow = modelRows.optJSONObject(j)
                if (modelRow == null) { context.skipped++; continue }
                val model = modelRow.optString("name", "")
                if (!context.match(model)) continue
                if (model in duplicates) { context.skipped++; continue }
                if (rules.remove(model) != null) { duplicates += model; context.skipped += 2; continue }
                val price = modelRow.optJSONObject("pricing")
                // official_pricing is reference-only. Never silently substitute it for a missing site price.
                if (price == null) { context.skipped++; continue }
                val mode = price.optString("billing_mode", "token").ifBlank { "token" }
                if (mode != "token") { context.skipped++; continue }
                val reasons = groupReasons.toMutableList()
                if (present(modelRow, "time_pricing")) reasons += "包含模型分时定价，当前版本无法按请求时点核算"
                val effectivePrice = JSONObject(price.toString()).put("long_context_pricing_enabled", group.optBoolean("long_context_pricing_enabled", true))
                val rule = makeRule(model, effectivePrice, context, "sub2api", "sub2api 分组「$label」· ${context.sourceLabel}", multiplier ?: BigDecimal.ONE, reasons)
                if (rule == null) context.skipped++ else addRule(rules, model, rule.copy(
                    appliedMultiplier = multiplier,
                    multiplierBasis = when { multiplier == null -> "倍率未提供，仅展示基础参考价"; present(group, "user_rate_multiplier") -> "已应用个人倍率，替代分组倍率"; else -> "已应用分组倍率；未验证当前 Key 归属" }
                ))
            }
            if (rules.isNotEmpty()) groups += PricingGroup(id, label, rules.values.toList(), multiplier, listOf(
                "单价已应用此分组返回的个人倍率或默认倍率，请勿再次相乘。",
                "尚未验证该分组绑定当前 API Key；匿名广场通常不包含你的个人倍率或专属分组。",
                "official_pricing 仅为参考；缺失的站点 pricing 未用官方参考价替代。"
            ) + groupReasons)
        }
        return PricingCatalog(context.sourceLabel, groups, notes = listOf("请选择当前 API Key 对应的分组；模型广场展示不能证明该 Key 的实际计费规则。"))
    }

    private fun parseChannel(rows: JSONArray, context: ParseContext): PricingCatalog {
        val rules = linkedMapOf<String, PriceRule>()
        val duplicates = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i)
            if (row == null) { context.skipped++; continue }
            val models = row.optJSONArray("models")
            if (models == null) { context.skipped++; continue }
            context.recognized = true
            val mode = row.optString("billing_mode", "token").ifBlank { "token" }
            for (j in 0 until models.length()) {
                val model = models.optString(j, "")
                if (!context.match(model)) continue
                if (mode != "token" || model in duplicates) { context.skipped++; continue }
                if (rules.remove(model) != null) { duplicates += model; context.skipped += 2; continue }
                val rule = makeRule(model, row, context, "sub2api", "渠道基础参考价 · ${context.sourceLabel}", BigDecimal.ONE, emptyList())
                if (rule == null) context.skipped++ else addRule(rules, model, rule)
            }
        }
        if (!context.recognized) throw PricingCatalogException("渠道价格应包含 models 数组和按 token 计费字段。")
        return PricingCatalog(context.sourceLabel, if (rules.isEmpty()) emptyList() else listOf(
            PricingGroup("channel", "渠道基础参考价", rules.values.toList(), notes = listOf("未应用分组、用户或账号倍率。"))
        ), notes = listOf("渠道配置不是最终账单；精确同名的多张冲突价卡已跳过。"))
    }

    private fun makeRule(
        model: String, row: JSONObject, context: ParseContext, kind: String, label: String,
        multiplier: BigDecimal, inheritedReasons: List<String>, lite: Boolean = false
    ): PriceRule? {
      return try {
        if (present(row, "currency") && row.optString("currency") != "USD") return null
        val inputKey = if (lite) "input_cost_per_token" else "input_price"
        val outputKey = if (lite) "output_cost_per_token" else "output_price"
        val readKey = if (lite) "cache_read_input_token_cost" else "cache_read_price"
        val writeKey = if (lite) "cache_creation_input_token_cost" else "cache_write_price"
        val write1hKey = if (lite) "cache_creation_input_token_cost_above_1hr" else "cache_write_1h_price"
        val input = number(row, inputKey) ?: return null
        val output = number(row, outputKey) ?: return null
        val read = number(row, readKey)
        val write = number(row, writeKey)
        val write1h = number(row, write1hKey)
        val reasons = inheritedReasons.toMutableList()
        if (present(row, "intervals") && row.opt("intervals") !is JSONArray) reasons += "区间定价格式无法识别"
        if (present(row, "time_pricing")) reasons += "包含分时定价，当前版本无法按请求时点核算"
        val conditional = ConditionalPricing.capture(row, lite)
        fun converted(value: BigDecimal?): BigDecimal? = value?.multiply(MILLION)?.multiply(multiplier)?.let(::boundedPrice)
        val multiplierLabel = if (!lite && multiplier.compareTo(BigDecimal.ONE) != 0) " · 倍率 ${multiplier.stripTrailingZeros().toPlainString()}" else ""
        PriceRule(
            connectionId = context.connection.id, modelId = context.requestId(model), currency = "USD",
            inputPerMillion = converted(input)!!, outputPerMillion = converted(output)!!,
            cacheReadPerMillion = converted(read), cacheWritePerMillion = converted(write),
            sourceKind = kind, sourceLabel = clean(label + multiplierLabel, context.connection),
            importedAt = context.importedAt, sourceUpdatedAt = null, connectionScope = context.scope,
            estimationUnavailableReason = reasons.distinct().takeIf { it.isNotEmpty() }?.joinToString("；")?.let { clean(it, context.connection, 500) },
            appliedMultiplier = multiplier,
            multiplierBasis = if (lite) "目录基础价 × 1；不含商家倍率" else "基础价格已乘此倍率，不重复计算",
            conditionalPricing = conditional,
            billingModelId = context.explicitMappings[model]?.first ?: model,
            modelMappingSource = context.explicitMappings[model]?.second ?: if (context.requestId(model) != model) "唯一大小写拼写归一化；${context.sourceLabel}" else "精确型号；${context.sourceLabel}",
            cacheWriteSemantics = if (lite && row.optString("litellm_provider") == "deepseek") "not_separately_billed" else "unspecified"
        )
    } catch (_: InvalidPrice) { null }
      catch (_: IllegalArgumentException) { null }
    }

    private class InvalidPrice : RuntimeException()

    private fun addRule(rules: MutableMap<String, PriceRule>, model: String, rule: PriceRule) {
        if (rules.size >= MAX_RULES_PER_GROUP) throw PricingCatalogException("匹配到的有效价格超过 500 条；本次未导入，请缩小当前连接模型列表或价格文件。")
        rules[model] = rule
    }

    /** A redundant flat interval is representable; an actual price change or unrecognizable tier is not. */
    private fun hasNonFlatIntervals(row: JSONObject): Boolean {
        val intervals = row.optJSONArray("intervals") ?: return present(row, "intervals")
        try {
            for (i in 0 until intervals.length()) {
                val interval = intervals.optJSONObject(i) ?: return true
                if (present(interval, "per_request_price")) return true
                for (key in listOf("input_price", "output_price", "cache_write_price", "cache_write_1h_price", "cache_read_price")) {
                    val price = number(interval, key) ?: continue
                    val base = number(row, key) ?: return true
                    if (price.compareTo(base) != 0) return true
                }
                for (key in listOf("input_multiplier", "output_multiplier", "cache_write_multiplier", "cache_read_multiplier")) {
                    if (number(interval, key)?.compareTo(BigDecimal.ONE)?.let { it != 0 } == true) return true
                }
            }
        } catch (_: InvalidPrice) { return true }
        return false
    }

    /** Missing and zero remain distinct. Both JSON numbers and strict decimal strings are supported. */
    private fun number(row: JSONObject, key: String): BigDecimal? {
        if (!present(row, key)) return null
        val raw = row.opt(key)
        if (raw !is Number && raw !is String) throw InvalidPrice()
        val text = raw.toString()
        if (text.length > 80 || !Regex("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?").matches(text)) throw InvalidPrice()
        val n = try { BigDecimal(text) } catch (_: NumberFormatException) { throw InvalidPrice() }
        if (n.signum() < 0 || n.precision() > 30 || n.scale() !in -12..18 || n > MAX_PRICE) throw InvalidPrice()
        return n
    }

    private fun boundedPrice(value: BigDecimal): BigDecimal {
        val normalized = value.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
        if (normalized.signum() < 0 || normalized.precision() > 30 || normalized.scale() !in 0..12 || normalized > MAX_PRICE) throw InvalidPrice()
        return normalized
    }

    private fun present(row: JSONObject, key: String): Boolean = row.has(key) && !row.isNull(key)

    private fun clean(value: String, connection: Connection, limit: Int = 180): String {
        val redacted = if (connection.apiKey.isNotBlank()) value.replace(connection.apiKey, "[已隐藏]") else value
        return redacted.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(limit)
    }

    private fun checkDepth(value: String) {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in value) {
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> { depth++; if (depth > 40) throw PricingCatalogException("价格 JSON 嵌套过深，未导入。") }
                '}', ']' -> depth--
            }
        }
    }
}
