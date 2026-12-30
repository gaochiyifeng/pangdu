package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Protocol
import org.json.JSONObject
import java.math.BigDecimal
import java.util.Currency

data class Money(val amount: BigDecimal, val currency: String) {
    init { require(amount.signum() >= 0 && amount.precision() <= 40 && amount.scale() in -12..18); require(currency == currency.uppercase()); Currency.getInstance(currency) }
}

/** Counts are provider counts, never character estimates. Normalized input/output include their subsets. */
data class ApiUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val totalTokens: Long? = null,
    val uncachedInputTokens: Long? = null,
    val toolInputTokens: Long? = null,
    val reportedCost: Money? = null,
    val source: String = "unknown",
    val responseId: String? = null,
    val reportedModel: String? = null,
    val evidence: Map<String, String> = emptyMap(),
    val notes: List<String> = emptyList()
) {
    val hasTokenUsage: Boolean get() = listOf(inputTokens, outputTokens, totalTokens, cacheReadTokens, cacheWriteTokens, reasoningTokens, uncachedInputTokens, toolInputTokens).any { it != null }
    init { require(listOf(inputTokens, outputTokens, totalTokens, cacheReadTokens, cacheWriteTokens, reasoningTokens, uncachedInputTokens, toolInputTokens).all { it == null || it in 0..MAX_TOKENS }) }
    companion object {
        const val MAX_TOKENS = 1_000_000_000_000L
        fun unknown(protocol: Protocol) = ApiUsage(source = protocol.name, notes = listOf("未获得可用用量，不能视为零消耗。"))
    }
}

/** Bad billing metadata must never discard an otherwise usable assistant response. */
object UsageParser {
    fun parse(protocol: Protocol, body: JSONObject): ApiUsage = try { decode(protocol, body) }
    catch (_: Exception) { ApiUsage.unknown(protocol).copy(notes = listOf("上游用量字段异常，已保留聊天结果；用量未知。")) }

