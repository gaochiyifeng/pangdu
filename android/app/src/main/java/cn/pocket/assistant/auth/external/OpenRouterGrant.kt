package cn.pocket.assistant.auth.external

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One in-memory OpenRouter manual-code session. Create on explicit authorization,
 * open [authorizationUrl] externally and call [exchange] once on this same instance.
 * Discard on dismiss, cancellation, failure or process death. Never save the verifier
 * or code in saved state. Pass the key only to encrypted storage for the official API.
 *
 * https://openrouter.ai/docs/guides/overview/auth/oauth#headless-apps-ssh-servers-containers
 */
class OpenRouterGrant internal constructor(
    private val client: OkHttpClient?,
    private val clock: () -> Long = System::currentTimeMillis
) {
    constructor() : this(null)

    private val created = clock()
    private val started = System.nanoTime()
    private val verifier = AtomicReference<String?>(OAuthPkceHelper.generateCodeVerifier())

    val authorizationUrl: String = ExternalProvider.OPENROUTER.authEndpoint.toHttpUrl().newBuilder()
        .addQueryParameter("code_challenge", OAuthPkceHelper.generateCodeChallenge(checkNotNull(verifier.get())))
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("key_label", "胖嘟")
        .build().toString()

    // Wall time covers device sleep. The monotonic bound prevents a clock change extending a grant.
    private fun remainingMillis(): Long {
        val age = clock() - created
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        if (age !in 0L until LIFETIME_MS || elapsed !in 0L until LIFETIME_MS) throw Failure(EXPIRED)
        return LIFETIME_MS - maxOf(age, elapsed)
    }

    /** Any submission consumes this session, including a rejected code or an interrupted request. */
    suspend fun exchange(code: String): String {
        val secret = verifier.getAndSet(null) ?: throw Failure("本次授权已使用，请重新打开 OpenRouter 授权页。")
        currentCoroutineContext().ensureActive()
        val timeout = minOf(remainingMillis(), REQUEST_MS)
        if (!CODE.matches(code) || code.startsWith("sk-", ignoreCase = true)) {
            throw Failure("请重新授权并只粘贴页面显示的授权码，不要输入密钥或网址。")
        }
        return try {
            withTimeoutOrNull(timeout) {
                withContext(Dispatchers.IO) {
                    val http = client?.let { configure(it.newBuilder()) } ?: officialClient
                    val bytes = JSONObject().put("code", code).put("code_verifier", secret)
                        .put("code_challenge_method", "S256").toString().toByteArray(Charsets.UTF_8)
                    val request = Request.Builder().url(ExternalProvider.OPENROUTER.tokenEndpoint)
                        .header("Accept", "application/json")
                        .header("Cache-Control", "no-store")
                        .post(SingleUseBody(bytes)).build()
                    currentCoroutineContext().ensureActive()
                    remainingMillis()
                    val key = awaitKey(http.newCall(request))
                    remainingMillis()
                    key
                }
            } ?: throw Failure(TIMEOUT)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Failure) {
            throw e
        } catch (_: Exception) {
            // Exception messages, causes and upstream bodies may contain secrets.
            throw Failure(NETWORK)
        }
    }

    private suspend fun awaitKey(call: Call): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(
                    Failure(if (e is InterruptedIOException) TIMEOUT else NETWORK)
                )
            }

            override fun onResponse(call: Call, response: Response) {
                val key = try {
                    response.use { readKey(it) }
                } catch (e: Exception) {
                    val message = when (e) {
                        is Failure -> e.message ?: INVALID
                        is InterruptedIOException -> TIMEOUT
                        else -> INVALID
                    }
                    if (continuation.isActive) continuation.resumeWithException(Failure(message))
                    return
                }
                if (continuation.isActive) continuation.resume(key)
            }
        })
    }

    private fun readKey(response: Response): String {
        if (response.priorResponse != null || response.request.url.toString() != ExternalProvider.OPENROUTER.tokenEndpoint ||
            response.request.method != "POST" || response.code in 300..399) {
            throw Failure("已拒绝授权重定向，请重新从 OpenRouter 官方页面授权。")
        }
        when (response.code) {
            200 -> Unit
            400, 401, 403 -> throw Failure("授权码无效、已过期或与本次授权不匹配，请重新授权。")
            429 -> throw Failure("授权请求过于频繁，请稍后重新授权。")
            else -> throw Failure("OpenRouter 未完成授权，请稍后重新授权。")
        }
        val body = response.body ?: throw Failure(INVALID)
        val type = body.contentType()
        if (type == null || type.type != "application" || type.subtype != "json" || body.contentLength() > MAX_BYTES) {
            throw Failure(INVALID)
        }
        // Check the decoded stream too, including chunked and compressed responses.
        val source = body.source()
        if (source.request(MAX_BYTES + 1)) throw Failure(INVALID)
        val text = source.readUtf8()
        // The exchange response is a flat object. Android's lenient JSON reader
        // would otherwise accept a duplicate key, trailing input or deep nesting.
        if (text.count { it == '{' } != 1 || '[' in text || '\u0000' in text ||
            KEY_FIELD.findAll(text).take(2).count() != 1) throw Failure(INVALID)
        val quotedKey = KEY_PAIR.find(text)?.groupValues?.get(1) ?: throw Failure(INVALID)
        val parser = JSONTokener(text)
        val root = parser.nextValue() as? JSONObject ?: throw Failure(INVALID)
        val key = root.opt("key") as? String ?: throw Failure(INVALID)
        if (root.has("error") || parser.nextClean() != '\u0000' || key != quotedKey) throw Failure(INVALID)
        return key
    }

    private class Failure(message: String) : IllegalStateException(message)

    // Mark the body one-shot as well as disabling connection retries. OkHttp can
    // otherwise replay a POST on certain server-requested follow-ups (e.g. 503).
    private class SingleUseBody(private val bytes: ByteArray) : RequestBody() {
        private val written = AtomicBoolean()
        override fun contentType() = JSON
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            if (!written.compareAndSet(false, true)) throw IOException("授权请求不可重发。")
            try { sink.write(bytes) } finally { bytes.fill(0) }
        }
    }

    private companion object {
        const val LIFETIME_MS = 600_000L
        const val REQUEST_MS = 20_000L
        const val MAX_BYTES = 16_384L
        const val EXPIRED = "本次授权已过期，请重新打开 OpenRouter 授权页。"
        const val TIMEOUT = "授权请求超时，请重新授权。"
        const val NETWORK = "连接 OpenRouter 失败，请检查网络后重新授权。"
        const val INVALID = "OpenRouter 返回的授权结果无效，未保存密钥。"
        val CODE = Regex("[A-Za-z0-9_-]{1,1024}")
        val KEY_FIELD = Regex("\"key\"\\s*:")
        // https://www.openrouter.ai/docs/api_reference/authentication#accepted-credentials
        val KEY_PAIR = Regex("\"key\"\\s*:\\s*\"(sk-or-v1-[0-9a-f]{64})\"")
        val JSON = "application/json; charset=utf-8".toMediaType()
        val officialClient by lazy { configure(OkHttpClient.Builder()) }

        fun configure(builder: OkHttpClient.Builder) = builder
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES).cache(null)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS).callTimeout(REQUEST_MS, TimeUnit.MILLISECONDS)
            .build()
    }
}
