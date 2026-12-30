package cn.pocket.assistant.auth.external

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class OpenRouterGrantTest {
    private val code = "fixture_code-123"
    private val key = "sk-or-v1-" + "ab12".repeat(16)
    private val ok = """{"key":"$key","user_id":"user_example"}"""
    private val json = "application/json; charset=utf-8".toMediaType()
    private val calls = AtomicInteger()
    private val now = AtomicLong(1000L)
    private var reply: (Interceptor.Chain) -> Response = { response(it.request()) }

    // Every response is synthetic. Even if an interceptor is accidentally removed, DNS is disabled.
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw IOException("Offline only")
        })
        .addInterceptor { chain ->
            calls.incrementAndGet()
            reply(chain)
        }.build()

    @After
    fun closeClient() {
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    private fun grant() = OpenRouterGrant(client, now::get)

    private fun response(
        request: Request,
        status: Int = 200,
        body: ResponseBody = ok.toResponseBody(json)
    ) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(status).message("private-fixture").body(body).build()

    private suspend fun rejected(grant: OpenRouterGrant, input: String = code): String {
        val error = requireNotNull(runCatching { grant.exchange(input) }.exceptionOrNull())
        assertTrue(error is IllegalStateException)
        val message = requireNotNull(error.message)
        assertTrue(message.any { it in '\u4e00'..'\u9fff' })
        assertFalse(message.contains(code) || message.contains(key) || message.contains("private-fixture"))
        assertNull(error.cause)
        return message
    }

    @Test
    fun defaultGrantHasFreshChallengeAndNoCallbackOrVerifier() {
        val url = OpenRouterGrant().authorizationUrl.toHttpUrl()
        assertEquals("https://openrouter.ai/auth", url.newBuilder().query(null).build().toString())
        assertEquals(3, url.querySize)
        assertEquals(setOf("code_challenge", "code_challenge_method", "key_label"), url.queryParameterNames)
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals("胖嘟", url.queryParameter("key_label"))
        val challenge = requireNotNull(url.queryParameter("code_challenge"))
        assertTrue(challenge.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertFalse(challenge == OpenRouterGrant().authorizationUrl.toHttpUrl().queryParameter("code_challenge"))
    }

    @Test
    fun postsMatchingVerifierOnceToOfficialEndpointWithoutCredentials(): Unit = runBlocking {
        val request = AtomicReference<Request>()
        val contents = AtomicReference<String>()
        reply = {
            val req = it.request()
            request.set(req)
            val buffer = Buffer()
            requireNotNull(req.body).writeTo(buffer)
            contents.set(buffer.readUtf8())
            response(req)
        }
        val grant = grant()
        assertTrue(grant.exchange(code) == key)
        val req = request.get()
        assertEquals("POST", req.method)
        assertEquals("https://openrouter.ai/api/v1/auth/keys", req.url.toString())
        assertNull(req.header("Authorization"))
        assertNull(req.header("Cookie"))
        assertEquals("no-store", req.header("Cache-Control"))
        val body = requireNotNull(req.body)
        assertTrue(body.isOneShot())
        assertTrue(runCatching { body.writeTo(Buffer()) }.exceptionOrNull() is IOException)
        val sent = JSONObject(contents.get())
        assertEquals(3, sent.length())
        assertTrue(code == sent.getString("code"))
        assertEquals("S256", sent.getString("code_challenge_method"))
        val verifier = sent.getString("code_verifier")
        assertTrue(verifier.matches(Regex("[A-Za-z0-9_-]{43,128}")))
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        assertTrue(grant.authorizationUrl.toHttpUrl().queryParameter("code_challenge") == challenge)
        rejected(grant)
        assertEquals(1, calls.get())
    }

    @Test
    fun rejectsPastedSecretsUrlsAndMalformedCodesLocallyAndConsumesGrant(): Unit = runBlocking {
        listOf("", " ", key, "SK-example", "https://example.invalid/?code=$code", "$code\n", "a".repeat(1025))
            .forEach { invalid ->
                val grant = grant()
                rejected(grant, invalid)
                rejected(grant)
            }
        assertEquals(0, calls.get())
    }

    @Test
    fun expiresAtTenMinutesOrOnClockRollbackBeforeSending(): Unit = runBlocking {
        val expired = grant()
        now.addAndGet(600_000L)
        assertTrue(rejected(expired).contains("过期"))
        val rollback = grant()
        now.decrementAndGet()
        assertTrue(rejected(rollback).contains("过期"))
        assertEquals(0, calls.get())
    }

    @Test
    fun discardsSuccessfulResponseAfterExpiry(): Unit = runBlocking {
        reply = {
            now.addAndGet(600_000L)
            response(it.request())
        }
        assertTrue(rejected(grant()).contains("过期"))
        assertEquals(1, calls.get())
    }

    @Test
    fun refusesRedirectsRetryRequestsAndUpstreamErrorsWithoutEcho(): Unit = runBlocking {
        val statuses = listOf(301, 302, 307, 308, 400, 401, 403, 408, 429, 503)
        for (status in statuses) {
            reply = {
                response(it.request(), status, "private-fixture:$code:$key".toResponseBody(json)).newBuilder()
                    .header("Location", "https://example.invalid/?code=$code")
                    .header("Retry-After", "0").build()
            }
            val grant = grant()
            rejected(grant)
            rejected(grant)
        }
        assertEquals(statuses.size, calls.get())
    }

    @Test
    fun refusesSuccessFromOtherOriginOrAfterPriorResponse(): Unit = runBlocking {
        reply = { response(it.request().newBuilder().url("https://example.invalid/").build()) }
        rejected(grant())
        reply = {
            val prior = response(it.request(), 307).newBuilder().body(null).build()
            response(it.request()).newBuilder().priorResponse(prior).build()
        }
        rejected(grant())
        assertEquals(2, calls.get())
    }

    @Test
    fun sanitizesNetworkAndTimeoutExceptionsWithoutRetry(): Unit = runBlocking {
        reply = { throw IOException("private-fixture:$code:$key") }
        assertTrue(rejected(grant()).contains("连接"))
        reply = { throw InterruptedIOException("private-fixture:$code:$key") }
        assertTrue(rejected(grant()).contains("超时"))
        assertEquals(2, calls.get())
    }

    @Test
    fun rejectsMalformedOrAmbiguousSuccessBodies(): Unit = runBlocking {
        val invalid = listOf(
            "", "{}", "null", """{"key":null}""", """{"key":123}""", """{"data":$ok}""",
            """{"key":"$key","error":"private-fixture"}""", """{"key":"$key","key":"$key"}""",
            "$ok private-fixture", "[$ok]", ok.replace("sk-or-v1-", "sk-or-v2-"),
            ok.replace("ab12", "AB12"), ok.replace(key, key.dropLast(1)),
            ok.replace(key, key + "0"), ok.replace(key, " $key"), """{"key":$key}"""
        )
        for (payload in invalid) {
            reply = { response(it.request(), body = payload.toResponseBody(json)) }
            rejected(grant())
        }
        reply = { response(it.request(), body = ok.toResponseBody("text/html".toMediaType())) }
        rejected(grant())
        assertEquals(invalid.size + 1, calls.get())
    }

    @Test
    fun checksAdvertisedAndStreamingResponseLimits(): Unit = runBlocking {
        val oversized = ok.padEnd(16_385)
        reply = { response(it.request(), body = oversized.toResponseBody(json)) }
        rejected(grant())
        reply = {
            val body = object : ResponseBody() {
                private val bytes = Buffer().writeUtf8(oversized)
                override fun contentType() = json
                override fun contentLength() = -1L
                override fun source() = bytes
            }
            response(it.request(), body = body)
        }
        rejected(grant())
        assertEquals(2, calls.get())
    }

    @Test
    fun concurrentReuseFailsAndCancellationReachesCall(): Unit = runBlocking {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        reply = {
            started.countDown()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!it.call().isCanceled() && System.nanoTime() < end) Thread.sleep(5)
            if (it.call().isCanceled()) cancelled.countDown()
            throw IOException("private-fixture:$code")
        }
        val grant = grant()
        val job = launch(Dispatchers.Default) { grant.exchange(code) }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(rejected(grant).contains("已使用"))
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
        assertTrue(cancelled.await(3, TimeUnit.SECONDS))
        rejected(grant)
        assertEquals(1, calls.get())
    }
}
