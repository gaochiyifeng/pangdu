package cn.pocket.assistant.feedback

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class FeedbackClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: FeedbackClient
    private val token = "private-lookup-token-1234567890"

    @Before fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = FeedbackClient.forLoopbackTest(server.url("/pangdu/api/v1/feedback").newBuilder().host("127.0.0.1").build())
    }
    @After fun stop() { server.shutdown() }

    private fun body(id: String = "fb_123", secret: String? = token, status: String = "received"): String = JSONObject()
        .put("id", id).put("status", status).put("createdAt", "2026-11-10T00:00:00Z")
        .put("lookupToken", secret).toString()

    private fun draft(info: Boolean = false) = FeedbackDraft(message = "希望桌面宠物能增加更多互动动作", includeSystemInfo = info,
        attemptedVersion = "0.012", attemptedOsVersion = if (info) "Android 16 (API 36)" else null)

    @Test fun submitSendsOnlyExplicitFieldsWithoutCredentials() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody(body()))
        val result = client.submit(draft())
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/pangdu/api/v1/feedback", request.path)
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        val json = JSONObject(request.body.readUtf8())
        assertEquals(setOf("kind", "message", "contact", "platform", "appVersion", "clientRequestId"), json.keys().asSequence().toSet())
        assertEquals("android", json.getString("platform"))
        assertEquals("0.012", json.getString("appVersion"))
        assertEquals("fb_123", result.id)
        assertFalse(result.toString().contains(token))
    }

    @Test fun systemVersionIsExplicitOptInAndNoCookieIsReused() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).addHeader("Set-Cookie", "session=secret").setBody(body()))
        server.enqueue(MockResponse().setResponseCode(201).setBody(body("fb_124")))
        client.submit(draft())
        client.submit(draft(true))
        server.takeRequest(1, TimeUnit.SECONDS)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertNull(request.getHeader("Cookie"))
        assertEquals("Android 16 (API 36)", JSONObject(request.body.readUtf8()).getString("osVersion"))
    }

    @Test fun queryUsesReceiptBearerAndPlainReply() = runBlocking {
        server.enqueue(MockResponse().setBody(JSONObject(body(secret = null, status = "in_progress"))
            .put("reply", "<script>alert('not executed')</script>").put("updatedAt", "2026-11-11T00:00:00Z").toString()))
        val result = client.lookup(FeedbackReceipt("fb_123", token, "received", "2026-11-10T00:00:00Z", summary = "我的建议"))
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/pangdu/api/v1/feedback/fb_123", request.path)
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertEquals("in_progress", result.status)
        assertEquals("<script>alert('not executed')</script>", result.reply)
        assertEquals("我的建议", result.summary)
    }

    @Test fun redirectDoesNotForwardReceiptToken() = runBlocking {
        val other = MockWebServer()
        other.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/steal")))
            val error = try { client.lookup(FeedbackReceipt("fb_123", token, "received", "now")); null }
            catch (error: FeedbackException) { error }
            assertEquals("redirect_refused", error?.code)
            assertEquals(0, other.requestCount)
        } finally { other.shutdown() }
    }

    @Test fun mismatchedReceiptIsRejected() = runBlocking {
        server.enqueue(MockResponse().setBody(body("different-id", secret = null)))
        val error = try { client.lookup(FeedbackReceipt("fb_123", token, "received", "now")); null }
        catch (error: FeedbackException) { error }
        assertEquals("invalid_response", error?.code)
    }

    @Test fun errorsNeverEchoServerInternalsOrSecrets() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("secret-model-key server-stacktrace"))
        val error = try { client.submit(draft()); null } catch (error: FeedbackException) { error }
        assertEquals("http_429", error?.code)
        assertFalse(error?.message.orEmpty().contains("secret"))
    }

    @Test fun oversizedResponseIsRejected() = runBlocking {
        server.enqueue(MockResponse().setBody("x".repeat(65537)))
        val error = try { client.submit(draft()); null } catch (error: FeedbackException) { error }
        assertEquals("large_response", error?.code)
    }

    @Test fun invalidPathCannotSendARequest() = runBlocking {
        val error = try { client.lookup(FeedbackReceipt("../../other", token, "received", "now")); null }
        catch (error: FeedbackException) { error }
        assertEquals("invalid_receipt", error?.code)
        assertEquals(0, server.requestCount)
    }
}
