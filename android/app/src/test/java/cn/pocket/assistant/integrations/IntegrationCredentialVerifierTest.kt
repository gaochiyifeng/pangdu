package cn.pocket.assistant.integrations

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class IntegrationCredentialVerifierTest {
    private lateinit var server: MockWebServer
    private lateinit var verifier: IntegrationCredentialVerifier
    private val secret = "credential-canary-never-log"
    private val token = "123456:abcdefghijklmnopqrstuvwxyz_123456"

    @Before fun setUp() {
        server = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        verifier = IntegrationCredentialVerifier.loopbackForTests(server.url("/").newBuilder().host("127.0.0.1").build())
    }
    @After fun tearDown() { server.shutdown() }
    private fun feishu() = IntegrationConnection(platformId = "feishu", label = "飞书", fields = mapOf("app_id" to "cli_test", "app_secret" to secret))
    private fun telegram() = IntegrationConnection(platformId = "telegram", label = "Telegram", fields = mapOf("bot_token" to token))
    private fun successFeishu() = MockResponse().setBody("""{"code":0,"tenant_access_token":"temporary-secret","expire":7200}""")

    @Test fun feishuChecksApplicationCredentialOnlyAndDiscardsReturnedToken() = runBlocking {
        server.enqueue(successFeishu())
        val result = verifier.verify(feishu())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/open-apis/auth/v3/tenant_access_token/internal", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("cli_test", body.getString("app_id"))
        assertEquals(secret, body.getString("app_secret"))
        assertEquals(2, body.length())
        assertFalse(result.toString().contains(secret))
        assertFalse(result.toString().contains("temporary-secret"))
        assertEquals(feishu().fingerprint(), result.configFingerprint)
    }

    @Test fun telegramGetMeDoesNotSendMessages() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"id":123456,"is_bot":true,"username":"pangdu_bot"}}"""))
        val result = verifier.verify(telegram())
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/bot$token/getMe", request.path)
        assertTrue(result.summary.contains("@pangdu_bot"))
        assertFalse(result.toString().contains(token))
        assertEquals(1, server.requestCount)
    }

    @Test fun redirectDoesNotForwardCredentialToAnotherHost() = runBlocking {
        val destination = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        try {
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", destination.url("/steal")))
            val error = runCatching { verifier.verify(feishu()) }.exceptionOrNull()
            assertTrue(error is IntegrationException)
            assertTrue(error!!.message.orEmpty().contains("重定向"))
            assertNull(destination.takeRequest(200, TimeUnit.MILLISECONDS))
            assertEquals(1, server.requestCount)
        } finally { destination.shutdown() }
    }

    @Test fun serverFailureBodyAndSecretAreNeverShown() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("error $secret"))
        val error = runCatching { verifier.verify(feishu()) }.exceptionOrNull()!!
        assertTrue(error is IntegrationException)
        assertFalse(error.toString().contains(secret))
        // Coroutine stacktrace recovery may wrap the safe exception in an equivalent cause.
        assertTrue(generateSequence(error) { it.cause }.take(10).all { !it.toString().contains(secret) })
    }

    @Test fun businessFailureIsNotCredentialSuccess() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":10003,"msg":"$secret"}"""))
        val error = runCatching { verifier.verify(feishu()) }.exceptionOrNull()!!
        assertTrue(error is IntegrationException)
        assertFalse(error.message.orEmpty().contains(secret))
    }

    @Test fun malformedAndIncompleteResponsesFailClosed() = runBlocking {
        listOf("not json $secret", "{}", """{"code":0}""").forEach { body ->
            server.enqueue(MockResponse().setBody(body))
            val error = runCatching { verifier.verify(feishu()) }.exceptionOrNull()!!
            assertTrue(error is IntegrationException)
            assertFalse(error.toString().contains(secret))
        }
    }

    @Test fun responseSizeIsBounded() = runBlocking {
        server.enqueue(MockResponse().setBody("x".repeat(65_537)))
        val error = runCatching { verifier.verify(feishu()) }.exceptionOrNull()!!
        assertTrue(error.message.orEmpty().contains("过大"))
    }

    @Test fun invalidTelegramTokenNeverLeavesDevice() = runBlocking {
        val invalid = telegram().copy(fields = mapOf("bot_token" to "123:/other/endpoint?secret"))
        assertTrue(runCatching { verifier.verify(invalid) }.exceptionOrNull() is IntegrationException)
        assertEquals(0, server.requestCount)
    }

    @Test fun unsupportedPlatformCannotPerformARequest() = runBlocking {
        val unsupported = IntegrationConnection(platformId = "qq", label = "QQ", fields = mapOf("app_id" to "123", "app_secret" to "x"))
        assertTrue(runCatching { verifier.verify(unsupported) }.exceptionOrNull() is IntegrationException)
        assertEquals(0, server.requestCount)
    }

    @Test fun telegramMustReturnARealBotIdentity() = runBlocking {
        listOf("""{"ok":false,"description":"$token"}""", """{"ok":true,"result":{"id":1,"is_bot":false}}""").forEach { body ->
            server.enqueue(MockResponse().setBody(body))
            val error = runCatching { verifier.verify(telegram()) }.exceptionOrNull()!!
            assertTrue(error is IntegrationException)
            assertFalse(error.toString().contains(token))
        }
    }

    @Test fun cancellationStopsPendingVerificationWithoutMarkingSuccess() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        var completed = false
        val job = launch { verifier.verify(feishu()); completed = true }
        val observed = async(kotlinx.coroutines.Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) }
        assertNotNull(observed.await())
        withTimeout(2000) { job.cancelAndJoin() }
        assertFalse(completed)
        assertTrue(job.isCancelled)
    }

    @Test fun testSeamRejectsRemoteArbitraryHosts() {
        assertThrows(IllegalArgumentException::class.java) { IntegrationCredentialVerifier.loopbackForTests("https://untrusted.example/".toHttpUrl()) }
    }
}
