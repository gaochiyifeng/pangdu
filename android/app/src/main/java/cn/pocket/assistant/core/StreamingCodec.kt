package cn.pocket.assistant.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

sealed interface StreamDelta {
    data class Text(val text: String) : StreamDelta
    data class Reasoning(val text: String) : StreamDelta
    data class ToolCallPart(
        val index: Int,
        val id: String? = null,
        val name: String? = null,
        val argumentsPart: String = ""
    ) : StreamDelta
    data class Usage(
        val input: Long?,
        val output: Long?,
        val cacheRead: Long?,
        val cacheWrite: Long?
    ) : StreamDelta
    data class Done(val stopReason: String?) : StreamDelta
}

internal data class StreamFinish(val reply: Reply, val deltas: List<StreamDelta>)

/**
 * Reassembles provider events into the existing non-streaming response shape.
 * The final body always goes through [ProtocolCodec.reply], so partial or malformed
 * tool calls can never bypass the normal validation used before tool execution.
 */
internal class StreamingCodec(connection: Connection, private val model: String) {
    private val connection = connection.copy(streaming = false)
    private val assembler: ProviderStreamAssembler = when (connection.protocol) {
        Protocol.CHAT_COMPLETIONS -> ChatStreamAssembler(model)
        Protocol.RESPONSES -> ResponsesStreamAssembler(model)
        Protocol.ANTHROPIC -> AnthropicStreamAssembler(model)
        Protocol.GEMINI -> GeminiStreamAssembler(model)
    }

    fun accept(event: SseReader.Event): List<StreamDelta> = assembler.accept(event)

    fun finish(): StreamFinish {
        val reply = ProtocolCodec.reply(connection, model, assembler.finish())
        val deltas = buildList {
            if (reply.usage.hasTokenUsage) add(StreamDelta.Usage(reply.usage.inputTokens, reply.usage.outputTokens,
                reply.usage.cacheReadTokens, reply.usage.cacheWriteTokens))
            add(StreamDelta.Done(assembler.stopReason))
        }
        return StreamFinish(reply, deltas)
    }
}

private interface ProviderStreamAssembler {
    val stopReason: String?
    fun accept(event: SseReader.Event): List<StreamDelta>
    fun finish(): JSONObject
}

private class ChatStreamAssembler(private val model: String) : ProviderStreamAssembler {
    private data class CallParts(val index: Int, var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder())

    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val refusal = StringBuilder()
    private val calls = sortedMapOf<Int, CallParts>()
    private var usage: JSONObject? = null
    private var id: String? = null
    private var reportedModel: String? = null
    private var finishReason: String? = null
    override val stopReason: String? get() = finishReason

    override fun accept(event: SseReader.Event): List<StreamDelta> {
        val body = event.jsonObject()
        body.throwIfError()
        body.string("id")?.let { id = it }
        body.string("model")?.let { reportedModel = it }
        body.optJSONObject("usage")?.let { usage = it.copyObject() }
        val choice = body.optJSONArray("choices")?.optJSONObject(0) ?: return emptyList()
        choice.string("finish_reason")?.let { finishReason = it }
        val delta = choice.optJSONObject("delta") ?: return emptyList()
        val result = mutableListOf<StreamDelta>()
        delta.textValue("content").takeIf { it.isNotEmpty() }?.let { part -> text.append(part); result += StreamDelta.Text(part) }
        delta.textValue("reasoning_content").takeIf { it.isNotEmpty() }?.let { part -> reasoning.append(part); result += StreamDelta.Reasoning(part) }
        delta.textValue("refusal").takeIf { it.isNotEmpty() }?.let(refusal::append)
        val streamedCalls = delta.optJSONArray("tool_calls")
        if (streamedCalls != null) for (i in 0 until streamedCalls.length()) {
            val part = streamedCalls.optJSONObject(i) ?: throw RelayException("上游流式工具调用结构无效，未执行工具")
            val index = part.optInt("index", -1)
            if (index !in 0..31) throw RelayException("上游流式工具调用索引无效，未执行工具")
            val target = calls.getOrPut(index) { CallParts(index) }
            val partId = part.string("id")
            if (partId != null) {
                if (target.id.isNotEmpty() && target.id != partId) throw RelayException("上游流式工具调用 ID 前后不一致，未执行工具")
                target.id = partId
            }
            val fn = part.optJSONObject("function")
            val namePart = fn?.string("name")
            if (namePart != null) target.name += namePart
            val argumentsPart = fn?.opt("arguments") as? String ?: ""
            target.arguments.append(argumentsPart)
            result += StreamDelta.ToolCallPart(index, partId, namePart, argumentsPart)
        }
        return result
    }

