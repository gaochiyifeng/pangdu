package cn.pocket.assistant.integrations.feishu

import cn.pocket.assistant.integrations.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class FeishuSenderTest {
    private lateinit var server: MockWebServer
    private lateinit var sender: FeishuSender
    private val target = MessageTarget("recipient-1", "connection-1", "a".repeat(64), "工作群", "chat_id", "oc_example", true)
    @Before fun setup() { server = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }; sender = FeishuSender.loopbackForTests(server.url("/").newBuilder().host("127.0.0.1").build()) }
    @After fun cleanup() { server.shutdown() }
    @Test fun invalidTokenEnvelopeFailsBeforeAnyMessageIsSubmitted() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":0,"tenant_access_token":null}"""))
        val connection = IntegrationConnection("connection-1", "feishu", "测试", mapOf("app_id" to "app", "app_secret" to "synthetic"))
        val failure = runCatching { sender.token(connection) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("没有提交"))
        assertEquals("/open-apis/auth/v3/tenant_access_token/internal", server.takeRequest().path)
        assertEquals(1, server.requestCount)
    }
    @Test fun sendsTextAsBotWithRecipientTypeAndStableId() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"message_id":"om_test"}}"""))
        val receipt = sender.send("bot-token", target, "你好\n第二行", "request-123")
        val request = server.takeRequest()
        assertEquals("/open-apis/im/v1/messages?receive_id_type=chat_id", request.path)
        assertEquals("Bearer bot-token", request.getHeader("Authorization"))
        val body = JSONObject(request.body.readUtf8())
        assertEquals("oc_example", body.getString("receive_id")); assertEquals("request-123", body.getString("uuid"))
        assertEquals("你好\n第二行", JSONObject(body.getString("content")).getString("text"))
        assertEquals(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM, receipt.state)
    }
    @Test fun successfulEnvelopeWithoutMessageIdRemainsUnknown() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{}}"""))
        assertEquals(IntegrationDeliveryState.UNKNOWN, sender.send("bot-token", target, "你好", "request-123").state)
    }
    @Test fun malformedOrContradictoryReceiptsCannotSucceedOrReleaseAnUncertainSend() = runBlocking {
        val malformed = listOf(
            """{}""", """{"code":null}""", """{"code":true}""",
            """{"code":"0","data":{"message_id":"om_x"}}""",
            """{"code":0.1,"data":{"message_id":"om_x"}}""",
            """{"code":4294967296,"data":{"message_id":"om_x"}}""",
            """{"code":0,"data":{"message_id":null}}""",
            """{"code":0,"data":{"message_id":123}}""",
            """{"code":0,"data":{"message_id":"null"}}""",
            """{"code":1001,"data":{"message_id":"om_x"}}"""
        )
        malformed.forEachIndexed { index, response ->
            server.enqueue(MockResponse().setBody(response))
            val receipt = sender.send("bot-token", target, "hello", "request-$index")
            assertEquals(response, IntegrationDeliveryState.UNKNOWN, receipt.state)
            assertNull(receipt.platformMessageId)
        }
        assertEquals(malformed.size, server.requestCount)
    }
    @Test fun serverRetryAfterZeroCannotResubmitAMessage() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"message_id":"unexpected"}}"""))
        val result = runCatching { sender.send("bot-token", target, "hello", "request-123") }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertEquals(1, server.requestCount)
    }
    @Test fun permissionDenialIsDefiniteButRequestTimeoutIsAmbiguous() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("private-diagnostic"))
        server.enqueue(MockResponse().setResponseCode(408))
        val rejected = runCatching { sender.send("bot-token", target, "hello", "request-123") }.exceptionOrNull()
        assertTrue(rejected is IntegrationException)
        assertFalse(rejected.toString().contains("private-diagnostic"))
        assertTrue(runCatching { sender.send("bot-token", target, "hello", "request-124") }.exceptionOrNull() is java.io.IOException)
        assertEquals(2, server.requestCount)
    }
    @Test fun rejectedScopeReturnsActionableSafeFailure() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":99991672,"msg":"credential-canary"}"""))
        try { sender.send("bot-token", target, "你好", "request-123"); fail("must fail") }
        catch (e: IntegrationException) { assertTrue(e.message!!.contains("99991672")); assertFalse(e.message!!.contains("credential-canary")) }
    }
    @Test fun redirectIsNotFollowed() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
        try { sender.send("bot-token", target, "你好", "request-123"); fail("must fail") } catch (_: java.io.IOException) { }
        assertEquals(1, server.requestCount)
    }
}
