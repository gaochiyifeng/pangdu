package cn.pocket.assistant.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class MultimodalTest {
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"
    private val dataUrl = "data:image/png;base64,$png"
    private fun connection(protocol: Protocol) = Connection("test", "merchant", "测试", "https://relay.example/v1", "not-a-real-key", protocol)
    private fun request(protocol: Protocol, turns: List<Turn>) = ProtocolCodec.request(connection(protocol), "merchant-model", turns, emptyList(), "auto")

    @Test fun eachProtocolReceivesImageAsAnImageBlock() {
        val turns = listOf(Turn("user", "这张截图里有什么？", imageDataUrl = dataUrl))
        val chat = request(Protocol.CHAT_COMPLETIONS, turns).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("text", chat.getJSONObject(0).getString("type"))
        assertEquals(dataUrl, chat.getJSONObject(1).getJSONObject("image_url").getString("url"))
        val responses = request(Protocol.RESPONSES, turns).getJSONArray("input").getJSONObject(0).getJSONArray("content")
        assertEquals("input_text", responses.getJSONObject(0).getString("type"))
        assertEquals("input_image", responses.getJSONObject(1).getString("type"))
        assertEquals(dataUrl, responses.getJSONObject(1).getString("image_url"))
        val anthropic = request(Protocol.ANTHROPIC, turns).getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("image", anthropic.getJSONObject(0).getString("type"))
        assertEquals("image/png", anthropic.getJSONObject(0).getJSONObject("source").getString("media_type"))
        assertEquals(png, anthropic.getJSONObject(0).getJSONObject("source").getString("data"))
        val gemini = request(Protocol.GEMINI, turns).getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals("image/png", gemini.getJSONObject(0).getJSONObject("inlineData").getString("mimeType"))
        assertEquals(png, gemini.getJSONObject(0).getJSONObject("inlineData").getString("data"))
    }

    @Test fun screenshotFollowsAllToolResultsAndNativeThinkingIsRetained() {
        val c = connection(Protocol.ANTHROPIC)
        val reply = ProtocolCodec.reply(c, "merchant-model", JSONObject("""{"stop_reason":"tool_use","content":[{"type":"thinking","thinking":"opaque","signature":"signed"},{"type":"tool_use","id":"a","name":"screenshot","input":{}},{"type":"tool_use","id":"b","name":"read_screen","input":{}}]}"""))
        val turns = listOf(Turn("user", "找按钮"), Turn("assistant", reply.text, reply.toolCalls, native = reply.native),
            Turn("tool", "截图尺寸信息", toolCallId = "a"), Turn("tool", "节点信息", toolCallId = "b"),
            Turn("user", "这张图来自已授权的当前窗口。", imageDataUrl = dataUrl))
        val messages = ProtocolCodec.request(c, "merchant-model", turns, emptyList(), "auto").getJSONArray("messages")
        assertEquals("signed", messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("signature"))
        val parts = messages.getJSONObject(2).getJSONArray("content")
        assertEquals("tool_result", parts.getJSONObject(0).getString("type"))
        assertEquals("a", parts.getJSONObject(0).getString("tool_use_id"))
        assertEquals("b", parts.getJSONObject(1).getString("tool_use_id"))
        assertEquals("image", parts.getJSONObject(2).getString("type"))
        assertThrows(RelayException::class.java) { request(Protocol.RESPONSES, listOf(
            Turn("assistant", "", listOf(ToolCall("a", "screenshot", "{}"))),
            Turn("user", "过早发送的截图", imageDataUrl = dataUrl), Turn("tool", "ok", toolCallId = "a"))) }
    }

    @Test fun imageOnlyUserInputIsSupportedAndOtherRolesAreRejected() {
        Protocol.entries.forEach { protocol ->
            assertFalse(request(protocol, listOf(Turn("user", "", imageDataUrl = dataUrl))).toString().isEmpty())
            listOf("system", "assistant", "tool").forEach { role ->
                assertThrows(RelayException::class.java) { request(protocol, listOf(Turn(role, "", imageDataUrl = dataUrl))) }
            }
        }
    }

    @Test fun urlInjectionWrongMimeAndMalformedBase64AreRejectedBeforeNetwork() {
        listOf("https://private.example/image.png", "file:///sdcard/private.png", "data:image/svg+xml;base64,$png",
            "data:image/jpeg;base64,$png", "data:image/png;base64,!!!!", "data:image/png;base64,", "data:image/png;base64,aGVsbG8=").forEach { input ->
            val error = assertThrows(RelayException::class.java) { request(Protocol.RESPONSES, listOf(Turn("user", "截图", imageDataUrl = input))) }
            assertFalse(error.message.orEmpty().contains(input))
        }
    }

    @Test fun oversizedAndExcessiveImagesFailLocally() {
        val bytes = ByteArray(InputImage.MAX_IMAGE_BYTES + 1)
        val huge = "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)
        assertThrows(RelayException::class.java) { request(Protocol.RESPONSES, listOf(Turn("user", "截图", imageDataUrl = huge))) }
        assertThrows(RelayException::class.java) { request(Protocol.RESPONSES, List(5) { Turn("user", "截图", imageDataUrl = dataUrl) }) }
    }
}