    override fun finish(): JSONObject {
        val reason = finishReason ?: throw RelayException("上游流式回答提前结束，未执行本轮工具")
        val message = JSONObject().put("role", "assistant")
            .put("content", if (text.isEmpty()) JSONObject.NULL else text.toString())
        if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
        if (refusal.isNotEmpty()) message.put("refusal", refusal.toString())
        if (calls.isNotEmpty()) message.put("tool_calls", JSONArray().apply {
            calls.values.forEach { call -> put(JSONObject().put("id", call.id)
                .put("type", "function").put("function", JSONObject().put("name", call.name).put("arguments", call.arguments.toString()))) }
        })
        return JSONObject().put("id", id).put("model", reportedModel ?: model)
            .put("choices", JSONArray().put(JSONObject().put("index", 0).put("finish_reason", reason).put("message", message)))
            .apply { usage?.let { put("usage", it) } }
    }
}

private class ResponsesStreamAssembler(private val model: String) : ProviderStreamAssembler {
    private val output = sortedMapOf<Int, JSONObject>()
    private var finalResponse: JSONObject? = null
    private var completed = false
    private var completionReason: String? = null
    override val stopReason: String? get() = completionReason

    override fun accept(event: SseReader.Event): List<StreamDelta> {
        val body = event.jsonObject()
        body.throwIfError()
        val type = event.event ?: body.string("type") ?: return emptyList()
        val result = mutableListOf<StreamDelta>()
        when (type) {
            "response.created", "response.in_progress" -> Unit
            "response.output_item.added", "response.output_item.done" -> {
                val index = body.optInt("output_index", -1)
                val item = body.optJSONObject("item") ?: throw RelayException("Responses 流缺少输出项，未执行工具")
                if (index !in 0..255) throw RelayException("Responses 输出索引无效，未执行工具")
                output[index] = item.copyObject()
                if (type == "response.output_item.added" && item.optString("type") == "function_call") {
                    result += StreamDelta.ToolCallPart(index, item.string("call_id"), item.string("name"), item.string("arguments").orEmpty())
                }
            }
            "response.output_text.delta", "response.refusal.delta" -> {
                val delta = body.string("delta").orEmpty()
                if (delta.isNotEmpty()) result += StreamDelta.Text(delta)
                appendResponseText(body, delta, type == "response.refusal.delta")
            }
            "response.reasoning_summary_text.delta" -> body.string("delta")?.takeIf { it.isNotEmpty() }?.let { result += StreamDelta.Reasoning(it) }
            "response.function_call_arguments.delta" -> {
                val index = body.optInt("output_index", findIndex(body.string("item_id")))
                if (index !in 0..255) throw RelayException("Responses 工具调用索引无效，未执行工具")
                val item = output.getOrPut(index) { JSONObject().put("type", "function_call") }
                body.string("item_id")?.let { item.put("id", it) }
                val delta = body.string("delta").orEmpty()
                item.put("arguments", item.optString("arguments") + delta)
                result += StreamDelta.ToolCallPart(index, item.string("call_id"), item.string("name"), delta)
            }
            "response.completed" -> {
                finalResponse = (body.optJSONObject("response") ?: body).copyObject()
                completionReason = finalResponse?.string("status")
                completed = completionReason == "completed"
                if (!completed) throw RelayException("上游流式回答未正常完成，未执行本轮工具")
            }
            "response.failed", "response.incomplete", "response.cancelled" -> throw RelayException("上游流式回答未正常完成，未执行本轮工具")
            "error" -> throw RelayException("上游流式接口返回错误，未执行本轮工具")
        }
        return result
    }

