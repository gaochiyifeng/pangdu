package cn.pocket.assistant.context

import org.json.JSONObject

/** Stored inside the encrypted conversation state, never a mutable per-provider default. */
data class ConversationModelOptions(
    val context: ContextOptions = ContextOptions(),
    val effort: String = "auto",
    val thinking: String? = null,
    val thinkingBudget: Int? = null
) {
    fun toJson() = JSONObject().put("window", context.manualContextWindow)
        .put("autoSummarize", context.autoSummarize).put("compactionPercent", context.compactionPercent).put("effort", effort)
        .put("thinking", thinking).put("thinkingBudget", thinkingBudget)

    companion object {
        fun modelKey(connectionId: String, modelId: String) = "${connectionId.length}:$connectionId$modelId"
        fun fromJson(value: JSONObject): ConversationModelOptions {
            val window = value.optInt("window", 0).takeIf { it in ContextBudget.MIN_MANUAL_CONTEXT..ContextBudget.MAX_MANUAL_CONTEXT }
            return ConversationModelOptions(ContextOptions(window, value.optBoolean("autoSummarize", true),
                value.optInt("compactionPercent", 82).coerceIn(50, 95)),
                value.optString("effort", "auto").take(80),
                value.optString("thinking").takeIf { it.isNotBlank() && it != "null" }?.take(80),
                value.optInt("thinkingBudget", 0).takeIf { it > 0 })
        }
    }
}

data class ContextSummarySnapshot(
    val conversationId: String,
    val routeKey: String,
    val prefixCount: Int,
    val prefixDigest: String,
    val summary: String,
    val envelopeBudget: Int
) {
    fun toJson() = JSONObject().put("version", 1).put("conversationId", conversationId)
        .put("routeKey", routeKey).put("prefixCount", prefixCount).put("prefixDigest", prefixDigest)
        .put("summary", summary).put("envelopeBudget", envelopeBudget)

    companion object {
        fun fromJson(value: JSONObject): ContextSummarySnapshot? {
            if (value.optInt("version") != 1) return null
            val record = ContextSummarySnapshot(value.optString("conversationId"), value.optString("routeKey"),
                value.optInt("prefixCount"), value.optString("prefixDigest"), value.optString("summary"), value.optInt("envelopeBudget"))
            return record.takeIf { it.conversationId.isNotBlank() && it.routeKey.isNotBlank() && it.prefixCount > 0 &&
                it.prefixDigest.matches(Regex("[0-9a-f]{64}")) && it.envelopeBudget in 1..4096 && it.summary.length <= 32_768 }
        }
    }
}
