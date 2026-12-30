package cn.pocket.assistant.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import cn.pocket.assistant.usage.UsageParser
import cn.pocket.assistant.attachments.AttachmentLimits
import cn.pocket.assistant.attachments.requestImages
import cn.pocket.assistant.attachments.requestText

/** Provider formats stay explicit: a failed request never changes protocol or credentials. */
internal object ProtocolCodec {
    fun request(c: Connection, model: String, turns: List<Turn>, tools: List<ToolSpec>, effort: String, stream: Boolean = false): JSONObject {
        if (model.isBlank()) throw RelayException("请先选择上游模型")
        if (c.maxOutputTokens !in 1..1_000_000) throw RelayException("输出 token 上限无效")
        validateTurns(turns)
        val wire = if (effort == "auto") null else ReasoningSettings.wire(
            c.protocol, c.effortMapping[effort]?.takeIf { ReasoningSettings.isValidId(effort) }, c.maxOutputTokens
        ) ?: throw RelayException("当前档位没有可用的协议映射，请核对推理配置和输出上限。")
        return when (c.protocol) {
            Protocol.CHAT_COMPLETIONS -> chatRequest(c, model, turns, tools, wire, stream)
            Protocol.RESPONSES -> responsesRequest(c, model, turns, tools, wire, stream)
            Protocol.ANTHROPIC -> anthropicRequest(c, model, turns, tools, wire, stream)
            Protocol.GEMINI -> geminiRequest(c, model, turns, tools, wire)
        }
    }

    fun reply(c: Connection, model: String, body: JSONObject): Reply {
        val usage = UsageParser.parse(c.protocol, body)
        return try {
        if (body.has("error") && !body.isNull("error")) throw RelayException("上游返回了错误对象，请检查模型权限与请求协议")
        when (c.protocol) {
            Protocol.CHAT_COMPLETIONS -> parseChat(c, model, body)
            Protocol.RESPONSES -> parseResponses(c, model, body)
            Protocol.ANTHROPIC -> parseAnthropic(c, model, body)
            Protocol.GEMINI -> parseGemini(c, model, body)
        }.copy(usage = usage)
    } catch (e: RelayException) {
        throw RelayException(e.message ?: "上游响应未完成", e.statusCode, usage)
    } catch (_: JSONException) {
        throw RelayException("上游响应结构不符合 ${c.protocol.label}，请核对协议设置", usage = usage)
    }
    }

    private fun validateTurns(turns: List<Turn>) {
        if (turns.isEmpty()) throw RelayException("消息不能为空")
        val pending = mutableSetOf<String>()
        val allIds = mutableSetOf<String>()
        var imageCount = 0
        var imageBytes = 0
        turns.forEach { turn ->
            if (turn.role !in setOf("system", "user", "assistant", "tool")) throw RelayException("不支持的消息角色")
            AttachmentLimits.requireSelection(emptyList(), turn.attachments.size)
            turn.attachments.forEach { it.requireValid() }
            if (turn.attachments.isNotEmpty() && (turn.role != "user" || turn.attachmentText == null)) {
                throw RelayException("附件尚未准备完成，已停止发送；请重新添加附件。")
            }
            if (turn.attachmentText != null && turn.role != "user") throw RelayException("附件正文必须属于用户消息。")
            turn.requestImages().forEach { dataUrl ->
                if (turn.role != "user") throw RelayException("图片输入必须作为用户消息，不能混入系统指令或工具结果文字。")
                imageCount++
                imageBytes += InputImage.parse(dataUrl).byteCount
                if (imageCount > InputImage.MAX_IMAGES || imageBytes > InputImage.MAX_TOTAL_BYTES) {
                    throw RelayException("本次请求图片超过 4 张或合计 8 MB，请减少图片后重试。")
                }
            }
            if (turn.role == "tool") {
                if (!pending.remove(turn.toolCallId)) throw RelayException("工具结果缺少匹配的调用")
            } else if (pending.isNotEmpty()) throw RelayException("请先完成上一轮工具调用")
            if (turn.toolCalls.isNotEmpty() && turn.role != "assistant") throw RelayException("只有助手消息可以包含工具调用")
            turn.toolCalls.forEach {
                if (it.id.isBlank() || it.name.isBlank() || !allIds.add(it.id)) throw RelayException("工具调用 ID 或名称无效")
                jsonArguments(it.arguments)
                pending.add(it.id)
            }
        }
        if (pending.isNotEmpty()) throw RelayException("存在尚未返回结果的工具调用")
    }