    private fun decode(protocol: Protocol, body: JSONObject): ApiUsage {
        val prefix = if (protocol == Protocol.GEMINI) "usageMetadata" else "usage"
        val u = body.optJSONObject(prefix) ?: return ApiUsage.unknown(protocol).copy(reportedCost = cost(body, null)?.first)
        val evidence = linkedMapOf<String, String>()
        val notes = mutableListOf<String>()
        fun count(obj: JSONObject?, key: String, path: String = "$prefix.$key"): Long? {
            val raw = obj?.opt(key)
            if (raw == null || raw == JSONObject.NULL) return null
            val parsed = if (raw is Number) decimal(raw)?.let { runCatching { it.longValueExact() }.getOrNull() } else null
            if (parsed == null || parsed !in 0..ApiUsage.MAX_TOKENS) { notes += "$path 无效，按未知记录。"; evidence["invalid.$path"] = "invalid count"; return null }
            evidence[path] = parsed.toString()
            return parsed
        }
        var input: Long? = null
        var output: Long? = null
        var cacheRead: Long? = null
        var cacheWrite: Long? = null
        var reasoning: Long? = null
        var ordinary: Long? = null
        var toolInput: Long? = null
        var total: Long? = null
        when (protocol) {
            Protocol.CHAT_COMPLETIONS, Protocol.RESPONSES -> {
                val responses = protocol == Protocol.RESPONSES
                val i = if (responses) "input_tokens" else "prompt_tokens"
                val o = if (responses) "output_tokens" else "completion_tokens"
                input = count(u, i); output = count(u, o)
                val inputDetails = u.optJSONObject("${i}_details")
                cacheRead = if (!responses && input != null && inputDetails?.has("cached_tokens") != true) 0L
                    else count(inputDetails, "cached_tokens", "$prefix.${i}_details.cached_tokens")
                if (!responses && input != null && inputDetails?.has("cached_tokens") != true)
                    evidence["derived.cache_read_default"] = "Chat Completions optional cached_tokens defaults to 0"
                // DeepSeek miss counts are ordinary input, never cache creation. Both wire forms
                // may be present; disagreement invalidates estimation instead of double counting.
                val hit = count(u, "prompt_cache_hit_tokens")
                val miss = count(u, "prompt_cache_miss_tokens")
                if (u.has("prompt_cache_hit_tokens") || u.has("prompt_cache_miss_tokens")) {
                    val detailedRead = count(inputDetails, "cached_tokens", "$prefix.${i}_details.cached_tokens")
                    val resolvedHit = hit ?: detailedRead
                    val conflict = hit != null && detailedRead != null && hit != detailedRead ||
                        resolvedHit != null && miss != null && input != null && resolvedHit + miss != input ||
                        input != null && (miss?.let { it > input } == true || hit?.let { it > input } == true)
                    if (conflict) {
                        evidence["invalid.cache_split_conflict"] = "cache hit/miss disagrees with cached_tokens or total input"
                        notes += "缓存命中/未命中字段互相冲突，保留原始字段，停止费用估算。"
                        cacheRead = null
                    } else {
                        cacheRead = hit ?: if (miss != null && input != null) difference(input, miss) else detailedRead
                    }
                    evidence.remove("derived.cache_read_default")
                    evidence["schema.cache_hit_miss"] = "miss is uncached input, not cache write"
                }
                cacheWrite = if (inputDetails?.has("cache_write_tokens") == true) count(inputDetails, "cache_write_tokens", "$prefix.${i}_details.cache_write_tokens") else if (input != null) 0L else null
                if (inputDetails?.has("cache_write_tokens") != true && input != null)
                    evidence["derived.cache_write_absent"] = "not reported; zero is a compatibility default, not proof of no charged cache writes"
                val ttl = u.optJSONObject("${i}_details")?.optJSONObject("cache_write_tokens_details")
                count(ttl, "ttl_12h_tokens", "$prefix.${i}_details.cache_write_tokens_details.ttl_12h_tokens")
                count(ttl, "ttl_30m_tokens", "$prefix.${i}_details.cache_write_tokens_details.ttl_30m_tokens")
                reasoning = count(u.optJSONObject("${o}_details"), "reasoning_tokens", "$prefix.${o}_details.reasoning_tokens")
                total = count(u, "total_tokens") ?: sum(input, output)
                ordinary = difference(input, sum(cacheRead, cacheWrite))
                notes += "缓存已包含在输入中；推理已包含在输出中，不额外相加。"
            }
            Protocol.ANTHROPIC -> {
                ordinary = count(u, "input_tokens")
                cacheRead = count(u, "cache_read_input_tokens")
                cacheWrite = count(u, "cache_creation_input_tokens")
                count(u.optJSONObject("cache_creation"), "ephemeral_5m_input_tokens", "$prefix.cache_creation.ephemeral_5m_input_tokens")
                count(u.optJSONObject("cache_creation"), "ephemeral_1h_input_tokens", "$prefix.cache_creation.ephemeral_1h_input_tokens")
                count(u.optJSONObject("server_tool_use"), "web_search_requests", "$prefix.server_tool_use.web_search_requests")
                input = sum(ordinary, cacheRead, cacheWrite)
                output = count(u, "output_tokens")
                reasoning = count(u.optJSONObject("output_tokens_details"), "thinking_tokens", "$prefix.output_tokens_details.thinking_tokens")
                total = sum(input, output)
                notes += "Anthropic 总输入 = 普通输入 + 缓存读取 + 缓存写入；任一分项缺失则完整输入未知。"
            }
            Protocol.GEMINI -> {
                val prompt = count(u, "promptTokenCount")
                val candidates = count(u, "candidatesTokenCount")
                cacheRead = count(u, "cachedContentTokenCount")
                cacheWrite = 0L // Cache creation/storage is a separate Gemini API operation.
                reasoning = count(u, "thoughtsTokenCount")
                toolInput = count(u, "toolUsePromptTokenCount")
                total = count(u, "totalTokenCount")
                // Gemini and compatible gateways differ in whether tool-use prompts are separate.
                // Keep their count as metadata; add it only if reported total proves that relationship.
                if (reasoning == null && total != null && total == sum(prompt, candidates)) {
                    reasoning = 0; evidence["derived.thoughtsTokenCount"] = "total - prompt - candidates = 0"
                }
                input = prompt
                output = sum(candidates, reasoning)
                val baseTotal = sum(input, output)
                if (toolInput != null && toolInput > 0 && total == null) {
                    input = null
                    notes += "工具提示数量非零但上游未报告 total，无法确认它是否包含在 prompt；完整输入与总量未知，停止估价。"
                }
                if (toolInput != null && toolInput > 0 && total != null && total == sum(baseTotal, toolInput)) {
                    input = sum(prompt, toolInput)
                    evidence["derived.input_includes_separate_tool_prompt"] = "reported total = prompt + candidates + thoughts + tool prompt"
                }
                total = total ?: sum(input, output)
                ordinary = difference(input, cacheRead)
                notes += "Gemini 输出含 thoughts，缓存是 prompt 子集；工具提示只在上游 total 证明为独立分项时加到输入。缓存存储费用不由此响应统计。"
            }
        }
        if (input != null && cacheRead != null && cacheRead > input) { evidence["invalid.cache_read_exceeds_input"] = "true"; notes += "缓存读取大于输入，拒绝使用该分项估价。"; cacheRead = null; ordinary = null }
        if (input != null && cacheWrite != null && cacheWrite > input) { evidence["invalid.cache_write_exceeds_input"] = "true"; notes += "缓存写入大于输入，拒绝使用该分项估价。"; cacheWrite = null; ordinary = null }
        if (input != null && cacheRead != null && cacheWrite != null && cacheRead + cacheWrite > input) { evidence["invalid.cache_sum_exceeds_input"] = "true"; notes += "缓存分项超过总输入，分项无效。"; cacheRead = null; cacheWrite = null; ordinary = null }
        if (output != null && reasoning != null && reasoning > output) { notes += "推理分项超过总输出，分项无效。"; reasoning = null }
        val calculated = sum(input, output)
        if (total != null && calculated != null && total != calculated) notes += "上游 total 与分项合计不一致；保留上游 total，费用估算停用。"
        val money = cost(body, u, prefix)
        string(body, "service_tier")?.let { evidence["response.service_tier"] = it }
        (body.optJSONObject("reasoning")?.let { string(it, "effort") }
            ?: body.optJSONObject("output_config")?.let { string(it, "effort") })?.let { evidence["response.reasoning_effort"] = it }
        money?.let { evidence[it.second] = "${it.first.amount.toPlainString()} ${it.first.currency}" }
        if (evidence.isEmpty()) notes += "没有有效用量字段，不能视为零消耗。"
        return ApiUsage(input, output, cacheRead, cacheWrite, reasoning, total, ordinary, toolInput, money?.first,
            protocol.name + ":" + prefix, string(body, "id") ?: string(body, "responseId"), string(body, "model") ?: string(body, "modelVersion"), evidence, notes)
    }

