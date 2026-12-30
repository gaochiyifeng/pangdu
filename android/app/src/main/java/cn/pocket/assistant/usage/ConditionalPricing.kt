package cn.pocket.assistant.usage

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

data class PriceRequestContext(
    val reasoningEffort: String? = null,
    val serviceTier: String = "default",
    val hasImages: Boolean = false
) {
    init {
        require(reasoningEffort == null || reasoningEffort.matches(Regex("[A-Za-z0-9_.:-]{1,128}")))
        require(serviceTier.matches(Regex("[A-Za-z0-9_-]{1,40}")))
    }
}

/** Source fields use USD/token; stored base rates already include the group/user multiplier once. */
internal object ConditionalPricing {
    private val million = BigDecimal("1000000")
    private val thresholdPattern = Regex("_above_([0-9]+)(k)?_tokens")
    private class Missing(message: String) : RuntimeException(message)
    private fun unknown(note: String) = CostAssessment("unknown", note = "费用待核对：$note")

    fun capture(row: JSONObject, lite: Boolean): String {
        val selected = JSONObject()
        row.keys().asSequence().filter { key -> key.contains("cost") || key.contains("price") || key.contains("multiplier") ||
            key in setOf("intervals", "long_context_input_token_threshold", "long_context_threshold_inclusive", "long_context_pricing_enabled", "litellm_provider")
        }.forEach { selected.put(it, row.get(it)) }
        return JSONObject().put("schema", if (lite) "catalog" else "channel").put("prices", selected).toString().also {
            require(it.length <= 32_768) { "条件价卡过大" }
        }
    }

    fun cost(usage: ApiUsage, price: PriceRule, context: PriceRequestContext): CostAssessment = try {
        evaluate(usage, price, context)
    } catch (e: Missing) { unknown(e.message ?: "当前条件价格缺失") }
      catch (_: Exception) { unknown("条件价卡或用量格式无效，未猜测金额") }