    private fun native(c: Connection, model: String, turn: Turn): Any? {
        val encoded = turn.native ?: return null
        val obj = try { JSONObject(encoded) } catch (_: JSONException) { throw RelayException("会话原生状态损坏，请新建会话") }
        if (obj.optString("protocol") != c.protocol.name || obj.optString("model") != model || obj.optString("connection") != c.id || obj.optString("source") != sourceFingerprint(c)) {
            throw RelayException("不能将原生工具或推理状态发送给另一连接或模型，请新建会话")
        }
        val payload = obj.opt("payload")
        if ((c.protocol == Protocol.CHAT_COMPLETIONS && payload !is JSONObject) ||
            (c.protocol != Protocol.CHAT_COMPLETIONS && payload !is JSONArray)) {
            throw RelayException("会话原生状态结构无效，请新建会话")
        }
        return payload
    }

    private fun envelope(c: Connection, model: String, payload: Any): String = JSONObject()
        .put("protocol", c.protocol.name).put("model", model).put("connection", c.id).put("source", sourceFingerprint(c)).put("payload", payload).toString()

    private fun sourceFingerprint(c: Connection): String {
        val source = c.baseUrl.trim().trimEnd('/') + "\u0000" + c.apiKey + "\u0000" + c.anthropicVersion
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun chatRequest(c: Connection, model: String, turns: List<Turn>, tools: List<ToolSpec>, effort: String?, stream: Boolean): JSONObject {
        if (c.chatTokenParameter !in setOf("max_tokens", "max_completion_tokens")) throw RelayException("Chat Completions token 参数只能为 max_tokens 或 max_completion_tokens")
        val messages = JSONArray()
        turns.forEach { turn ->
            val preserved = if (turn.role == "assistant") native(c, model, turn) else null
            val text = turn.requestText()
            val images = turn.requestImages()
            val message = if (preserved is JSONObject) JSONObject(preserved.toString()) else JSONObject().put("role", turn.role).apply {
                put("content", if (images.isNotEmpty()) JSONArray().apply {
                    if (text.isNotEmpty()) put(JSONObject().put("type", "text").put("text", text))
                    images.forEach { put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", it).put("detail", "auto"))) }
                } else if (text.isEmpty() && turn.toolCalls.isNotEmpty()) JSONObject.NULL else text)
                if (turn.toolCalls.isNotEmpty()) put("tool_calls", JSONArray().apply { turn.toolCalls.forEach { call ->
                    put(JSONObject().put("id", call.id).put("type", "function").put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)))
                } })
            }
            // annotations and full audio output are response-only in Chat Completions.
            // Keep vendor reasoning fields, while projecting these known fields to input shape.
            message.remove("annotations")
            message.optJSONObject("audio")?.let { audio ->
                if (audio.optString("id").isNotBlank()) message.put("audio", JSONObject().put("id", audio.getString("id")))
                else message.remove("audio")
            }
            if (turn.role == "tool") message.put("tool_call_id", turn.toolCallId)
            messages.put(message)
        }
        return JSONObject().put("model", model).put("messages", messages).put("stream", stream).put("store", false).put(c.chatTokenParameter, c.maxOutputTokens).apply {
            if (stream) put("stream_options", JSONObject().put("include_usage", true))
            if (effort != null) put("reasoning_effort", effort)
            if (tools.isNotEmpty()) put("tools", JSONArray().apply { tools.forEach { tool ->
                put(JSONObject().put("type", "function").put("function", function(tool).put("strict", false)))
            } })
        }
    }

