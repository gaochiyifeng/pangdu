package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Currency
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Rate per million tokens. Only manual rules treat a null cache rate as the ordinary input rate. */
data class PriceRule(
    val connectionId: String,
    val modelId: String? = null,
    val currency: String,
    val inputPerMillion: BigDecimal,
    val outputPerMillion: BigDecimal,
    val cacheReadPerMillion: BigDecimal? = null,
    val cacheWritePerMillion: BigDecimal? = null,
    val sourceKind: String = "manual",
    val sourceLabel: String = "手动设置",
    val importedAt: Long = 0,
    val sourceUpdatedAt: Long? = null,
    val connectionScope: String? = null,
    val estimationUnavailableReason: String? = null,
    val sourceUrl: String? = null,
    val appliedMultiplier: BigDecimal? = null,
    val multiplierBasis: String? = null,
    /** Validated source price fields, retained with each request to evaluate only applicable rules. */
    val conditionalPricing: String? = null,
    val billingModelId: String? = null,
    val modelMappingSource: String? = null,
    val cacheWriteSemantics: String = "unspecified"
) {
    init {
        require(connectionId.isNotBlank() && connectionId.length <= 180)
        require(modelId == null || (modelId.isNotBlank() && modelId.length <= 180))
        require(currency == currency.uppercase()); Currency.getInstance(currency)
        listOf(inputPerMillion, outputPerMillion, cacheReadPerMillion, cacheWritePerMillion).forEach { v ->
            require(v == null || (v.signum() >= 0 && v.precision() <= 30 && v.scale() in 0..12 && v <= BigDecimal("1000000000000"))) { "单价必须是非负十进制数，最多 12 位小数。" }
        }
        require(sourceKind in setOf("manual", "sub2api", "litellm", "upstream", "sub2api_default")) { "价格来源类型无效。" }
        require(sourceLabel.isNotBlank() && sourceLabel.length <= 180 && sourceLabel.none(Char::isISOControl)) { "价格来源名称须为 1 到 180 字且不含控制字符。" }
        // Milliseconds since the Unix epoch, bounded to the end of year 9999. Zero means not recorded.
        require(importedAt in 0..253402300799999L) { "价格导入时间无效。" }
        require(sourceUpdatedAt == null || sourceUpdatedAt in 0..253402300799999L) { "价格源更新时间无效。" }
        require(connectionScope == null || connectionScope.matches(Regex("[0-9a-f]{64}"))) { "价格连接标识无效。" }
        require(estimationUnavailableReason == null || (estimationUnavailableReason.isNotBlank() && estimationUnavailableReason.length <= 500 && estimationUnavailableReason.none(Char::isISOControl))) { "价格限制说明须为 1 到 500 字且不含控制字符。" }
        require(sourceUrl == null || (sourceUrl.startsWith("https://") && sourceUrl.length <= 500 && sourceUrl.none(Char::isISOControl)))
        require(appliedMultiplier == null || (appliedMultiplier.signum() >= 0 && appliedMultiplier <= BigDecimal("1000000000000") && appliedMultiplier.scale() in -12..18 && appliedMultiplier.precision() <= 30))
        require(multiplierBasis == null || (multiplierBasis.length <= 180 && multiplierBasis.none(Char::isISOControl)))
        require(conditionalPricing == null || conditionalPricing.length <= 32_768)
        require(billingModelId == null || billingModelId.length in 1..180 && billingModelId.none(Char::isISOControl))
        require(modelMappingSource == null || modelMappingSource.length in 1..500 && modelMappingSource.none(Char::isISOControl))
        require(cacheWriteSemantics in setOf("unspecified", "not_separately_billed"))
    }
}

