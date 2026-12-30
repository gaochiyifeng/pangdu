package cn.pocket.assistant.core

import org.json.JSONObject
import cn.pocket.assistant.usage.ApiUsage
import cn.pocket.assistant.attachments.AttachmentRef

enum class Protocol(val label: String) {
    CHAT_COMPLETIONS("OpenAI Chat Completions"),
    RESPONSES("OpenAI Responses"),
    ANTHROPIC("Anthropic Messages"),
    GEMINI("Gemini 原生")
}

data class Connection(
    val id: String,
    val platformId: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val protocol: Protocol,
    val modelsPath: String = "models",
    val effortMapping: Map<String, String> = emptyMap(),
    val maxOutputTokens: Int = 4096,
    val anthropicVersion: String = "2023-06-01",
    val chatTokenParameter: String = "max_tokens",
    val anthropicThinking: String? = null,
    val anthropicThinkingBudget: Int? = null,
    val streaming: Boolean = true
)

data class ModelInfo(
    val id: String,
    val name: String,
    val contextWindow: Int? = null,
    val metadata: String = "",
    val inputTokenLimit: Int? = null,
    val outputTokenLimit: Int? = null,
    val capabilitiesFetchedAtMillis: Long = 0
)

data class ToolCall(val id: String, val name: String, val arguments: String)
data class ToolSpec(val name: String, val description: String, val parameters: JSONObject)

/** Display-only provenance captured when starting a request. No key, URL or account data. */
data class ReplyModel(val vendor: String, val id: String, val name: String, val effort: String) {
    fun character(): String? {
        for (candidate in listOf(id, name)) {
            val match = family.find(candidate.lowercase())
            if (match != null) return match.groupValues[1]
        }
        return when (vendor.lowercase()) {
            "anthropic", "claude" -> "claude"
            "gemini" -> "gemini"
            else -> null
        }
    }
    private companion object {
        val family = Regex("(?:^|[^a-z])(claude|gemini|codex)(?=$|[^a-z])")
    }
}

/** Native blocks are opaque provider state; replay them only to the same protocol/model. */
data class Turn(
    val role: String,
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val native: String? = null,
    val imageDataUrl: String? = null,
    val attachments: List<AttachmentRef> = emptyList(),
    // Request-only fields, reconstructed from private attachment files before context budgeting.
    val attachmentText: String? = null,
    val attachmentImageDataUrls: List<String> = emptyList(),
    val internalNote: Boolean = false,
    // T09-01: structured result card produced by the local show_card tool. Stored as raw JSON
    // so old conversations (no field) keep working; parsed defensively at render time.
    val card: String? = null,
    val replyModel: ReplyModel? = null
)

data class Reply(
    val text: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val native: String? = null,
    val usage: ApiUsage = ApiUsage()
)

class RelayException(message: String, val statusCode: Int? = null, val usage: ApiUsage? = null) : Exception(message)
