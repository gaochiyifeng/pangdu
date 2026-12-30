package cn.pocket.assistant.core

import org.json.JSONObject

/** Relay declarations, never inferred from a model name or an unrelated provider. */
data class ModelContextLimits(val total: Int?, val input: Int?, val output: Int?) {
    companion object {
        fun read(row: JSONObject): ModelContextLimits {
            // Some relays expose the same limits in multiple fields. Respect the tighter
            // declaration and never use the ambiguous generation parameter "max_tokens".
            val records = listOfNotNull(row, row.optJSONObject("capabilities"), row.optJSONObject("metadata"))
            fun value(vararg names: String): Int? = records.mapNotNull { record ->
                names.mapNotNull { name ->
                    val raw = record.opt(name)
                    when (raw) {
                        is Number -> raw.toInt().takeIf { it > 0 && it.toDouble() == raw.toDouble() }
                        is String -> raw.trim().toIntOrNull()?.takeIf { it > 0 }
                        else -> null
                    }
                }.minOrNull()
            }.minOrNull()
            return ModelContextLimits(value("context_window", "context_length", "contextWindow", "contextLength"),
                value("max_input_tokens", "inputTokenLimit", "input_token_limit", "maxInputTokens"),
                value("max_output_tokens", "outputTokenLimit", "output_token_limit", "maxOutputTokens"))
        }
        fun stored(model: ModelInfo): ModelContextLimits {
            val metadata = runCatching { read(JSONObject(model.metadata)) }.getOrNull()
            // v0.009 copied an input-only declaration into contextWindow. An independent
            // stored total must survive partial metadata, including after a restart.
            val legacyInputCopy = model.inputTokenLimit == null && metadata?.total == null &&
                metadata?.input != null && model.contextWindow == metadata.input
            fun tighter(stored: Int?, declared: Int?) =
                listOfNotNull(stored?.takeIf { it > 0 }, declared).minOrNull()
            return ModelContextLimits(tighter(model.contextWindow.takeUnless { legacyInputCopy }, metadata?.total),
                tighter(model.inputTokenLimit, metadata?.input), tighter(model.outputTokenLimit, metadata?.output))
        }
    }
}
