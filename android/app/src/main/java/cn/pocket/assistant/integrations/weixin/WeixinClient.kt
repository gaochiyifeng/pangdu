/* Mika Apache-2.0 / Tencent MIT protocol adaptation. Source revisions: licenses/WEIXIN_SOURCES.md. */
package cn.pocket.assistant.integrations.weixin

import cn.pocket.assistant.integrations.OutboundDelivery
import cn.pocket.assistant.integrations.singleSubmission
import cn.pocket.assistant.storage.readNBytesCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class WeixinClient(client: OkHttpClient = OkHttpClient(), private val testOrigin: String? = null) {
    private val http = client.newBuilder().connectTimeout(15, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS).callTimeout(55, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val base get() = testOrigin ?: WeixinProtocol.BASE_URL
    suspend fun startLogin(): WeixinQr = WeixinProtocol.qr(request(base, "get_bot_qrcode", JSONObject().put("local_token_list", JSONArray()), query = mapOf("bot_type" to "3")))
    suspend fun pollLogin(qr: String, baseUrl: String = base, verifyCode: String? = null): WeixinLoginStatus = WeixinProtocol.login(
        request(baseUrl, "get_qrcode_status", null, query = buildMap { put("qrcode", qr); if (!verifyCode.isNullOrBlank()) put("verify_code", verifyCode) }), testOrigin)
    suspend fun updates(account: WeixinAccount, cursor: String, timeoutMs: Long = 35000): WeixinUpdates = WeixinProtocol.updates(
        request(account.baseUrl, "getupdates", JSONObject().put("get_updates_buf", cursor).put("base_info", WeixinProtocol.baseInfo()), account.token, timeoutMs = timeoutMs + 5000))
    suspend fun reply(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String) {
        val response = request(account.baseUrl, "sendmessage", WeixinProtocol.send(account, message, text, clientId), account.token, timeoutMs = 20000)
        if (listOf("ret", "errcode").any { response.has(it) && OutboundDelivery.code(response, it) == null })
            throw IOException("微信回执格式异常，发送结果未知。")
        WeixinProtocol.checkError(response)
        if (OutboundDelivery.code(response, "ret") != 0) throw IOException("微信未返回明确发送回执，结果未知，不自动重发。")
    }
    private suspend fun request(baseUrl: String, endpoint: String, body: JSONObject?, token: String? = null,
        query: Map<String, String> = emptyMap(), timeoutMs: Long = 40000): JSONObject {
        val trusted = WeixinProtocol.trustedBase(baseUrl, testOrigin)
        val sending = endpoint == "sendmessage"
        val url = trusted.toHttpUrl().newBuilder().addPathSegments("ilink/bot/$endpoint").apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val request = Request.Builder().url(url).header("iLink-App-Id", "bot").header("iLink-App-ClientVersion", WeixinProtocol.versionCode(WeixinProtocol.VERSION))
        if (body == null) request.get() else {
            request.header("AuthorizationType", "ilink_bot_token").header("X-WECHAT-UIN", WeixinProtocol.randomUin())
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    .let { if (sending) it.singleSubmission() else it })
            if (token != null) request.header("Authorization", "Bearer $token")
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request.build()).apply { timeout().timeout(timeoutMs.coerceIn(5000, 65000), TimeUnit.MILLISECONDS) }
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("微信网络连接未完成。", e)) }
                override fun onResponse(call: Call, response: Response) { response.use {
                    try {
                        if (!it.isSuccessful) {
                            if (sending && !OutboundDelivery.rejectedHttp(it.code)) throw IOException("微信未返回明确回执，发送结果未知。")
                            throw WeixinApiException(it.code, "微信 HTTP ${it.code}；请检查连接或绑定。")
                        }
                        val bytes = it.body?.byteStream()?.readNBytesCompat(1024 * 1024 + 1) ?: throw IOException("微信响应为空。")
                        if (sending && (bytes.isEmpty() || bytes.size > 1024 * 1024)) throw IOException("微信回执缺失或过长，发送结果未知。")
                        require(bytes.isNotEmpty() && bytes.size <= 1024 * 1024) { "微信响应超出限制。" }
                        val value = if (sending) OutboundDelivery.envelope(String(bytes, Charsets.UTF_8))
                            else JSONObject(String(bytes, Charsets.UTF_8)).also(WeixinProtocol::checkError)
                        if (continuation.isActive) continuation.resume(value)
                    } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
                } }
            })
        }
    }
}