    private fun cost(body: JSONObject, usage: JSONObject?, prefix:String="usage"): Pair<Money, String>? {
        // Explicit amount + ISO currency only. Never infer a currency from an undocumented numeric field.
        for ((obj, path) in listOf(usage to prefix, body to "response")) {
            if (obj == null) continue
            val nested = obj.optJSONObject("cost")
            val raw = nested?.opt("amount") ?: obj.opt("cost")
            if (raw !is Number && raw !is String) continue
            val currency = (nested?.opt("currency") ?: obj.opt("currency")) as? String ?: continue
            val money = runCatching { Money(decimal(raw) ?: error("invalid amount"), currency.uppercase()) }.getOrNull() ?: continue
            return money to "$path.cost+currency"
        }
        return null
    }
    internal fun decimal(raw: Any?): BigDecimal? = runCatching {
        val text = raw.toString()
        require(text.length <= 80)
        BigDecimal(text).also { require(it.signum() >= 0 && it.precision() <= 40 && it.scale() in -12..18) }
    }.getOrNull()
    private fun string(obj: JSONObject, key: String): String? = (obj.opt(key) as? String)?.takeIf { it.isNotBlank() }?.take(180)
    private fun sum(vararg values: Long?): Long? = if (values.any { it == null }) null else values.sumOf { it!! }.takeIf { it <= ApiUsage.MAX_TOKENS }
    private fun difference(a: Long?, b: Long?): Long? = if (a == null || b == null || a < b) null else a - b
}