    private fun evaluate(u: ApiUsage, p: PriceRule, c: PriceRequestContext): CostAssessment {
        val input = u.inputTokens ?: throw Missing("完整输入用量缺失")
        val output = u.outputTokens ?: throw Missing("完整输出用量缺失")
        if (u.totalTokens != null && u.totalTokens != input + output) throw Missing("上游总量与分项不一致")
        val data = JSONObject(p.conditionalPricing!!)
        val lite = data.getString("schema") == "catalog"
        val row = data.getJSONObject("prices")
        val factor = p.appliedMultiplier ?: BigDecimal.ONE
        fun converted(v: BigDecimal) = v.multiply(million).multiply(factor)
        val sourceTier = u.evidence["response.service_tier"] ?: c.serviceTier
        val tier = when (sourceTier.lowercase()) { "default", "standard", "auto" -> ""; "fast" -> "priority"; else -> sourceTier.lowercase() }
        val keys = row.keys().asSequence().toList()
        val notes = mutableListOf<String>()
        var effective = row
        var contextTier = 0L
        val enabled = row.optBoolean("long_context_pricing_enabled", true)
        val intervals = row.optJSONArray("intervals")
        if (intervals != null && intervals.length() > 0) {
            val matching = (0 until intervals.length()).map { intervals.getJSONObject(it) }.filter { interval ->
                val min = long(interval, "min_tokens") ?: 0L
                val max = long(interval, "max_tokens")
                val count = if (enabled) input else 1L
                count > min && (max == null || count <= max)
            }
            if (matching.size > 1) throw Missing("多个上下文价格区间重叠")
            matching.singleOrNull()?.let { interval ->
                effective = JSONObject(row.toString())
                for ((key, multiplier) in listOf("input_price" to "input_multiplier", "output_price" to "output_multiplier",
                    "cache_read_price" to "cache_read_multiplier", "cache_write_price" to "cache_write_multiplier", "cache_write_1h_price" to "cache_write_multiplier")) {
                    val explicit = decimal(interval, key)
                    val scaled = decimal(interval, multiplier)?.let { m -> decimal(row, key)?.multiply(m) }
                    (explicit ?: scaled)?.let { effective.put(key, it.toPlainString()) }
                }
                if (interval.has("cache_write_price") && !interval.has("cache_write_1h_price")) effective.put("cache_write_1h_price", interval.get("cache_write_price"))
                if (interval.has("per_request_price")) effective.put("per_request_price", interval.get("per_request_price"))
                notes += "按命中的上下文区间"
            }
        } else if (lite && enabled) {
            val thresholds = keys.mapNotNull { thresholdPattern.find(it)?.let { match ->
                match.groupValues[1].toLongOrNull()?.times(if (match.groupValues[2] == "k") 1000 else 1)
            } }.distinct()
            val inclusive = row.optBoolean("long_context_threshold_inclusive", row.optString("litellm_provider") == "xai")
            contextTier = thresholds.filter { if (inclusive) input >= it else input > it }.maxOrNull() ?: 0
        }
        var inputMultiplier = BigDecimal.ONE
        var outputMultiplier = BigDecimal.ONE
        val explicitThreshold = long(row, "long_context_input_token_threshold")
        if (enabled && intervals?.length().let { it == null || it == 0 } && explicitThreshold != null && explicitThreshold > 0 &&
            (if (row.optBoolean("long_context_threshold_inclusive", row.optString("litellm_provider") == "xai")) input >= explicitThreshold else input > explicitThreshold)) {
            inputMultiplier = decimal(row, "long_context_input_cost_multiplier")?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
            outputMultiplier = decimal(row, "long_context_output_cost_multiplier")?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
            notes += "长上下文整次倍率"
        }
        var serviceMultiplier = BigDecimal.ONE
        if (!lite && tier.isNotEmpty()) {
            serviceMultiplier = decimal(row, when (tier) { "priority" -> "fast_multiplier"; "flex" -> "flex_multiplier"; else -> "${tier}_multiplier" })
                ?: throw Missing("未提供服务档 $tier 的价格")
        }
        fun rate(key: String, base: BigDecimal?, outputRate: Boolean = false): BigDecimal? {
            var selectedThreshold = 0L
            var value = if (lite) {
                val suffix = if (tier.isNotEmpty()) "_$tier" else ""
                val pattern = Regex("^${Regex.escape(key)}_above_([0-9]+)(k)?_tokens${Regex.escape(suffix)}$")
                val inclusive = row.optBoolean("long_context_threshold_inclusive", row.optString("litellm_provider") == "xai")
                val tieredKey = if (!enabled) null else keys.mapNotNull { candidate -> pattern.matchEntire(candidate)?.let { match ->
                    val threshold = match.groupValues[1].toLongOrNull()?.times(if (match.groupValues[2] == "k") 1000 else 1) ?: return@let null
                    if (if (inclusive) input >= threshold else input > threshold) candidate to threshold else null
                } }.maxByOrNull { it.second }
                selectedThreshold = tieredKey?.second ?: 0L
                val chosen = tieredKey?.first?.let { decimal(effective, it) } ?: decimal(effective, key + suffix)
                if (tier.isNotEmpty() && chosen == null && base != null) throw Missing("未提供服务档 $tier 的 $key 单价")
                chosen?.let(::converted) ?: base
            } else decimal(effective, key)?.let(::converted) ?: base
            // Explicit above-threshold rates already include the uplift.
            val alreadyTiered = selectedThreshold > 0
            if (!alreadyTiered) value = value?.multiply(if (outputRate) outputMultiplier else inputMultiplier)
            return value
        }
        val inputRate = rate(if (lite) "input_cost_per_token" else "input_price", p.inputPerMillion)!!
        val outputRate = rate(if (lite) "output_cost_per_token" else "output_price", p.outputPerMillion, true)!!
        val readRate = rate(if (lite) "cache_read_input_token_cost" else "cache_read_price", p.cacheReadPerMillion)
        val writeRate = rate(if (lite) "cache_creation_input_token_cost" else "cache_write_price", p.cacheWritePerMillion)
        val ttl1h = rate(if (lite) "cache_creation_input_token_cost_above_1hr" else "cache_write_1h_price", null)
        val ttl12h = if (lite) rate("cache_creation_input_token_cost_above_12hr", null) else null
        // Legacy OpenAI-compatible APIs omit this optional field. That is only harmless
        // when every applicable cache-write rate is the ordinary input rate.
        if (input > 0 && u.evidence.containsKey("derived.cache_write_absent") &&
            listOfNotNull(writeRate, ttl1h, ttl12h).any { it.compareTo(inputRate) != 0 })
            throw Missing("缓存写入用量未返回，但写入与普通输入单价不同")
        fun cacheCount(count: Long?, rate: BigDecimal?, label: String): Long {
            if (count != null) return count.also { if (it > input) throw Missing("$label 用量超过输入") }
            if (rate != null && rate.compareTo(inputRate) == 0) return 0 // same price, split does not change the amount
            throw Missing("$label 用量未返回")
        }
        val read = cacheCount(u.cacheReadTokens, readRate, "缓存读取")
        val write = cacheCount(u.cacheWriteTokens, writeRate, "缓存写入")
        if (read + write > input) throw Missing("缓存分项超过总输入")
        fun priced(tokens: Long, rate: BigDecimal?, name: String): BigDecimal = if (tokens == 0L) BigDecimal.ZERO else
            (rate ?: throw Missing("$name 单价缺失")).multiply(BigDecimal.valueOf(tokens))
        var amount = priced(input - read - write, inputRate, "输入").add(priced(output, outputRate, "输出"))
            .add(priced(read, readRate, "缓存读取"))
        val reasoningRate = if (lite) decimal(row, "output_cost_per_reasoning_token")?.let(::converted) else null
        if (reasoningRate != null && reasoningRate.compareTo(outputRate) != 0) {
            val reasoning = u.reasoningTokens ?: throw Missing("独立推理单价需要推理Token分项")
            if (reasoning > output) throw Missing("推理Token超过输出")
            amount = amount.add(reasoningRate.subtract(outputRate).multiply(BigDecimal.valueOf(reasoning)))
        }
        val ttlRate = ttl1h ?: ttl12h
        if (write > 0 && ttlRate != null && (writeRate == null || ttlRate.compareTo(writeRate) != 0)) {
            val longTtlKey = if (ttl1h != null) "usage.cache_creation.ephemeral_1h_input_tokens" else
                u.evidence.keys.firstOrNull { it.endsWith("cache_write_tokens_details.ttl_12h_tokens") }
            val shortTtlKey = if (ttl1h != null) "usage.cache_creation.ephemeral_5m_input_tokens" else
                u.evidence.keys.firstOrNull { it.endsWith("cache_write_tokens_details.ttl_30m_tokens") }
            val longCount = longTtlKey?.let { u.evidence[it]?.toLongOrNull() }
            val shortCount = shortTtlKey?.let { u.evidence[it]?.toLongOrNull() }
            if (longCount == null || shortCount == null || longCount < 0 || shortCount < 0 || longCount + shortCount != write)
                throw Missing("缓存写入TTL分项缺失或合计不符")
            amount = amount.add(priced(shortCount, writeRate, "短TTL写入")).add(priced(longCount, ttlRate, "长TTL写入"))
            notes += "缓存TTL分档"
        } else amount = amount.add(priced(write, writeRate, "缓存写入"))
        if (c.hasImages && keys.any { it in setOf("image_input_price", "input_cost_per_image_token", "input_cost_per_image") })
            throw Missing("本次含图片，独立图片计价用量未完整返回")
        val serverSearch = u.evidence["usage.server_tool_use.web_search_requests"]?.toLongOrNull() ?: 0L
        if (serverSearch > 0) throw Missing("本次调用上游搜索工具，需补充搜索计价档位")
        decimal(effective, "per_request_price")?.let { amount = amount.add(it.multiply(million).multiply(factor)); notes += "按次收费" }
        val effortRates = row.optJSONObject("reasoning_effort_multipliers")
        if (effortRates != null && effortRates.length() > 0) {
            val effort = u.evidence["response.reasoning_effort"] ?: c.reasoningEffort
            if (effort == null && effortRates.keys().asSequence().any { decimal(effortRates, it)?.compareTo(BigDecimal.ONE) != 0 })
                throw Missing("本次实际推理档位未知，无法应用档位倍率")
            val multiplier = effort?.let { decimal(effortRates, it) } ?: BigDecimal.ONE
            amount = amount.multiply(multiplier)
            if (multiplier.compareTo(BigDecimal.ONE) != 0) notes += "推理档位倍率${multiplier.toPlainString()}"
        }
        amount = amount.multiply(serviceMultiplier).movePointLeft(6)
        if (contextTier > 0) notes += "输入超过${contextTier}Token"
        if (tier.isNotEmpty()) notes += "服务档$tier"
        return CostAssessment("estimated", Money(amount, p.currency), "${p.sourceLabel}；${(notes + "输入/输出/缓存分项，无重复累计").joinToString("；")}。参考金额，商家实扣以账单为准。")
    }

    private fun long(row: JSONObject, key: String): Long? = decimal(row, key)?.let {
        runCatching { it.longValueExact() }.getOrElse { throw Missing("$key 必须为整数") }
    }
    private fun decimal(row: JSONObject, key: String): BigDecimal? {
        if (!row.has(key) || row.isNull(key)) return null
        return UsageParser.decimal(row.opt(key)) ?: throw Missing("$key 价格无效")
    }
}
