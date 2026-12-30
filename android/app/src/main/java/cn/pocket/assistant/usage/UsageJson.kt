package cn.pocket.assistant.usage

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.util.Currency

internal object UsageJson {
    fun money(value: Money): JSONObject = JSONObject().put("amount", value.amount.toPlainString()).put("currency", value.currency)
    fun readMoney(value: JSONObject): Money = Money(BigDecimal(value.getString("amount")), value.getString("currency"))
    fun price(p: PriceRule): JSONObject = JSONObject().put("connection", p.connectionId).put("model", p.modelId ?: JSONObject.NULL)
        .put("currency", p.currency).put("input", p.inputPerMillion.toPlainString()).put("output", p.outputPerMillion.toPlainString())
        .put("cache_read", p.cacheReadPerMillion?.toPlainString() ?: JSONObject.NULL).put("cache_write", p.cacheWritePerMillion?.toPlainString() ?: JSONObject.NULL)
        .put("source_kind", p.sourceKind).put("source_label", p.sourceLabel).put("imported_at", p.importedAt)
        .put("source_updated_at", p.sourceUpdatedAt ?: JSONObject.NULL).put("connection_scope", p.connectionScope ?: JSONObject.NULL)
        .put("estimation_unavailable_reason", p.estimationUnavailableReason ?: JSONObject.NULL)
        .put("source_url", p.sourceUrl ?: JSONObject.NULL).put("applied_multiplier", p.appliedMultiplier?.toPlainString() ?: JSONObject.NULL)
        .put("multiplier_basis", p.multiplierBasis ?: JSONObject.NULL)
        .put("conditional_pricing", p.conditionalPricing ?: JSONObject.NULL)
        .put("billing_model", p.billingModelId ?: JSONObject.NULL).put("model_mapping_source", p.modelMappingSource ?: JSONObject.NULL)
        .put("cache_write_semantics", p.cacheWriteSemantics)
    fun readPrice(p: JSONObject): PriceRule = PriceRule(p.getString("connection"), text(p, "model"), p.getString("currency"),
        BigDecimal(p.getString("input")), BigDecimal(p.getString("output")), text(p, "cache_read")?.let(::BigDecimal), text(p, "cache_write")?.let(::BigDecimal),
        sourceKind = text(p, "source_kind") ?: "manual", sourceLabel = text(p, "source_label") ?: "手动设置",
        importedAt = number(p, "imported_at") ?: 0, sourceUpdatedAt = number(p, "source_updated_at"),
        connectionScope = text(p, "connection_scope"), estimationUnavailableReason = text(p, "estimation_unavailable_reason"),
        sourceUrl = text(p, "source_url"), appliedMultiplier = text(p, "applied_multiplier")?.let(::BigDecimal), multiplierBasis = text(p, "multiplier_basis"),
        conditionalPricing = text(p, "conditional_pricing"), billingModelId = text(p, "billing_model"), modelMappingSource = text(p, "model_mapping_source"),
        cacheWriteSemantics = text(p, "cache_write_semantics") ?: "unspecified")
    fun usage(u: ApiUsage): JSONObject = JSONObject().put("input", u.inputTokens ?: JSONObject.NULL).put("output", u.outputTokens ?: JSONObject.NULL)
        .put("cache_read", u.cacheReadTokens ?: JSONObject.NULL).put("cache_write", u.cacheWriteTokens ?: JSONObject.NULL)
        .put("reasoning", u.reasoningTokens ?: JSONObject.NULL).put("total", u.totalTokens ?: JSONObject.NULL)
        .put("ordinary", u.uncachedInputTokens ?: JSONObject.NULL).put("tool_input", u.toolInputTokens ?: JSONObject.NULL)
        .put("reported_cost", u.reportedCost?.let(::money) ?: JSONObject.NULL).put("source", u.source)
        .put("response_id", u.responseId ?: JSONObject.NULL).put("reported_model", u.reportedModel ?: JSONObject.NULL)
        .put("evidence", JSONObject(u.evidence)).put("notes", JSONArray(u.notes))
    fun readUsage(u: JSONObject): ApiUsage {
        val evidence = u.optJSONObject("evidence") ?: JSONObject()
        val notes = u.optJSONArray("notes") ?: JSONArray()
        return ApiUsage(number(u,"input"), number(u,"output"), number(u,"cache_read"), number(u,"cache_write"), number(u,"reasoning"), number(u,"total"),
            number(u,"ordinary"), number(u,"tool_input"), u.optJSONObject("reported_cost")?.let(::readMoney), u.getString("source"), text(u,"response_id"), text(u,"reported_model"),
            evidence.keys().asSequence().associateWith { evidence.getString(it) }, (0 until notes.length()).map { notes.getString(it) })
    }
    fun ticket(t: UsageTicket): JSONObject = JSONObject().put("id",t.id).put("started_at",t.startedAt).put("platform",t.platformId)
        .put("connection",t.connectionId).put("connection_name",t.connectionName).put("origin",t.endpointOrigin)
        .put("model",t.modelId).put("protocol",t.protocol).put("purpose",t.purpose).put("price",t.priceSnapshot?.let(::price) ?: JSONObject.NULL)
        .put("conversation_id", t.conversationId ?: JSONObject.NULL).put("task_id", t.taskId ?: JSONObject.NULL)
        .put("request_context", JSONObject().put("effort", t.requestContext.reasoningEffort ?: JSONObject.NULL)
            .put("service_tier", t.requestContext.serviceTier).put("has_images", t.requestContext.hasImages))
        .put("reference_price", t.referencePriceSnapshot?.let(::price) ?: JSONObject.NULL)
    fun readTicket(t: JSONObject): UsageTicket = UsageTicket(t.getString("id"), t.getLong("started_at"), t.getString("platform"),t.getString("connection"),
        t.getString("connection_name"),t.getString("origin"),t.getString("model"),t.getString("protocol"),t.getString("purpose"),t.optJSONObject("price")?.let(::readPrice),
        text(t, "conversation_id"), text(t, "task_id"), t.optJSONObject("request_context")?.let {
            PriceRequestContext(text(it, "effort"), it.optString("service_tier", "default"), it.optBoolean("has_images", false))
        } ?: PriceRequestContext(), t.optJSONObject("reference_price")?.let(::readPrice))
    fun entry(e: UsageEntry): JSONObject = JSONObject().put("ticket",ticket(e.ticket)).put("usage",usage(e.usage)).put("outcome",e.outcome)
        .put("elapsed_ms", e.elapsedMillis ?: JSONObject.NULL)
        .put("cost",cost(e.cost))
    fun cost(c: CostAssessment) = JSONObject().put("kind",c.kind).put("money",c.money?.let(::money) ?: JSONObject.NULL).put("note",c.note).put("partial",c.partial)
    fun readCost(c: JSONObject): CostAssessment {
        val kind = c.getString("kind"); require(kind in setOf("upstream","estimated","unknown"))
        return CostAssessment(kind,c.optJSONObject("money")?.let(::readMoney),c.getString("note"),c.optBoolean("partial",false))
    }
    fun readEntry(e: JSONObject): UsageEntry {
        val c = e.getJSONObject("cost")
        val kind = c.getString("kind"); require(kind in setOf("upstream","estimated","unknown"))
        return UsageEntry(readTicket(e.getJSONObject("ticket")),readUsage(e.getJSONObject("usage")),e.getString("outcome"),
            readCost(c), number(e, "elapsed_ms")?.also { require(it >= 0) })
    }
    fun archive(a:UsageArchive):JSONObject = JSONObject().put("platform",a.platformId).put("connection",a.connectionId).put("name",a.connectionName)
        .put("origin",a.endpointOrigin).put("model",a.modelId).put("summary",summary(a.summary))
        .put("conversation_id", a.conversationId ?: JSONObject.NULL).put("day_bucket", a.dayBucket ?: JSONObject.NULL).put("day_zone", a.dayZone ?: JSONObject.NULL)
        .put("elapsed_total_ms", a.elapsedTotalMillis).put("measured_requests", a.measuredRequests)
    fun readArchive(a:JSONObject)=UsageArchive(a.getString("platform"),a.getString("connection"),a.getString("name"),a.getString("origin"),a.getString("model"),readSummary(a.getJSONObject("summary")),
        text(a, "conversation_id"), text(a, "day_bucket"), text(a, "day_zone"), number(a, "elapsed_total_ms") ?: 0,
        (number(a, "measured_requests") ?: 0).also { require(it in 0..Int.MAX_VALUE) }.toInt())
    private fun token(t:TokenSummary)=JSONObject().put("known",t.known).put("unknown",t.unknownRequests)
    private fun readToken(t:JSONObject)=TokenSummary(t.getLong("known"),t.getInt("unknown")).also{require(it.known>=0&&it.unknownRequests>=0)}
    private fun summary(s:UsageSummary)=JSONObject().put("requests",s.requests).put("input",token(s.input)).put("output",token(s.output)).put("total",token(s.total))
        .put("cache_read",token(s.cacheRead)).put("cache_write",token(s.cacheWrite)).put("reasoning",token(s.reasoning))
        .put("costs",JSONObject().apply{s.costs.forEach{(currency,c)->put(currency,JSONObject().put("upstream",c.upstream.toPlainString()).put("estimated",c.estimated.toPlainString()).put("upstream_requests",c.upstreamRequests).put("estimated_requests",c.estimatedRequests))}})
        .put("unknown_cost",s.unknownCostRequests).put("incomplete",s.incompleteRequests).put("partial_cost",s.partialCostRequests)
    private fun readSummary(s:JSONObject):UsageSummary {
        val costs=s.getJSONObject("costs")
        val result=UsageSummary(s.getInt("requests"),readToken(s.getJSONObject("input")),readToken(s.getJSONObject("output")),readToken(s.getJSONObject("total")),
            readToken(s.getJSONObject("cache_read")),readToken(s.getJSONObject("cache_write")),readToken(s.getJSONObject("reasoning")),
            costs.keys().asSequence().associateWith { key ->
                Currency.getInstance(key)
                val c=costs.getJSONObject(key)
                CurrencySummary(BigDecimal(c.getString("upstream")),BigDecimal(c.getString("estimated")),c.getInt("upstream_requests"),c.getInt("estimated_requests"))
                    .also{require(it.upstream.signum()>=0&&it.estimated.signum()>=0&&it.upstreamRequests>=0&&it.estimatedRequests>=0)
                        require(listOf(it.upstream,it.estimated).all{amount->amount.scale() in -18..18&&amount.precision()<=80})}
            },
            s.getInt("unknown_cost"),s.getInt("incomplete"),s.optInt("partial_cost",0))
        require(result.requests>=0&&result.unknownCostRequests in 0..result.requests&&result.incompleteRequests in 0..result.requests)
        require(result.partialCostRequests in 0..result.requests)
        require(listOf(result.input,result.output,result.total,result.cacheRead,result.cacheWrite,result.reasoning).all{it.unknownRequests<=result.requests})
        return result
    }
    private fun number(obj: JSONObject,key:String):Long? = if (!obj.has(key)||obj.isNull(key)) null else BigDecimal(obj.get(key).toString()).longValueExact()
    private fun text(obj: JSONObject,key:String):String? = if (!obj.has(key)||obj.isNull(key)) null else obj.getString(key)
}
