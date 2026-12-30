package cn.pocket.assistant.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolCodecTest {
    private val tool = ToolSpec("read_screen", "读取当前界面", JSONObject("""{"type":"object","properties":{},"additionalProperties":false}"""))
    private fun connection(protocol: Protocol) = Connection("test", "test", "测试连接", "https://relay.example/v1", "secret", protocol)
    private fun request(c: Connection, turns: List<Turn> = listOf(Turn("user", "你好")), effort: String = "auto") = ProtocolCodec.request(c, "test-model", turns, listOf(tool), effort)

    @Test fun autoOmitsEffortAndExplicitUltraIsNeverDowngraded() {
        val c = connection(Protocol.RESPONSES)
        assertFalse(request(c).has("reasoning"))
        assertThrows(RelayException::class.java) { request(c, effort = "ultra") }
        assertEquals("ultra", request(c.copy(effortMapping = mapOf("ultra" to "ultra")), effort = "ultra").getJSONObject("reasoning").getString("effort"))
        assertEquals("xhigh", request(c.copy(effortMapping = mapOf("ultra" to "xhigh")), effort = "ultra").getJSONObject("reasoning").getString("effort"))
    }

    @Test fun resolvedOfficialAndMerchantEffortsReachTheCorrectWireParameter() {
        val model = ModelInfo("gpt-5.6", "GPT")
        listOf(Protocol.RESPONSES, Protocol.CHAT_COMPLETIONS).forEach { protocol ->
            val original = connection(protocol)
            val mapped = original.copy(effortMapping = ModelCapabilitiesResolver.resolve(original, model).effortMapping)
            val body = ProtocolCodec.request(mapped, model.id, listOf(Turn("user", "你好")), emptyList(), "max")
            assertEquals("max", if (protocol == Protocol.RESPONSES) body.getJSONObject("reasoning").getString("effort") else body.getString("reasoning_effort"))
            assertThrows(RelayException::class.java) { ProtocolCodec.request(mapped, model.id, listOf(Turn("user", "你好")), emptyList(), "ultra") }
        }
        val c = connection(Protocol.RESPONSES)
        val restricted = ModelCapabilitiesResolver.resolve(c, model.copy(metadata = """{"reasoning_efforts":["low"]}"""))
        assertThrows(RelayException::class.java) { ProtocolCodec.request(c.copy(effortMapping = restricted.effortMapping), model.id, listOf(Turn("user", "你好")), emptyList(), "max") }
    }

    @Test fun chatRetainsReasoningContentAndMatchingToolId() {
        val c = connection(Protocol.CHAT_COMPLETIONS)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"annotations":[],"audio":{"id":"audio1","data":"response-only-data","expires_at":123,"transcript":"response-only-transcript"},"reasoning_content":"opaque","tool_calls":[{"id":"c1","type":"function","function":{"name":"read_screen","arguments":"{}"}}]}}]}"""))
        val body = request(c, listOf(Turn("user", "查看屏幕"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native), Turn("tool", "屏幕内容", toolCallId = "c1")))
        assertEquals("opaque", body.getJSONArray("messages").getJSONObject(1).getString("reasoning_content"))
        assertFalse(body.getJSONArray("messages").getJSONObject(1).has("annotations"))
        assertEquals(1, body.getJSONArray("messages").getJSONObject(1).getJSONObject("audio").length())
        assertFalse(body.getBoolean("store"))
        assertEquals("c1", body.getJSONArray("messages").getJSONObject(2).getString("tool_call_id"))
        assertEquals("function", body.getJSONArray("tools").getJSONObject(0).getString("type"))
        assertFalse(body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getBoolean("strict"))
    }

    @Test fun chatTokenParameterCanBeSelectedWithoutProtocolFallback() {
        val c = connection(Protocol.CHAT_COMPLETIONS)
        assertTrue(request(c).has("max_tokens"))
        val modern = request(c.copy(chatTokenParameter = "max_completion_tokens"))
        assertTrue(modern.has("max_completion_tokens"))
        assertFalse(modern.has("max_tokens"))
        assertThrows(RelayException::class.java) { request(c.copy(chatTokenParameter = "invalid")) }
    }

    @Test fun responsesReplaysEncryptedReasoningAndFunctionCall() {
        val c = connection(Protocol.RESPONSES)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"status":"completed","output":[{"id":"rs_1","type":"reasoning","encrypted_content":"opaque-signature","summary":[]},{"id":"fc_1","type":"function_call","call_id":"call_1","name":"read_screen","arguments":"{}","status":"completed"}]}"""))
        val body = request(c, listOf(Turn("user", "读取界面"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native), Turn("tool", "结果", toolCallId = "call_1")))
        val input = body.getJSONArray("input")
        assertEquals("opaque-signature", input.getJSONObject(1).getString("encrypted_content"))
        assertEquals("fc_1", input.getJSONObject(2).getString("id"))
        assertEquals("function_call_output", input.getJSONObject(3).getString("type"))
        assertEquals("call_1", input.getJSONObject(3).getString("call_id"))
        assertFalse(body.getBoolean("store"))
        assertEquals("reasoning.encrypted_content", body.getJSONArray("include").getString(0))
        assertEquals("read_screen", body.getJSONArray("tools").getJSONObject(0).getString("name"))
    }

    @Test fun nativeStateCannotCrossConnectionOrModel() {
        val c = connection(Protocol.RESPONSES)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"你好"}]}]}"""))
        val turns = listOf(Turn("user", "你好"), Turn("assistant", reply.text, native = reply.native), Turn("user", "继续"))
        assertThrows(RelayException::class.java) { request(c.copy(id = "other"), turns) }
        assertThrows(RelayException::class.java) { request(c.copy(baseUrl = "https://another.example/v1"), turns) }
        assertThrows(RelayException::class.java) { request(c.copy(apiKey = "other-secret"), turns) }
        assertThrows(RelayException::class.java) { ProtocolCodec.request(c, "other-model", turns, emptyList(), "auto") }
    }

    @Test fun anthropicKeepsThinkingSignatureAndMergesParallelResults() {
        val c = connection(Protocol.ANTHROPIC)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"stop_reason":"tool_use","content":[{"type":"thinking","thinking":"opaque","signature":"signed"},{"type":"tool_use","id":"a","name":"read_screen","input":{}},{"type":"tool_use","id":"b","name":"read_screen","input":{}}]}"""))
        val turns = listOf(Turn("system", "系统指令"), Turn("user", "查看"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native), Turn("tool", "A", toolCallId = "a"), Turn("tool", "B", toolCallId = "b"))
        val body = request(c, turns)
        assertEquals("系统指令", body.getString("system"))
        val messages = body.getJSONArray("messages")
        assertEquals(3, messages.length())
        assertEquals("signed", messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("signature"))
        assertEquals(2, messages.getJSONObject(2).getJSONArray("content").length())
        assertEquals("tool_result", messages.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("type"))
        assertTrue(body.getJSONArray("tools").getJSONObject(0).has("input_schema"))
    }

    @Test fun invalidOrProtocolMismatchedMappingIsRejectedWithoutFallback() {
        for ((protocol, invalid) in mapOf(
            Protocol.CHAT_COMPLETIONS to listOf("auto", "level:high", "budget:2048"),
            Protocol.RESPONSES to listOf("auto", "level:high", "budget:2048"),
            Protocol.ANTHROPIC to listOf("auto", "level:high", "budget:1023", "budget:4096"),
            Protocol.GEMINI to listOf("level:auto", "level:", "level:level:high", "budget:-2", "budget:foo")
        )) {
            for (wire in invalid) {
                val c = connection(protocol).copy(effortMapping = mapOf("pick" to wire))
                assertThrows(RelayException::class.java) { request(c, effort = "pick") }
            }
        }
    }

    @Test fun automaticSelectionNeverEmitsMappedReasoningForAnyProtocol() {
        for (protocol in Protocol.values()) {
            val body = request(connection(protocol).copy(effortMapping = mapOf("auto" to "max", "high" to "high")))
            assertFalse(body.has("reasoning_effort"))
            assertFalse(body.has("reasoning"))
            assertFalse(body.has("thinking"))
            assertFalse(body.has("output_config"))
            assertFalse(body.optJSONObject("generationConfig")?.has("thinkingConfig") == true)
        }
    }

    @Test fun providerSpecificEffortMappingsAreExplicit() {
        val anthropic = connection(Protocol.ANTHROPIC).copy(effortMapping = mapOf("ultra" to "budget:2048"))
        assertEquals(2048, request(anthropic, effort = "ultra").getJSONObject("thinking").getInt("budget_tokens"))
        assertThrows(RelayException::class.java) { request(anthropic.copy(maxOutputTokens = 1024), effort = "ultra") }
        val gemini = connection(Protocol.GEMINI).copy(effortMapping = mapOf("ultra" to "level:high"))
        assertEquals("high", request(gemini, effort = "ultra").getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertThrows(RelayException::class.java) { request(gemini.copy(effortMapping = mapOf("ultra" to "ultra")), effort = "ultra") }
    }

    @Test fun geminiPreservesSignatureAndUsesOptionalNativeFunctionId() {
        val c = connection(Protocol.GEMINI)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"thoughtSignature":"signature","functionCall":{"id":"native_1","name":"read_screen","args":{}}}]}}]}"""))
        val body = request(c, listOf(Turn("user", "查看"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native), Turn("tool", "结果", toolCallId = reply.toolCalls.single().id)))
        val contents = body.getJSONArray("contents")
        assertEquals("signature", contents.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"))
        val result = contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("native_1", result.getString("id"))
        assertEquals("read_screen", result.getString("name"))
        assertEquals("结果", result.getJSONObject("response").getString("output"))
        assertTrue(body.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0).has("parametersJsonSchema"))
    }

    @Test fun geminiDoesNotInventWireIdOrExposeThoughtText() {
        val c = connection(Protocol.GEMINI)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"private","thought":true},{"functionCall":{"name":"read_screen","args":{}}}]}}]}"""))
        assertEquals("", reply.text)
        val body = request(c, listOf(Turn("user", "查看"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native), Turn("tool", "结果", toolCallId = reply.toolCalls.single().id)))
        assertFalse(body.getJSONArray("contents").getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse").has("id"))
    }

    @Test fun geminiParallelCallsAndRepeatedWireIdsAcrossTurnsKeepCorrectResults() {
        val c = connection(Protocol.GEMINI)
        val response = JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"thoughtSignature":"s","functionCall":{"id":"0","name":"first","args":{}}},{"functionCall":{"name":"second","args":{}}}]}}]}""")
        val first = ProtocolCodec.reply(c, "test-model", response)
        val second = ProtocolCodec.reply(c, "test-model", response)
        assertEquals(4, (first.toolCalls + second.toolCalls).map { it.id }.toSet().size)
        val turns = mutableListOf(Turn("user", "执行"))
        listOf(first, second).forEachIndexed { round, reply ->
            turns.add(Turn("assistant", reply.text, reply.toolCalls, native = reply.native))
            reply.toolCalls.forEachIndexed { index, call -> turns.add(Turn("tool", "result-$round-$index", toolCallId = call.id)) }
        }
        val contents = request(c, turns).getJSONArray("contents")
        assertEquals(5, contents.length())
        listOf(2, 4).forEach { index ->
            val parts = contents.getJSONObject(index).getJSONArray("parts")
            assertEquals(2, parts.length())
            assertEquals("0", parts.getJSONObject(0).getJSONObject("functionResponse").getString("id"))
            assertEquals("first", parts.getJSONObject(0).getJSONObject("functionResponse").getString("name"))
            assertEquals("second", parts.getJSONObject(1).getJSONObject("functionResponse").getString("name"))
            assertFalse(parts.getJSONObject(1).getJSONObject("functionResponse").has("id"))
        }
        assertEquals("result-1-1", contents.getJSONObject(4).getJSONArray("parts").getJSONObject(1).getJSONObject("functionResponse").getJSONObject("response").getString("output"))
    }

    @Test fun malformedNativeStateAndGeminiArgumentsAreRejected() {
        val c = connection(Protocol.GEMINI)
        val reply = ProtocolCodec.reply(c, "test-model", JSONObject("""{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}"""))
        val malformed = JSONObject(reply.native!!).put("payload", JSONObject()).toString()
        assertThrows(RelayException::class.java) { request(c, listOf(Turn("assistant", "ok", native = malformed), Turn("user", "next"))) }
        assertThrows(RelayException::class.java) { ProtocolCodec.reply(c, "test-model", JSONObject("""{"candidates":[{"content":{"parts":[{"functionCall":{"name":"read_screen","args":[]}}]}}]}""")) }
        assertThrows(RelayException::class.java) { ProtocolCodec.reply(c, "test-model", JSONObject("""{"candidates":[{"content":{"parts":[{"functionCall":{"id":"a","name":"first","args":{}}},{"functionCall":{"id":"a","name":"second","args":{}}}]}}]}""")) }
    }

    @Test fun incompleteOrMalformedCallsNeverBecomeExecutable() {
        val c = connection(Protocol.RESPONSES)
        assertThrows(RelayException::class.java) { ProtocolCodec.reply(c, "m", JSONObject("""{"status":"incomplete","output":[{"type":"function_call","call_id":"x","name":"read_screen","arguments":"{}"}]}""")) }
        assertThrows(RelayException::class.java) { ProtocolCodec.reply(c, "m", JSONObject("""{"output":[{"type":"function_call","call_id":"x","name":"read_screen","arguments":"[]"}]}""")) }
        assertThrows(RelayException::class.java) { ProtocolCodec.reply(c, "m", JSONObject("""{"output":[{"type":"computer_call","call_id":"x"}]}""")) }
        assertThrows(RelayException::class.java) { request(c, listOf(Turn("tool", "unmatched", toolCallId = "x"))) }
        assertThrows(RelayException::class.java) { request(c, listOf(Turn("assistant", "", listOf(ToolCall("x", "read_screen", "{}"))))) }
    }
}
