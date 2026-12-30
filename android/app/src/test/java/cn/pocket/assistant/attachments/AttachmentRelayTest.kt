package cn.pocket.assistant.attachments

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.RelayClient
import cn.pocket.assistant.core.RelayException
import cn.pocket.assistant.core.Turn
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Local HTTP boundary only. These tests never contact a relay or a real model. */
class AttachmentRelayTest {
    private lateinit var server: MockWebServer
    private val client = RelayClient(OkHttpClient(), true)
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==")
    private fun image() = AttachmentRef(UUID.randomUUID().toString(), "图片.png", "image/png", AttachmentKind.IMAGE, png.size, AttachmentLimits.sha256(png), 1, 1)
    private fun connection(protocol: Protocol) = Connection("attachment-test", "custom", "本地测试", server.url("/").toString(), "test-only-key", protocol, streaming = false)
    @Before fun setup() { server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) } }
    @After fun teardown() { server.shutdown() }

    @Test fun attachmentOnlyUserMessagesAndTheirTwoImagesReachEachProtocolEndpoint(): Unit = runBlocking {
        val responses = mapOf(
            Protocol.CHAT_COMPLETIONS to """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""",
            Protocol.RESPONSES to """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""",
            Protocol.ANTHROPIC to """{"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}""",
            Protocol.GEMINI to """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}"""
        )
        val document = "document-body-only-in-this-message".toByteArray()
        val text = AttachmentRef(UUID.randomUUID().toString(), "文档.txt", "text/plain", AttachmentKind.TEXT, document.size, AttachmentLimits.sha256(document))
        val canonical = Turn("user", "", attachments = listOf(image(), image(), text))
        val prepared = AttachmentPayloads.hydrate(listOf(canonical)) { if (it.kind == AttachmentKind.IMAGE) png else document }
        responses.forEach { (protocol, response) ->
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(response))
            assertEquals("ok", client.complete(connection(protocol), "test-model", prepared).text)
            val recorded = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            val payload = JSONObject(recorded.body.readUtf8())
            val blocks = when (protocol) {
                Protocol.CHAT_COMPLETIONS, Protocol.ANTHROPIC -> payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                Protocol.RESPONSES -> payload.getJSONArray("input").getJSONObject(0).getJSONArray("content")
                Protocol.GEMINI -> payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            }
            val images = (0 until blocks.length()).map { blocks.getJSONObject(it) }.filter { it.optString("type") in setOf("image_url", "input_image", "image") || it.has("inlineData") }
            assertEquals(protocol.name, 2, images.size)
            images.forEach { image ->
                val encoded = when (protocol) {
                    Protocol.CHAT_COMPLETIONS -> image.getJSONObject("image_url").getString("url").substringAfter(',')
                    Protocol.RESPONSES -> image.getString("image_url").substringAfter(',')
                    Protocol.ANTHROPIC -> image.getJSONObject("source").getString("data")
                    Protocol.GEMINI -> image.getJSONObject("inlineData").getString("data")
                }
                assertArrayEquals(png, Base64.getDecoder().decode(encoded))
            }
            val texts = (0 until blocks.length()).map { blocks.getJSONObject(it).optString("text") }.joinToString("\n")
            assertTrue(texts.contains("document-body-only-in-this-message"))
            assertFalse(texts.contains(Base64.getEncoder().encodeToString(png)))
            assertFalse(payload.toString().contains(canonical.attachments.first().sha256))
        }
        assertEquals(4, server.requestCount)
        assertEquals("", canonical.text)
        assertNull(canonical.attachmentText)
    }

    @Test fun unresolvedAttachmentsNeverStartNetworkRequest() {
        Protocol.entries.forEach { protocol ->
            assertThrows(RelayException::class.java) { runBlocking { client.complete(connection(protocol), "test-model", listOf(Turn("user", "", attachments = listOf(image())))) } }
        }
        assertEquals(0, server.requestCount)
    }
}
