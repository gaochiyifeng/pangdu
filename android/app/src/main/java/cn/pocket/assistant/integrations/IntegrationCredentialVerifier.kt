package cn.pocket.assistant.integrations

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Read-only identity checks. Never follows a redirect, logs a URL, or sends a chat message. */
class IntegrationCredentialVerifier private constructor(
    client: OkHttpClient,
    private val feishuBase: HttpUrl,
    private val telegramBase: HttpUrl
) {
    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    constructor() : this(OkHttpClient(), "https://open.feishu.cn/".toHttpUrl(), "https://api.telegram.org/".toHttpUrl())

    suspend fun verify(value: IntegrationConnection): IntegrationVerification {
        val config = IntegrationValidation.normalize(value, requireComplete = true)
        val summary = when (config.platformId) {
            "feishu" -> verifyFeishu(config)
            "telegram" -> verifyTelegram(config)
            else -> throw IntegrationException("此平台当前仅提供配置和教程，凭据测试尚未接入。")
        }
        return IntegrationVerification(config.platformId, config.fingerprint(), summary)
    }

    private suspend fun verifyFeishu(config: IntegrationConnection): String {
        val appId = config.fields.getValue("app_id")
        if (!Regex("[A-Za-z0-9_-]{1,200}").matches(appId)) throw IntegrationException("App ID 格式不正确。")
        val body = JSONObject().put("app_id", appId).put("app_secret", config.fields.getValue("app_secret"))
        val response = execute(Request.Builder().url(feishuBase.resolve("open-apis/auth/v3/tenant_access_token/internal")!!)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build())
        if (!response.has("code") || response.optInt("code", -1) != 0) throw IntegrationException("飞书未通过凭据验证，请检查应用 ID、Secret 和应用状态。")
        if (response.optString("tenant_access_token", "").isBlank() || response.optLong("expire", 0) <= 0) {
            throw IntegrationException("飞书返回的凭据验证结果不完整。")
        }
        // The short-lived access token is deliberately discarded, not returned or persisted.
        return "飞书应用凭据有效；尚未验证消息权限、机器人发布或网关接收。"
    }

    private suspend fun verifyTelegram(config: IntegrationConnection): String {
        val token = config.fields.getValue("bot_token")
        if (!Regex("[0-9]{1,20}:[A-Za-z0-9_-]{20,256}").matches(token)) throw IntegrationException("Bot Token 格式不正确，请复制 BotFather 提供的完整令牌。")
        val url = telegramBase.newBuilder().addPathSegment("bot$token").addPathSegment("getMe").build()
        val response = execute(Request.Builder().url(url).get().build())
        if (!response.optBoolean("ok", false)) throw IntegrationException("Telegram 未通过凭据验证，请检查 Bot Token。")
        val result = response.optJSONObject("result") ?: throw IntegrationException("Telegram 返回的机器人信息不完整。")
        if (!result.optBoolean("is_bot", false) || result.optLong("id", 0) <= 0) throw IntegrationException("Telegram 未返回有效机器人身份。")
        val username = result.optString("username", "")
        val suffix = if (Regex("[A-Za-z0-9_]{1,64}").matches(username)) "（@$username）" else ""
        return "Telegram 机器人凭据有效$suffix；尚未接收或发送任何消息。"
    }

    private suspend fun execute(request: Request): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IntegrationException("无法完成验证，请检查网络后重试。"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val json = response.use {
                        if (it.code in 300..399) throw IntegrationException("官方接口返回重定向，已拒绝转发凭据。")
                        if (it.code == 401 || it.code == 403) throw IntegrationException("平台拒绝授权，请检查凭据或应用权限。")
                        if (it.code == 429) throw IntegrationException("平台暂时限流，请稍后再验证。")
                        if (!it.isSuccessful) throw IntegrationException("官方接口请求失败（HTTP ${it.code}）。")
                        val body = it.body ?: throw IntegrationException("官方接口未返回验证数据。")
                        val limit = 64L * 1024
                        if (body.contentLength() > limit || body.source().request(limit + 1)) throw IntegrationException("验证响应过大，已停止读取。")
                        JSONObject(body.string())
                    }
                    if (continuation.isActive) continuation.resume(json)
                } catch (e: Exception) {
                    val safe = if (e is IntegrationException) e else IntegrationException("官方接口返回了无法识别的验证结果。")
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        })
    }

    companion object {
        /** Test-only seam limited to loopback; production callers cannot supply arbitrary API hosts. */
        internal fun loopbackForTests(base: HttpUrl, client: OkHttpClient = OkHttpClient()): IntegrationCredentialVerifier {
            require(base.host in setOf("localhost", "127.0.0.1", "::1") && base.encodedPath == "/")
            require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
            return IntegrationCredentialVerifier(client, base, base)
        }
    }
}