    private fun responsesRequest(c: Connection, model: String, turns: List<Turn>, tools: List<ToolSpec>, effort: String?, stream: Boolean): JSONObject {
        val input = JSONArray()
        turns.forEach { turn ->
            val preserved = if (turn.role == "assistant") native(c, model, turn) else null
            val text = turn.requestText()
            val images = turn.requestImages()
            when {
                preserved is JSONArray -> preserved.objects().forEach { input.put(it) }
                turn.role == "tool" -> input.put(JSONObject().put("type", "function_call_output").put("call_id", turn.toolCallId).put("output", turn.text))
                else -> {
                    if (images.isNotEmpty()) input.put(JSONObject().put("role", turn.role).put("content", JSONArray().apply {
                        if (text.isNotEmpty()) put(JSONObject().put("type", "input_text").put("text", text))
                        images.forEach { put(JSONObject().put("type", "input_image").put("image_url", it).put("detail", "auto")) }
                    }))
                    else if (text.isNotEmpty()) input.put(JSONObject().put("role", turn.role).put("content", text))
                    turn.toolCalls.forEach { input.put(JSONObject().put("type", "function_call").put("call_id", it.id).put("name", it.name).put("arguments", it.arguments)) }
                }
            }
        }
        return JSONObject().put("model", model).put("input", input).put("stream", stream).put("store", false)
            .put("include", JSONArray().put("reasoning.encrypted_content")).put("max_output_tokens", c.maxOutputTokens).apply {
                if (effort != null) put("reasoning", JSONObject().put("effort", effort))
                if (tools.isNotEmpty()) put("tools", JSONArray().apply { tools.forEach { put(function(it).put("type", "function").put("strict", false)) } })
            }
    }

    private fun anthropicRequest(c: Connection, model: String, turns: List<Turn>, tools: List<ToolSpec>, effort: String?, stream: Boolean): JSONObject {
        val messages = JSONArray()
        turns.filter { it.role != "system" }.forEach { turn ->
            val role = if (turn.role == "tool") "user" else turn.role
            val preserved = if (turn.role == "assistant") native(c, model, turn) else null
            val text = turn.requestText()
            val content = if (preserved is JSONArray) preserved else JSONArray().apply {
                if (turn.role == "tool") put(JSONObject().put("type", "tool_result").put("tool_use_id", turn.toolCallId).put("content", turn.text))
                else {
                    turn.requestImages().forEach { dataUrl ->
                        val image = InputImage.parse(dataUrl)
                        put(JSONObject().put("type", "image").put("source", JSONObject()
                            .put("type", "base64").put("media_type", image.mimeType).put("data", image.base64)))
                    }
                    if (text.isNotEmpty()) put(JSONObject().put("type", "text").put("text", text))
                    turn.toolCalls.forEach { put(JSONObject().put("type", "tool_use").put("id", it.id).put("name", it.name).put("input", jsonArguments(it.arguments))) }
                }
            }
            appendContent(messages, role, content, "content")
        }
        return JSONObject().put("model", model).put("messages", messages).put("max_tokens", c.maxOutputTokens).put("stream", stream).apply {
            val system = turns.filter { it.role == "system" }.joinToString("\n\n") { it.text }
            if (system.isNotEmpty()) put("system", system)
            if (tools.isNotEmpty()) put("tools", JSONArray().apply { tools.forEach { put(JSONObject().put("name", it.name).put("description", it.description).put("input_schema", it.parameters)) } })
            val config = AnthropicThinking.request(c, model, effort)
            if (config.mode != null) {
                put("thinking", JSONObject().put("type", config.mode).apply {
                    config.budget?.let { put("budget_tokens", it) }
                })
            }
            config.effort?.let { put("output_config", JSONObject().put("effort", it)) }
        }
    }

