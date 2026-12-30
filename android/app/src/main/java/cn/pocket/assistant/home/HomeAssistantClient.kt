package cn.pocket.assistant.home

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HomeRequestException(
    message: String,
    val outcomeUnknown: Boolean = false,
    val resultCode: String = if (outcomeUnknown) "OUTCOME_UNKNOWN" else "HOME_REQUEST_ERROR"
) : Exception(message)

/** The only transport used by production; endpoint paths and redirection are never model-controlled. */
class HomeAssistantClient(
    private val connection: HomeConnection,
    client: OkHttpClient = OkHttpClient()
) {
    private val base = HomePolicy.connection(connection.url, connection.token).let { HomePolicy.endpoint(it.url) }
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()

    fun cancel() { http.dispatcher.cancelAll() }

    suspend fun test(): Unit {
        val json = objectResponse(get("api/"))
        require(json.optString("message").contains("API", ignoreCase = true)) { "该地址未返回 Home Assistant API 状态。" }
    }

    suspend fun entities(): List<HomeEntity> {
        val array = arrayResponse(get("api/states"))
        require(array.length() <= 5000) { "设备列表过大，请缩小 Home Assistant 账号权限范围。" }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(HomePolicy::parseEntity) }.distinctBy { it.id }
    }

    suspend fun services(): Set<String> = HomePolicy.parseServices(arrayResponse(get("api/services")))

    suspend fun entity(id: String): HomeEntity {
        require(HomePolicy.validEntityId(id)) { "设备 ID 不受支持。" }
        val value = HomePolicy.parseEntity(objectResponse(get("api/states/$id")))
            ?: throw HomeRequestException("设备返回的状态格式不受支持。")
        require(value.id == id) { "服务器返回了其他设备的状态，已拒绝使用。" }
        return value
    }

    suspend fun control(action: HomeAction, submit: (() -> Unit) -> Unit = { it() }) {
        require(HomePolicy.validEntityId(action.entityId) && action.entityId.substringBefore('.') == action.domain) { "设备操作不正确。" }
        val allowed = setOf("turn_on", "turn_off", "set_temperature", "set_hvac_mode", "set_fan_mode", "set_swing_mode", "set_preset_mode", "set_humidity", "volume_set", "volume_mute", "set_percentage")
        require(action.service in allowed) { "该服务不受支持。" }
        val request = request("api/services/${action.domain}/${action.service}")
            .post(action.data.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        send(request, mutation = true, submit = submit)
    }

    private fun request(path: String): Request.Builder = Request.Builder()
        .url(base.newBuilder().addPathSegments(path).build())
        .header("Authorization", "Bearer ${connection.token}").header("Accept", "application/json")
    private suspend fun get(path: String): String = send(request(path).get().build(), mutation = false)
    private fun objectResponse(text: String): JSONObject = try { JSONObject(text) }
        catch (_: Exception) { throw HomeRequestException("Home Assistant 返回了无法识别的数据。") }
    private fun arrayResponse(text: String): JSONArray = try { JSONArray(text) }
        catch (_: Exception) { throw HomeRequestException("Home Assistant 返回了无法识别的设备或服务列表。") }

    private suspend fun send(request: Request, mutation: Boolean, submit: (() -> Unit) -> Unit = { it() }): String = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(HomeRequestException(
                    if (mutation) "请求中断，家电是否执行未知；不会自动重发，请先读取状态。" else "无法连接 Home Assistant，请检查网络、地址和可信证书。", mutation))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val value = response.use {
                        if (!it.isSuccessful) throw HomeRequestException(when (it.code) {
                            401, 403 -> "Home Assistant 拒绝授权，请检查令牌和账号权限。"
                            in 300..399 -> "Home Assistant 返回了重定向；请填写最终 HTTPS 地址。"
                            404 -> "Home Assistant 未找到接口或设备。"
                            else -> "Home Assistant 请求未完成（HTTP ${it.code}）。"
                        }, mutation && it.code >= 500, when (it.code) {
                            401, 403 -> "HOME_AUTHORIZATION_DENIED"
                            404 -> "HOME_NOT_FOUND"
                            in 300..399 -> "HOME_REDIRECT_REJECTED"
                            in 500..599 -> if (mutation) "OUTCOME_UNKNOWN" else "HOME_REQUEST_ERROR"
                            else -> "HOME_REQUEST_ERROR"
                        })
                        if (mutation) return@use ""
                        val body = it.body ?: throw HomeRequestException("Home Assistant 返回了空数据。")
                        val limit = 2L * 1024 * 1024
                        if (body.contentLength() > limit || body.source().request(limit + 1)) throw HomeRequestException("Home Assistant 返回数据超过 2 MB 限制。")
                        body.string()
                    }
                    if (continuation.isActive) continuation.resume(value)
                } catch (e: Exception) {
                    val safe = if (e is HomeRequestException) e else HomeRequestException("Home Assistant 响应读取失败。", mutation)
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        }
        try { submit { if (continuation.isActive) call.enqueue(callback) } }
        catch (e: Exception) { call.cancel(); if (continuation.isActive) continuation.resumeWithException(e) }
    }
}
