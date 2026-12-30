package cn.pocket.assistant.core

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StreamingCodecTest {
    private fun connection(protocol: Protocol) = Connection("stream-test", "test", "测试", "https://example.test/v1", "test-key", protocol)

    private data class Decoded(val finish: StreamFinish, val deltas: List<StreamDelta>)

    private fun decode(protocol: Protocol, resource: String): Decoded {
        val text = checkNotNull(javaClass.getResource("/sse/$resource")) { "missing resource $resource" }.readText()
        val reader = SseReader(Buffer().writeUtf8(text))
        val codec = StreamingCodec(connection(protocol), "test-model")
        val deltas = mutableListOf<StreamDelta>()
        while (true) deltas += codec.accept(reader.next() ?: break)
        val finish = codec.finish()
        deltas += finish.deltas
        return Decoded(finish, deltas)
    }

    @Test fun chatCompletionsReassemblesTextReasoningToolAndUsage() {
        val decoded = decode(Protocol.CHAT_COMPLETIONS, "chat-completions.sse")
        assertEquals("正在打开", decoded.finish.reply.text)
        assertEquals(ToolCall("call-1", "open_app", "{\"name\":\"设置\"}"), decoded.finish.reply.toolCalls.single())
        assertEquals(12L, decoded.finish.reply.usage.inputTokens)
        assertEquals(5L, decoded.finish.reply.usage.outputTokens)
        assertEquals(2L, decoded.finish.reply.usage.cacheReadTokens)
        assertTrue(decoded.deltas.contains(StreamDelta.Reasoning("先判断")))
        val replay = ProtocolCodec.request(connection(Protocol.CHAT_COMPLETIONS), "test-model",
            listOf(Turn("assistant", decoded.finish.reply.text, decoded.finish.reply.toolCalls, native = decoded.finish.reply.native),
                Turn("tool", "ok", toolCallId = decoded.finish.reply.toolCalls.single().id)), emptyList(), "auto")
        assertEquals("先判断", replay.getJSONArray("messages").getJSONObject(0).getString("reasoning_content"))
    }

    @Test fun responsesUsesCompletedResponseSoEncryptedNativeStateSurvives() {
        val decoded = decode(Protocol.RESPONSES, "responses.sse")
        assertEquals("找到结果", decoded.finish.reply.text)
        assertEquals(ToolCall("call-2", "read_screen", "{}"), decoded.finish.reply.toolCalls.single())
        assertEquals(20L, decoded.finish.reply.usage.inputTokens)
        val replay = ProtocolCodec.request(connection(Protocol.RESPONSES), "test-model",
            listOf(Turn("assistant", decoded.finish.reply.text, decoded.finish.reply.toolCalls, native = decoded.finish.reply.native),
                Turn("tool", "ok", toolCallId = decoded.finish.reply.toolCalls.single().id)), emptyList(), "auto")
        assertEquals("encrypted-state", replay.getJSONArray("input").getJSONObject(0).getString("encrypted_content"))
    }

    @Test fun anthropicMergesStartAndDeltaUsageAndPreservesSignature() {
        val decoded = decode(Protocol.ANTHROPIC, "anthropic.sse")
        assertEquals("我来处理", decoded.finish.reply.text)
        assertTrue(decoded.deltas.contains(StreamDelta.Text("我来处理")))
        assertEquals(ToolCall("tool-a", "read_screen", "{}"), decoded.finish.reply.toolCalls.single())
        assertEquals(13L, decoded.finish.reply.usage.inputTokens)
        assertEquals(8L, decoded.finish.reply.usage.outputTokens)
        val replay = ProtocolCodec.request(connection(Protocol.ANTHROPIC), "test-model",
            listOf(Turn("assistant", decoded.finish.reply.text, decoded.finish.reply.toolCalls, native = decoded.finish.reply.native),
                Turn("tool", "ok", toolCallId = decoded.finish.reply.toolCalls.single().id)), emptyList(), "auto")
        assertEquals("signed-state", replay.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("signature"))
    }

    @Test fun geminiCombinesChunksWithoutExposingThoughtText() {
        val decoded = decode(Protocol.GEMINI, "gemini.sse")
        assertEquals("正在检查", decoded.finish.reply.text)
        assertEquals("read_screen", decoded.finish.reply.toolCalls.single().name)
        assertFalse(decoded.finish.reply.text.contains("内部判断"))
        assertEquals(9L, decoded.finish.reply.usage.inputTokens)
        assertEquals(6L, decoded.finish.reply.usage.outputTokens)
        val replay = ProtocolCodec.request(connection(Protocol.GEMINI), "test-model",
            listOf(Turn("assistant", decoded.finish.reply.text, decoded.finish.reply.toolCalls, native = decoded.finish.reply.native),
                Turn("tool", "ok", toolCallId = decoded.finish.reply.toolCalls.single().id)), emptyList(), "auto")
        assertEquals("gemini-signature", replay.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(1).getString("thoughtSignature"))
    }

    @Test fun eofBeforeProviderCompletionAndPartialToolJsonAreRejected() {
        val early = StreamingCodec(connection(Protocol.ANTHROPIC), "test-model")
        early.accept(SseReader.Event("message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}"))
        assertThrows(RelayException::class.java) { early.finish() }

        val partial = StreamingCodec(connection(Protocol.ANTHROPIC), "test-model")
        listOf(
            SseReader.Event("message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}"),
            SseReader.Event("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"x\",\"name\":\"read_screen\",\"input\":{}}}"),
            SseReader.Event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\"}}"),
            SseReader.Event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":1}}"),
            SseReader.Event("message_stop", "{\"type\":\"message_stop\"}")
        ).forEach { partial.accept(it) }
        assertThrows(RelayException::class.java) { partial.finish() }
    }

    @Test fun requestBodiesAndGeminiPathUseStreamingOnlyWhenEnabled() {
        Protocol.entries.forEach { protocol ->
            val body = ProtocolCodec.request(connection(protocol), "test-model", listOf(Turn("user", "hi")), emptyList(), "auto", stream = true)
            if (protocol == Protocol.GEMINI) assertFalse(body.has("stream")) else assertTrue(body.getBoolean("stream"))
            if (protocol == Protocol.CHAT_COMPLETIONS) assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
        }
        val nonStreaming = ProtocolCodec.request(connection(Protocol.RESPONSES), "test-model", listOf(Turn("user", "hi")), emptyList(), "auto")
        assertFalse(nonStreaming.getBoolean("stream"))
    }
}