    private fun appendResponseText(body: JSONObject, delta: String, refusal: Boolean) {
        val index = body.optInt("output_index", 0)
        if (index !in 0..255) throw RelayException("Responses 输出索引无效，未执行工具")
        val item = output.getOrPut(index) { JSONObject().put("type", "message").put("role", "assistant").put("content", JSONArray()) }
        val content = item.optJSONArray("content") ?: JSONArray().also { item.put("content", it) }
        val contentIndex = body.optInt("content_index", 0)
        while (content.length() <= contentIndex) content.put(JSONObject().put("type", if (refusal) "refusal" else "output_text").put(if (refusal) "refusal" else "text", ""))
        val part = content.getJSONObject(contentIndex)
        val key = if (refusal) "refusal" else "text"
        part.put("type", if (refusal) "refusal" else "output_text").put(key, part.optString(key) + delta)
    }

    private fun findIndex(itemId: String?): Int = output.entries.firstOrNull { it.value.string("id") == itemId }?.key ?: -1

    override fun finish(): JSONObject {
        if (!completed) throw RelayException("上游流式回答提前结束，未执行本轮工具")
        return finalResponse ?: JSONObject().put("model", model).put("status", "completed")
            .put("output", JSONArray().apply { output.values.forEach { put(it) } })
    }
}

private class AnthropicStreamAssembler(private val model: String) : ProviderStreamAssembler {
    private val message = JSONObject().put("model", model).put("content", JSONArray())
    private val blocks = sortedMapOf<Int, JSONObject>()
    private val jsonParts = mutableMapOf<Int, StringBuilder>()
    private var completed = false
    private var finishReason: String? = null
    override val stopReason: String? get() = finishReason

    override fun accept(event: SseReader.Event): List<StreamDelta> {
        val body = event.jsonObject()
        body.throwIfError()
        val type = event.event ?: body.string("type") ?: return emptyList()
        val result = mutableListOf<StreamDelta>()
        when (type) {
            "ping" -> Unit
            "message_start" -> {
                val start = body.optJSONObject("message") ?: throw RelayException("Anthropic 流缺少消息头，未执行工具")
                val keys = start.keys()
                while (keys.hasNext()) keys.next().let { key -> if (key != "content") message.put(key, start.get(key)) }
            }
            "content_block_start" -> {
                val index = body.requiredIndex()
                val block = body.optJSONObject("content_block") ?: throw RelayException("Anthropic 流缺少内容块，未执行工具")
                blocks[index] = block.copyObject()
                when (block.optString("type")) {
                    "tool_use" -> result += StreamDelta.ToolCallPart(index, block.string("id"), block.string("name"), "")
                    "text" -> block.string("text")?.let { result += StreamDelta.Text(it) }
                    "thinking" -> block.string("thinking")?.let { result += StreamDelta.Reasoning(it) }
                }
            }
            "content_block_delta" -> {
                val index = body.requiredIndex()
                val block = blocks[index] ?: throw RelayException("Anthropic 内容块顺序无效，未执行工具")
                val delta = body.optJSONObject("delta") ?: throw RelayException("Anthropic 流增量无效，未执行工具")
                when (delta.optString("type")) {
                    "text_delta" -> delta.string("text")?.let { part -> block.put("text", block.optString("text") + part); result += StreamDelta.Text(part) }
                    "thinking_delta" -> delta.string("thinking")?.let { part -> block.put("thinking", block.optString("thinking") + part); result += StreamDelta.Reasoning(part) }
                    "signature_delta" -> delta.string("signature")?.let { block.put("signature", block.optString("signature") + it) }
                    "input_json_delta" -> {
                        val part = delta.string("partial_json").orEmpty()
                        jsonParts.getOrPut(index) { StringBuilder() }.append(part)
                        result += StreamDelta.ToolCallPart(index, block.string("id"), block.string("name"), part)
                    }
                    "citations_delta" -> Unit
                    else -> throw RelayException("Anthropic 返回未知的内容增量，未执行工具")
                }
            }
            "content_block_stop" -> Unit
            "message_delta" -> {
                val delta = body.optJSONObject("delta")
                delta?.string("stop_reason")?.let { finishReason = it; message.put("stop_reason", it) }
                if (delta?.has("stop_sequence") == true) message.put("stop_sequence", delta.opt("stop_sequence"))
                body.optJSONObject("usage")?.let { incoming ->
                    val usage = message.optJSONObject("usage") ?: JSONObject().also { message.put("usage", it) }
                    val keys = incoming.keys()
                    while (keys.hasNext()) keys.next().let { key -> usage.put(key, incoming.get(key)) }
                }
            }
            "message_stop" -> completed = true
            "error" -> throw RelayException("Anthropic 流式接口返回错误，未执行本轮工具")
        }
        return result
    }

