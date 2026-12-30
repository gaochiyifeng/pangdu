package cn.pocket.assistant.integrations.feishu

import cn.pocket.assistant.integrations.*
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Explicit bot identity. Does not use a user token, follow redirects, or retry mutations. */
internal class FeishuSender private constructor(client: OkHttpClient, private val base: HttpUrl) {
    constructor() : this(OkHttpClient(), "https://open.feishu.cn/".toHttpUrl())
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    suspend fun token(connection: IntegrationConnection): String {
        val body = JSONObject().put("app_id", connection.fields.getValue("app_id")).put("app_secret", connection.fields.getValue("app_secret"))
        val result = request(base.resolve("open-apis/auth/v3/tenant_access_token/internal")!!, body, null)
        val token = result.opt("tenant_access_token") as? String
        require(OutboundDelivery.code(result, "code") == 0 && token != null && token.length in 1..8192 &&
            !token.equals("null", true) && token.all { it.code in 33..126 }) { "飞书应用授权失败，请重新验证凭据。本次没有提交消息。" }
        return token
    }

    suspend fun send(token: String, target: MessageTarget, text: String, requestId: String): IntegrationSendReceipt {
        val url = base.resolve("open-apis/im/v1/messages")!!.newBuilder().addQueryParameter("receive_id_type", target.receiveIdType).build()
        val body = JSONObject().put("receive_id", target.receiveId).put("msg_type", "text")
            .put("content", JSONObject().put("text", text).toString()).put("uuid", requestId)
        val result = request(url, body, token)
        val receipt = OutboundDelivery.feishu(result)
        if (receipt.state == IntegrationDeliveryState.FAILED) {
            val code = OutboundDelivery.code(result, "code")
            throw IntegrationException("飞书未接受发送（错误码 $code）。请核对机器人消息权限、对象可用范围，以及机器人是否已加入目标群。")
        }
        return receipt
    }

    private suspend fun request(url: HttpUrl, body: JSONObject, token: String?): JSONObject = suspendCancellableCoroutine { continuation ->
        val payload = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url(url).post(if (token != null) payload.singleSubmission() else payload)
        token?.let { request.header("Authorization", "Bearer $it") }
        val call = http.newCall(request.build()); continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IOException(
                    if (token == null) "飞书应用授权连接中断，本次没有提交消息。" else "飞书发送连接中断，结果未知，请先核对。"))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val json = response.use {
                        if (!it.isSuccessful) {
                            if (token != null && OutboundDelivery.rejectedHttp(it.code))
                                throw IntegrationException("飞书拒绝本次发送（HTTP ${it.code}），请核对机器人权限和接收对象。")
                            throw IOException("飞书接口返回 HTTP ${it.code}，消息未获明确回执。")
                        }
                        val data = requireNotNull(it.body)
                        require(data.contentLength() <= 64 * 1024 && !data.source().request(64 * 1024 + 1L))
                        OutboundDelivery.envelope(data.string())
                    }
                    if (continuation.isActive) continuation.resume(json)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e as? IntegrationException
                        ?: IOException(if (token == null) "飞书应用授权未完成，本次没有提交消息。" else "飞书未返回明确回执，发送结果未知。"))
                }
            }
        })
    }
    companion object {
        internal fun loopbackForTests(base: HttpUrl) : FeishuSender { require(base.host in setOf("localhost", "127.0.0.1", "::1")); return FeishuSender(OkHttpClient(), base) }
    }
}
