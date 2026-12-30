package cn.pocket.assistant.feedback

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal interface FeedbackApi {
    suspend fun submit(draft: FeedbackDraft): FeedbackReceipt
    suspend fun lookup(receipt: FeedbackReceipt): FeedbackReceipt
}

/** Independent from model clients: feedback never inherits model credentials, cookies or redirects. */
internal class FeedbackClient private constructor(private val endpoint: HttpUrl, private val http: OkHttpClient) : FeedbackApi {
    constructor() : this(FEEDBACK_ENDPOINT.toHttpUrl(), httpClient())

    override suspend fun submit(draft: FeedbackDraft): FeedbackReceipt {
        val request = Request.Builder().url(endpoint).header("Accept", "application/json")
            .post(draft.payload().toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return FeedbackCodec.receipt(fetch(request, setOf(200, 201))).copy(summary = draft.message.trim().take(200))
    }

    override suspend fun lookup(receipt: FeedbackReceipt): FeedbackReceipt {
        if (!validReceiptId(receipt.id) || !validLookupToken(receipt.lookupToken))
            throw FeedbackException("invalid_receipt", "本地回执无效，无法查询。")
        val request = Request.Builder().url(endpoint.newBuilder().addPathSegment(receipt.id).build())
            .header("Accept", "application/json").header("Cache-Control", "no-store")
            .header("Authorization", "Bearer ${receipt.lookupToken}").build()
        return FeedbackCodec.receipt(fetch(request, setOf(200)), receipt.lookupToken, receipt.id).copy(summary = receipt.summary)
    }

    private suspend fun fetch(request: Request, successCodes: Set<Int>): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(FeedbackException("network_error", "网络连接未完成，草稿已保留；重试不会重复提交。"))
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!continuation.isActive) return
                        if (response.code in 300..399) throw FeedbackException("redirect_refused", "反馈服务地址发生变化，请稍后重试或检查更新。")
                        if (response.code !in successCodes) throw FeedbackException("http_${response.code}", when (response.code) {
                            400, 422 -> "反馈内容未通过检查，请修改后重试。"
                            401, 403, 404 -> "暂时无法读取此回执，请稍后重试。"
                            409 -> "此草稿编号已使用，请修改内容后重新提交。"
                            413 -> "反馈内容过长，请精简后重试。"
                            429 -> "提交或查询过于频繁，请稍后重试。"
                            else -> "反馈服务暂时不可用，请稍后重试。"
                        })
                        val body = response.body ?: throw FeedbackException("empty_response", "反馈服务返回空内容，请稍后重试。")
                        if (body.contentLength() > 64 * 1024) throw FeedbackException("large_response", "反馈服务返回内容过大。")
                        val bytes = ByteArrayOutputStream().use { output ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(4096)
                                while (true) {
                                    if (!continuation.isActive) return
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > 64 * 1024) throw FeedbackException("large_response", "反馈服务返回内容过大。")
                                    output.write(buffer, 0, count)
                                }
                            }
                            output.toByteArray()
                        }
                        if (continuation.isActive) continuation.resume(JSONObject(bytes.toString(Charsets.UTF_8)))
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(if (error is FeedbackException) error
                            else FeedbackException("invalid_response", "反馈结果暂时无法读取；草稿已保留，可安全重试。"))
                    }
                }
            }
        })
    }

    companion object {
        private fun httpClient(): OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

        /** Only unit tests may use HTTP, and only a literal loopback host. Production has no editable endpoint. */
        internal fun forLoopbackTest(url: HttpUrl): FeedbackClient {
            require(url.scheme == "http" && url.host in setOf("127.0.0.1", "::1") && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
            return FeedbackClient(url, httpClient())
        }
    }
}
