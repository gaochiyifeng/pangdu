package cn.pocket.assistant.pet

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Explicit Meshy-compatible protocol. Never forwards the API key to asset downloads. */
class MeshyClient(private val client: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .callTimeout(90, TimeUnit.SECONDS).build()) {
    fun validate(config: PetGenerationConfig) {
        val url = config.url.trim().toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) { "3D API 需填写无账号、查询参数的 HTTPS 基础地址。" }
        require(config.key.isNotBlank() && !config.key.contains('\n') && !config.key.contains('\r')) { "请填写有效的 3D API Key。" }
        require(config.model.isNotBlank()) { "请填写上游支持的 3D 型号。" }
    }
    fun endpoint(config: PetGenerationConfig, path: String): HttpUrl {
        validate(config)
        val base = config.url.trim().trimEnd('/')
        val prefix = if (base.endsWith("/openapi/v1")) base else "$base/openapi/v1"
        return "$prefix/$path".toHttpUrl()
    }
    suspend fun createModel(config: PetGenerationConfig, images: List<String>): String {
        require(images.size in 1..4) { "生成接口支持 1–4 张参考图片。" }
        val body = JSONObject().put("image_urls", JSONArray(images)).put("ai_model", config.model)
            .put("should_texture", true).put("should_remesh", true).put("target_polycount", 20000)
            .put("pose_mode", "a-pose").put("target_formats", JSONArray(listOf("glb")))
        return post(config, "multi-image-to-3d", body).getString("result").also(::validateTaskId)
    }
    suspend fun createRig(config: PetGenerationConfig, modelTask: String): String {
        validateTaskId(modelTask)
        return post(config, "rigging", JSONObject().put("input_task_id", modelTask).put("height_meters", 1.7))
            .getString("result").also(::validateTaskId)
    }
    suspend fun task(config: PetGenerationConfig, type: String, id: String): JSONObject {
        require(type in setOf("multi-image-to-3d", "rigging")); validateTaskId(id)
        return json(Request.Builder().url(endpoint(config, "$type/$id")).header("Authorization", "Bearer ${config.key}").build())
    }
    private suspend fun post(config: PetGenerationConfig, type: String, body: JSONObject): JSONObject = json(Request.Builder()
        .url(endpoint(config, type)).header("Authorization", "Bearer ${config.key}")
        .post(body.toString().toRequestBody("application/json".toMediaType())).build())
    private suspend fun json(request: Request): JSONObject = await(request).use { response ->
        if (!response.isSuccessful) throw IOException("3D 服务返回 HTTP ${response.code}，请在上游检查额度、权限和协议。")
        val body = response.body ?: throw IOException("3D 服务没有返回数据。")
        JSONObject(String(PetAssets.readLimited(body.byteStream(), 2 * 1024 * 1024), Charsets.UTF_8))
    }
    suspend fun download(url: String): ByteArray {
        val target = url.toHttpUrl()
        require(target.isHttps && target.username.isEmpty() && target.password.isEmpty()) { "只下载 HTTPS 3D 模型。" }
        return await(Request.Builder().url(target).build()).use { response ->
            require(response.isSuccessful) { "模型下载失败（HTTP ${response.code}），可稍后继续获取。" }
            val body = response.body ?: error("模型下载结果为空。")
            require(body.contentLength() <= GlbValidator.MAX_BYTES) { "模型超过 40 MB，请在上游降低面数与贴图大小。" }
            PetAssets.readLimited(body.byteStream(), GlbValidator.MAX_BYTES)
        }
    }
    private suspend fun await(request: Request): Response = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(IOException("3D 服务连接中断，请检查网络后继续获取已提交任务。")) }
            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) else response.close()
            }
        })
    }
    private fun validateTaskId(id: String) { require(id.length in 1..160 && id.all { it.isLetterOrDigit() || it in "-_" }) { "上游返回了无效的任务 ID。" } }
}
