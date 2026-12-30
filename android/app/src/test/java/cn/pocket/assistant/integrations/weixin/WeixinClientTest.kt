package cn.pocket.assistant.integrations.weixin

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class WeixinClientTest {
    private fun localServer() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun MockWebServer.localUrl(path: String) = url(path).newBuilder().host("127.0.0.1").build()
    @Test fun loginUsesPostJsonThenTokenFreeGetWithEncodedQr() = runBlocking {
        localServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"qrcode":"qr /?+","qrcode_img_content":"https://example.test/scan"}"""))
            server.enqueue(MockResponse().setBody("""{"status":"wait"}"""))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val qr = client.startLogin(); client.pollLogin(qr.key)
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", first.method); assertEquals("/ilink/bot/get_bot_qrcode?bot_type=3", first.path)
            assertEquals(0, JSONObject(first.body.readUtf8()).getJSONArray("local_token_list").length())
            assertNull(first.getHeader("Authorization")); assertEquals("ilink_bot_token", first.getHeader("AuthorizationType"))
            val second = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", second.method); assertEquals("qr /?+", second.requestUrl!!.queryParameter("qrcode"))
            assertNull(second.getHeader("Authorization")); assertNull(second.getHeader("AuthorizationType")); assertNull(second.getHeader("X-WECHAT-UIN"))
        }
    }
    @Test fun updatesUseSavedCursorAndReplyUsesOriginalContext() = runBlocking {
        localServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ret":0,"msgs":[],"get_updates_buf":"next"}"""))
            server.enqueue(MockResponse().setBody("""{"ret":0}"""))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val account = WeixinAccount("mock-token", server.localUrl("/").toString(), "bot", "owner")
            assertEquals("next", client.updates(account, "previous").cursor)
            client.reply(account, WeixinMessage("one", "owner", "text", "ctx", 123), "reply", "id-one")
            val poll = server.takeRequest()!!
            assertEquals("Bearer mock-token", poll.getHeader("Authorization")); assertEquals("previous", JSONObject(poll.body.readUtf8()).getString("get_updates_buf"))
            val sent = JSONObject(server.takeRequest()!!.body.readUtf8()).getJSONObject("msg")
            assertEquals("ctx", sent.getString("context_token")); assertEquals("owner", sent.getString("to_user_id"))
        }
    }
    @Test fun sendUnknownResponseIsNotSilentlyAcceptedOrRetried() = runBlocking {
        localServer().use { server ->
            server.enqueue(MockResponse().setBody("{}"))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val result = runCatching { client.reply(WeixinAccount("token", server.localUrl("/").toString(), "b", "o"), WeixinMessage("one", "o", "text", "ctx", 1), "reply", "id") }
            assertTrue(result.exceptionOrNull() is IOException); assertEquals(1, server.requestCount)
        }
    }
    @Test fun retryAfterZeroCannotResubmitAWeixinReply() = runBlocking {
        localServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"ret":0}"""))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val account = WeixinAccount("token", server.localUrl("/").toString(), "b", "o")
            val error = runCatching { client.reply(account, WeixinMessage("one", "o", "text", "ctx", 1), "reply", "id") }.exceptionOrNull()
            assertTrue(error is IOException && error !is WeixinApiException)
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun malformedRepliesAreUnknownAndExplicitPlatformRejectionsRemainDistinct() = runBlocking {
        localServer().use { server ->
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val account = WeixinAccount("token", server.localUrl("/").toString(), "b", "o")
            val malformed = listOf("""{"ret":null}""", """{"ret":"0"}""", """{"ret":0.1}""", """{"ret":0,"errcode":null}""",
                """{"ret":0,"errcode":"0"}""", """{"ret":0} invalid""", """{"errcode":0}""")
            malformed.forEachIndexed { index, body ->
                server.enqueue(MockResponse().setBody(body))
                val error = runCatching { client.reply(account, WeixinMessage("one", "o", "text", "ctx", 1), "reply", "id-$index") }.exceptionOrNull()
                assertTrue(body, error is IOException && error !is WeixinApiException)
            }
            server.enqueue(MockResponse().setBody("""{"ret":0,"errcode":-14,"errmsg":"private-diagnostic"}"""))
            val rejected = runCatching { client.reply(account, WeixinMessage("one", "o", "text", "ctx", 1), "reply", "last") }.exceptionOrNull()
            assertEquals(-14, (rejected as WeixinApiException).code)
            assertFalse(rejected.toString().contains("private-diagnostic"))
            assertEquals(malformed.size + 1, server.requestCount)
        }
    }
    @Test fun redirectsAndStaleSessionsDoNotForwardTokenOrProduceUpdates() = runBlocking {
        localServer().use { server -> localServer().use { other ->
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.localUrl("/steal")))
            server.enqueue(MockResponse().setBody("""{"ret":0,"errcode":-14}"""))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val account = WeixinAccount("token", server.localUrl("/").toString(), "b", "o")
            assertTrue(runCatching { client.updates(account, "") }.exceptionOrNull() is WeixinApiException)
            assertEquals(0, other.requestCount)
            val stale = runCatching { client.updates(account, "") }.exceptionOrNull() as WeixinApiException
            assertEquals(-14, stale.code)
        } }
    }
    @Test fun cancellationAbortsPendingPoll() = runBlocking {
        localServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ret":0,"msgs":[]}""").setBodyDelay(5, TimeUnit.SECONDS))
            val client = WeixinClient(OkHttpClient(), server.localUrl("/").toString())
            val pending = async { client.updates(WeixinAccount("token", server.localUrl("/").toString(), "b", "o"), "") }
            delay(80); pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
        }
    }
}