    private fun geminiRequest(c: Connection, model: String, turns: List<Turn>, tools: List<ToolSpec>, effort: String?): JSONObject {
        val contents = JSONArray()
        val calls = mutableMapOf<String, Pair<String, String?>>()
        turns.filter { it.role != "system" }.forEach { turn ->
            turn.toolCalls.forEach { calls[it.id] = it.name to null }
            val preserved = if (turn.role == "assistant") native(c, model, turn) else null
            val text = turn.requestText()
            if (preserved is JSONArray) {
                // Native IDs are optional. Do not send a client-generated ID when the provider omitted it.
                val nativeCalls = preserved.objects().mapNotNull { it.optJSONObject("functionCall") }
                nativeCalls.forEachIndexed { index, call -> turn.toolCalls.getOrNull(index)?.let { calls[it.id] = it.name to call.optString("id").takeIf(String::isNotEmpty) } }
            }
            val parts = if (preserved is JSONArray) preserved else JSONArray().apply {
                if (turn.role == "tool") {
                    val call = calls[turn.toolCallId] ?: throw RelayException("Gemini 工具结果缺少对应函数")
                    val output = JSONObject().put("name", call.first).put("response", JSONObject().put("output", turn.text))
                    call.second?.let { output.put("id", it) }
                    put(JSONObject().put("functionResponse", output))
                } else {
                    turn.requestImages().forEach { dataUrl ->
                        val image = InputImage.parse(dataUrl)
                        put(JSONObject().put("inlineData", JSONObject().put("mimeType", image.mimeType).put("data", image.base64)))
                    }
                    if (text.isNotEmpty()) put(JSONObject().put("text", text))
                    turn.toolCalls.forEach { put(JSONObject().put("functionCall", JSONObject().put("name", it.name).put("args", jsonArguments(it.arguments)))) }
                }
            }
            appendContent(contents, if (turn.role == "assistant") "model" else "user", parts, "parts")
        }
        val config = JSONObject().put("maxOutputTokens", c.maxOutputTokens)
        if (effort != null) {
            val thinking = JSONObject()
            when {
                effort.startsWith("budget:") -> {
                    val budget = effort.substringAfter(':').toIntOrNull() ?: throw RelayException("Gemini budget 映射格式应为 budget:数字")
                    if (budget < -1) throw RelayException("Gemini thinkingBudget 必须为 -1、0 或正整数")
                    thinking.put("thinkingBudget", budget)
                }
                effort.startsWith("level:") && effort.substringAfter(':').isNotBlank() -> thinking.put("thinkingLevel", effort.substringAfter(':'))
                else -> throw RelayException("Gemini 推理映射请使用 level:级别 或 budget:数字")
            }
            config.put("thinkingConfig", thinking)
        }
        return JSONObject().put("contents", contents).put("generationConfig", config).apply {
            val system = turns.filter { it.role == "system" }.joinToString("\n\n") { it.text }
            if (system.isNotEmpty()) put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            if (tools.isNotEmpty()) put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().apply {
                tools.forEach { put(JSONObject().put("name", it.name).put("description", it.description).put("parametersJsonSchema", it.parameters)) }
            })))
        }
    }

    private fun parseChat(c: Connection, model: String, body: JSONObject): Reply {
        val choice = body.getJSONArray("choices").getJSONObject(0)
        when (choice.optString("finish_reason")) {
            "length" -> throw RelayException("上游输出达到 token 上限，请提高上限后重试；未执行本轮工具")
            "content_filter" -> throw RelayException("上游拦截了本轮输出")
        }
        val message = choice.getJSONObject("message")
        if (message.optString("role", "assistant") != "assistant") throw RelayException("上游未返回助手消息")
        val text = when (val content = message.opt("content")) {
            is String -> content
            is JSONArray -> content.objects().filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
            else -> ""
        }.ifEmpty { message.optString("refusal").takeUnless { it == "null" } ?: "" }
        val calls = message.optJSONArray("tool_calls")?.objects()?.map { call ->
            if (call.optString("type") != "function") throw RelayException("上游返回了尚不支持的工具类型")
            val fn = call.getJSONObject("function")
            toolCall(call.getString("id"), fn.getString("name"), fn.getString("arguments"))
        }.orEmpty()
        return checkedReply(text, calls, envelope(c, model, message))
    }

    private fun parseResponses(c: Connection, model: String, body: JSONObject): Reply {
        if (body.optString("status") in setOf("failed", "incomplete", "cancelled", "queued", "in_progress")) throw RelayException("上游未完整生成回答（${body.optString("status")}），未执行本轮工具")
        val output = body.getJSONArray("output")
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        output.objects().forEach { item ->
            when (item.optString("type")) {
                "message" -> item.getJSONArray("content").objects().forEach {
                    when (it.optString("type")) { "output_text" -> text.append(it.optString("text")); "refusal" -> text.append(it.optString("refusal")) }
                }
                "function_call" -> calls.add(toolCall(item.getString("call_id"), item.getString("name"), item.getString("arguments")))
                "reasoning" -> Unit
                else -> throw RelayException("上游返回尚不支持的 Responses 输出类型；不会作为手机工具执行")
            }
        }
        return checkedReply(text.toString(), calls, envelope(c, model, output))
    }

    private fun parseAnthropic(c: Connection, model: String, body: JSONObject): Reply {
        if (body.optString("stop_reason") in setOf("max_tokens", "pause_turn")) throw RelayException("上游输出尚未完成，请调整 token 上限或请求设置；未执行本轮工具")
        val content = body.getJSONArray("content")
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        content.objects().forEach { block -> when (block.optString("type")) {
            "text" -> text.append(block.getString("text"))
            "tool_use" -> calls.add(toolCall(block.getString("id"), block.getString("name"), block.getJSONObject("input").toString()))
            "thinking", "redacted_thinking" -> Unit
            else -> throw RelayException("上游返回尚不支持的 Anthropic 内容块；不会作为手机工具执行")
        } }
        return checkedReply(text.toString(), calls, envelope(c, model, content))
    }

    private fun parseGemini(c: Connection, model: String, body: JSONObject): Reply {
        if (body.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty().isNotEmpty()) throw RelayException("上游拦截了本轮输入")
        val candidate = body.getJSONArray("candidates").getJSONObject(0)
        val finish = candidate.optString("finishReason")
        if (finish.isNotEmpty() && finish != "STOP") throw RelayException("Gemini 本轮未正常结束，请检查输出上限或上游限制；未执行本轮工具")
        val parts = candidate.getJSONObject("content").getJSONArray("parts")
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        val nativeIds = mutableSetOf<String>()
        parts.objects().forEach { part ->
            if (part.has("text") && !part.optBoolean("thought", false)) text.append(part.getString("text"))
            part.optJSONObject("functionCall")?.let {
                val nativeId = it.optString("id")
                if (nativeId.isNotEmpty() && !nativeIds.add(nativeId)) throw RelayException("Gemini 本轮工具调用 ID 重复，未执行工具")
                if (it.has("args") && it.opt("args") !is JSONObject) throw RelayException("Gemini 工具参数不是有效 JSON 对象，未执行工具")
                // The API ID can be absent or reused in a later turn. Local IDs must remain unique
                // across history; wire IDs are retained separately in the native parts.
                calls.add(toolCall("gemini_${UUID.randomUUID()}", it.getString("name"), (it.optJSONObject("args") ?: JSONObject()).toString()))
            }
        }
        return checkedReply(text.toString(), calls, envelope(c, model, parts))
    }

    private fun checkedReply(text: String, calls: List<ToolCall>, native: String): Reply {
        if (text.isBlank() && calls.isEmpty()) throw RelayException("上游返回空回答，请检查模型与协议")
        if (calls.size > 32 || calls.map { it.id }.toSet().size != calls.size) throw RelayException("上游工具调用数量或 ID 无效")
        return Reply(text, calls, native)
    }

    private fun toolCall(id: String, name: String, args: String): ToolCall {
        if (id.isBlank() || name.isBlank()) throw RelayException("上游工具调用缺少 ID 或名称")
        jsonArguments(args)
        return ToolCall(id, name, args)
    }

    private fun jsonArguments(value: String): JSONObject = try { JSONObject(value) } catch (_: JSONException) { throw RelayException("上游工具参数不是有效 JSON 对象，未执行工具") }

    private fun function(tool: ToolSpec): JSONObject = JSONObject().put("name", tool.name).put("description", tool.description).put("parameters", tool.parameters)

    private fun appendContent(messages: JSONArray, role: String, content: JSONArray, key: String) {
        val previous = messages.optJSONObject(messages.length() - 1)
        if (previous?.optString("role") == role) content.objects().forEach { previous.getJSONArray(key).put(it) }
        else messages.put(JSONObject().put("role", role).put(key, content))
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