/** Credential-bound identifier only: neither the original API key nor full URL is persisted. */
object PriceScope {
    fun forConnection(connection: Connection): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("pangdu.price-scope.v1".toByteArray(Charsets.UTF_8))
        for (value in listOf(connection.id, connection.baseUrl, connection.apiKey)) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

data class UsageTicket(
    val id: String,
    val startedAt: Long,
    val platformId: String,
    val connectionId: String,
    val connectionName: String,
    val endpointOrigin: String,
    val modelId: String,
    val protocol: String,
    val purpose: String,
    val priceSnapshot: PriceRule?,
    val conversationId: String? = null,
    val taskId: String? = null,
    val requestContext: PriceRequestContext = PriceRequestContext(),
    val referencePriceSnapshot: PriceRule? = null
)

data class CostAssessment(val kind: String, val money: Money? = null, val note: String, val partial: Boolean = false)
data class UsageEntry(val ticket: UsageTicket, val usage: ApiUsage, val outcome: String, val cost: CostAssessment, val elapsedMillis: Long? = null)

object UsageAccounting {
    fun cost(ticket: UsageTicket, usage: ApiUsage): CostAssessment {
        val primary = cost(usage, ticket.priceSnapshot, ticket.requestContext)
        if (primary.money != null) return primary
        val fallback = ticket.referencePriceSnapshot ?: return primary.copy(note = "${ticket.modelId}：${primary.note}")
        val reference = cost(usage, fallback, ticket.requestContext)
        return if (reference.money == null) primary else reference.copy(note = "原规则未能估价（${primary.note}）；另用内置目录参考，不代表商家分组价。${reference.note}")
    }
    fun cost(usage: ApiUsage, price: PriceRule?, requestContext: PriceRequestContext = PriceRequestContext()): CostAssessment {
        usage.reportedCost?.let { return CostAssessment("upstream", it, "上游明确报告金额与币种；不等同于最终账单。") }
        if (usage.evidence.keys.any { it.startsWith("invalid.") }) return unknown("上游用量字段冲突或无效，保留原始字段，未估算费用。")
        if (price?.cacheWriteSemantics == "not_separately_billed" && (usage.cacheWriteTokens ?: 0) > 0)
            return unknown("此参考价卡不单独计缓存写入，但上游返回了非零写入用量；需核对商家计费语义。")
        val normalized = if (price?.cacheWriteSemantics == "not_separately_billed" && usage.evidence.containsKey("derived.cache_write_absent"))
            usage.copy(cacheWriteTokens = 0, evidence = usage.evidence - "derived.cache_write_absent") else usage
        val full = strictCost(normalized, price, requestContext)
        if (full.money != null && normalized.evidence.containsKey("derived.cache_read_default") && price?.cacheReadPerMillion?.compareTo(price.inputPerMillion)?.let { it != 0 } == true)
            return full.copy(partial = true, note = "基础参考估算：缓存命中量未返回，输入按未命中价，可能高估。${full.note}")
        if (full.money != null || price == null || price.sourceKind !in setOf("sub2api_default", "litellm")) return full
        // A reference estimate may expose a documented assumption; never silently alter merchant
        // or manual billing rules and never repair conflicting/malformed usage by inventing zeros.
        if (!normalized.source.startsWith("CHAT_COMPLETIONS") && !normalized.source.startsWith("RESPONSES")) return full
        val assumptions = mutableListOf<String>()
        var reference = normalized
        if (reference.cacheReadTokens == null || reference.evidence.containsKey("derived.cache_read_default")) {
            reference = reference.copy(cacheReadTokens = 0)
            assumptions += "未返回缓存命中量，输入暂按未命中价；可能高估"
        }
        if (reference.evidence.containsKey("derived.cache_write_absent")) {
            reference = reference.copy(cacheWriteTokens = 0, evidence = reference.evidence - "derived.cache_write_absent")
            assumptions += "不含未返回的单独缓存写入费用"
        }
        if (assumptions.isEmpty()) return full
        val base = strictCost(reference, price, requestContext)
        return if (base.money == null) full else base.copy(partial = true, note = "基础参考估算（非商家实扣）：${assumptions.joinToString("；")}。${base.note}")
    }
    private fun strictCost(usage: ApiUsage, price: PriceRule?, requestContext: PriceRequestContext): CostAssessment {
        if (price == null) return unknown("价格待匹配：目录缺少此型号，上游未报告明确费用。")
        price.estimationUnavailableReason?.let { return unknown("价格来源：${price.sourceLabel}；无法本地估价：$it") }
        if (price.conditionalPricing != null) return ConditionalPricing.cost(usage, price, requestContext)
        val input = usage.inputTokens ?: return unknown("完整输入用量未知，无法估价。")
        val output = usage.outputTokens ?: return unknown("完整输出用量未知，无法估价。")
        if (usage.totalTokens != null && usage.totalTokens != input + output) return unknown("上游总量与分项不一致，未估算费用。")
        if (price.sourceKind != "manual") {
            if (price.cacheReadPerMillion == null && usage.cacheReadTokens != 0L) return unknown("价格来源：${price.sourceLabel}；缺少缓存读取单价，且用量未明确为零，无法估价。")
            if (price.cacheWritePerMillion == null && usage.cacheWriteTokens != 0L) return unknown("价格来源：${price.sourceLabel}；缺少缓存写入单价，且用量未明确为零，无法估价。")
        }
        var amount = price.inputPerMillion.multiply(BigDecimal.valueOf(input))
            .add(price.outputPerMillion.multiply(BigDecimal.valueOf(output)))
        val cacheReadRate = price.cacheReadPerMillion ?: price.inputPerMillion
        val cacheWriteRate = price.cacheWritePerMillion ?: price.inputPerMillion
        if (input > 0 && usage.evidence.containsKey("derived.cache_write_absent") && cacheWriteRate.compareTo(price.inputPerMillion) != 0)
            return unknown("缓存写入用量未返回，但写入与普通输入单价不同，费用待核对。")
        for ((tokens, rate) in listOf(usage.cacheReadTokens to cacheReadRate, usage.cacheWriteTokens to cacheWriteRate)) {
            if (rate.compareTo(price.inputPerMillion) != 0) {
                if (tokens == null || tokens > input) return unknown("缓存分项缺失或异常，无法按不同缓存单价估算。")
                amount = amount.add(rate.subtract(price.inputPerMillion).multiply(BigDecimal.valueOf(tokens)))
            }
        }
        if (usage.cacheReadTokens != null && usage.cacheWriteTokens != null && usage.cacheReadTokens + usage.cacheWriteTokens > input) return unknown("缓存分项超过输入，无法估价。")
        if (amount.signum() < 0) return unknown("用量分项不一致，无法估价。")
        val cacheNote = when {
            price.sourceKind == "manual" -> "空缺缓存价按普通输入价。"
            price.cacheReadPerMillion == null || price.cacheWritePerMillion == null -> "缺少缓存单价的分项已确认用量为零。"
            else -> "缓存按来源单价分别计算。"
        }
        return CostAssessment("estimated", Money(amount.movePointLeft(6), price.currency),
            "价格来源：${price.sourceLabel}。按请求开始时单价估算；${cacheNote}未包含缓存存储时间、阶梯、工具和其他额外收费。")
    }
    private fun unknown(note: String) = CostAssessment("unknown", note = note)