    private fun JSONObject.requiredIndex(): Int = optInt("index", -1).also {
        if (it !in 0..255) throw RelayException("Anthropic 内容块索引无效，未执行工具")
    }

    override fun finish(): JSONObject {
        if (!completed || finishReason == null) throw RelayException("上游流式回答提前结束，未执行本轮工具")
        val content = JSONArray()
        blocks.forEach { (index, block) ->
            jsonParts[index]?.let { raw ->
                val input = try { JSONObject(raw.toString()) } catch (_: JSONException) {
                    throw RelayException("Anthropic 工具参数未完整生成，未执行工具")
                }
                block.put("input", input)
            }
            content.put(block)
        }
        message.put("content", content)
        return message
    }
}

private class GeminiStreamAssembler(private val model: String) : ProviderStreamAssembler {
    private val parts = JSONArray()
    private var usage: JSONObject? = null
    private var reportedModel: String? = null
    private var finishReason: String? = null
    private var completed = false
    override val stopReason: String? get() = finishReason

    override fun accept(event: SseReader.Event): List<StreamDelta> {
        val body = event.jsonObject()
        body.throwIfError()
        body.optJSONObject("usageMetadata")?.let { usage = it.copyObject() }
        body.string("modelVersion")?.let { reportedModel = it }
        body.optJSONObject("promptFeedback")?.string("blockReason")?.let { throw RelayException("Gemini 拦截了本轮输入") }
        val candidate = body.optJSONArray("candidates")?.optJSONObject(0) ?: return emptyList()
        candidate.string("finishReason")?.let { finishReason = it; completed = true }
        val streamed = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return emptyList()
        val result = mutableListOf<StreamDelta>()
        for (i in 0 until streamed.length()) {
            val part = streamed.optJSONObject(i) ?: throw RelayException("Gemini 流内容块无效，未执行工具")
            val index = parts.length()
            parts.put(part.copyObject())
            part.string("text")?.takeIf { it.isNotEmpty() }?.let {
                result += if (part.optBoolean("thought", false)) StreamDelta.Reasoning(it) else StreamDelta.Text(it)
            }
            part.optJSONObject("functionCall")?.let { call ->
                val args = call.optJSONObject("args")?.toString() ?: if (call.has("args")) throw RelayException("Gemini 工具参数无效，未执行工具") else "{}"
                result += StreamDelta.ToolCallPart(index, call.string("id"), call.string("name"), args)
            }
        }
        return result
    }

    override fun finish(): JSONObject {
        if (!completed || finishReason == null) throw RelayException("上游流式回答提前结束，未执行本轮工具")
        val candidate = JSONObject().put("finishReason", finishReason)
            .put("content", JSONObject().put("role", "model").put("parts", parts))
        return JSONObject().put("modelVersion", reportedModel ?: model).put("candidates", JSONArray().put(candidate))
            .apply { usage?.let { put("usageMetadata", it) } }
    }
}

private fun SseReader.Event.jsonObject(): JSONObject = try { JSONObject(data) }
catch (_: JSONException) { throw RelayException("上游流式事件不是有效 JSON，未执行本轮工具") }

private fun JSONObject.throwIfError() {
    if (optString("type") == "error" || has("error") && !isNull("error")) {
        throw RelayException("上游流式接口返回错误，未执行本轮工具")
    }
}

private fun JSONObject.copyObject(): JSONObject = JSONObject(toString())
private fun JSONObject.string(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() && it != "null" }

private fun JSONObject.textValue(key: String): String = when (val value = opt(key)) {
    is String -> value
    is JSONArray -> buildString {
        for (i in 0 until value.length()) value.optJSONObject(i)?.takeIf { it.optString("type") == "text" }?.string("text")?.let(::append)
    }
    else -> ""
}