    fun summarize(entries: List<UsageEntry>): UsageSummary {
        fun counter(value: (ApiUsage) -> Long?): TokenSummary {
            val values = entries.map { value(it.usage) }
            return TokenSummary(values.filterNotNull().sum(), values.count { it == null })
        }
        val costs = entries.filter { it.cost.money != null }.groupBy { it.cost.money!!.currency }.mapValues { (_, rows) ->
            CurrencySummary(
                rows.filter { it.cost.kind == "upstream" }.fold(BigDecimal.ZERO) { sum, e -> sum.add(e.cost.money!!.amount) },
                rows.filter { it.cost.kind == "estimated" }.fold(BigDecimal.ZERO) { sum, e -> sum.add(e.cost.money!!.amount) },
                rows.count { it.cost.kind == "upstream" }, rows.count { it.cost.kind == "estimated" })
        }
        return UsageSummary(entries.size, counter { it.inputTokens }, counter { it.outputTokens }, counter { it.totalTokens },
            counter { it.cacheReadTokens }, counter { it.cacheWriteTokens }, counter { it.reasoningTokens }, costs,
            entries.count { it.cost.money == null }, entries.count { it.outcome != "completed" }, entries.count { it.cost.partial })
    }

    fun combine(values: List<UsageSummary>): UsageSummary {
        fun token(select:(UsageSummary)->TokenSummary):TokenSummary = TokenSummary(values.fold(0L){n,v->Math.addExact(n,select(v).known)},values.sumOf{select(it).unknownRequests})
        val currencies=values.flatMap{it.costs.keys}.toSet().associateWith { currency ->
            val rows=values.mapNotNull{it.costs[currency]}
            CurrencySummary(rows.fold(BigDecimal.ZERO){n,v->n.add(v.upstream)},rows.fold(BigDecimal.ZERO){n,v->n.add(v.estimated)},rows.sumOf{it.upstreamRequests},rows.sumOf{it.estimatedRequests})
        }
        return UsageSummary(values.sumOf{it.requests},token{it.input},token{it.output},token{it.total},token{it.cacheRead},token{it.cacheWrite},token{it.reasoning},currencies,
            values.sumOf{it.unknownCostRequests},values.sumOf{it.incompleteRequests},values.sumOf{it.partialCostRequests})
    }
}

data class TokenSummary(val known: Long, val unknownRequests: Int)
data class CurrencySummary(val upstream: BigDecimal, val estimated: BigDecimal, val upstreamRequests: Int, val estimatedRequests: Int)
data class UsageSummary(
    val requests: Int, val input: TokenSummary, val output: TokenSummary, val total: TokenSummary,
    val cacheRead: TokenSummary, val cacheWrite: TokenSummary, val reasoning: TokenSummary,
    val costs: Map<String, CurrencySummary>, val unknownCostRequests: Int, val incompleteRequests: Int, val partialCostRequests: Int = 0
)

data class UsageArchive(val platformId:String,val connectionId:String,val connectionName:String,val endpointOrigin:String,val modelId:String,val summary:UsageSummary,
    val conversationId: String? = null, val dayBucket: String? = null, val dayZone: String? = null,
    val elapsedTotalMillis: Long = 0, val measuredRequests: Int = 0) {
    init {
        require((dayBucket == null) == (dayZone == null))
        if (dayBucket != null) { LocalDate.parse(dayBucket); ZoneId.of(dayZone) }
        require(elapsedTotalMillis >= 0 && measuredRequests in 0..summary.requests)
    }
    val key:String get()=listOf(platformId,connectionId,endpointOrigin,modelId,conversationId.orEmpty(),dayBucket.orEmpty(),dayZone.orEmpty()).joinToString("\u0000")
    fun bounds(): Pair<Long, Long>? = dayBucket?.let {
        val day = LocalDate.parse(it); val zone = ZoneId.of(dayZone)
        day.atStartOfDay(zone).toInstant().toEpochMilli() to day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    fun dateIn(zone: ZoneId): LocalDate? = bounds()?.let { (start, end) ->
        val first = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        first.takeIf { it == Instant.ofEpochMilli(end - 1).atZone(zone).toLocalDate() }
    }
    companion object {
        fun from(entry:UsageEntry, zone:ZoneId = ZoneId.systemDefault())=entry.ticket.let{UsageArchive(it.platformId,it.connectionId,it.connectionName,it.endpointOrigin,it.modelId,UsageAccounting.summarize(listOf(entry)),
            it.conversationId, Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate().toString(), zone.id,
            entry.elapsedMillis ?: 0, if(entry.elapsedMillis != null) 1 else 0)}
    }
}
data class UsageGroup(val archive:UsageArchive,val recentEntries:List<UsageEntry>)
fun UsageLedgerState.groups():List<UsageGroup> {
    val recent=entries.groupBy{UsageArchive.from(it).key}
    val older=archives.associateBy{it.key}
    return (recent.keys+older.keys).map { key ->
        val rows=recent[key].orEmpty()
        val descriptor=rows.lastOrNull()?.let { UsageArchive.from(it) } ?: older.getValue(key)
        UsageGroup(descriptor.copy(summary=UsageAccounting.combine(listOfNotNull(older[key]?.summary,rows.takeIf{it.isNotEmpty()}?.let(UsageAccounting::summarize)))),rows)
    }
}
fun UsageLedgerState.summary():UsageSummary=withReassessments().let { UsageAccounting.combine(listOf(UsageAccounting.summarize(it.entries))+it.archives.map{a->a.summary}) }
