package cn.pocket.assistant.background

import android.content.Context
import android.os.Process
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/** Experimental independent-display transport. This is not an accessibility/foreground fallback. */
class BackgroundBridgeClient(context: Context) {
    private val app = context.applicationContext
    private val configFile = BackgroundBinderHub.configFile(app)
    val isActivated: Boolean get() = configFile.isFile
    val isConnected: Boolean get() = availability().readyForProbe
    fun availability(): BackgroundAvailability {
        if (!configFile.isFile) return BackgroundAvailability.evaluate(null, Process.myUid(), app.packageName, app.applicationInfo.sourceDir, false)
        return try {
            val config = BackgroundBinderHub.readConfig(app)
            BackgroundAvailability.evaluate(config, Process.myUid(), app.packageName, app.applicationInfo.sourceDir, BackgroundBinderHub.current(config) != null)
        } catch (_: BackgroundBridgeException) {
            BackgroundAvailability(true, false, false, "invalid_activation", "配对资料无法读取，请重新激活；应用授权仍保留。")
        }
    }
    suspend fun status(expectedDisplayId: Int? = null): JSONObject = request("status", expected(expectedDisplayId))
    suspend fun create(width: Int = 540, height: Int = 960, dpi: Int = 240): JSONObject =
        request("create", JSONObject().put("width", width).put("height", height).put("dpi", dpi))
    suspend fun launch(packageName: String, expectedDisplayId: Int? = null, beforeDispatch: (() -> Unit)? = null): JSONObject =
        request("launch", expected(expectedDisplayId).put("package", packageName), beforeDispatch)
    suspend fun tap(x: Int, y: Int, expectedDisplayId: Int? = null): JSONObject = request("tap", expected(expectedDisplayId).put("x", x).put("y", y))
    suspend fun back(expectedDisplayId: Int, beforeDispatch: (() -> Unit)? = null): JSONObject = request("back", expected(expectedDisplayId), beforeDispatch)
    suspend fun release(expectedDisplayId: Int? = null): JSONObject = request("release", expected(expectedDisplayId))
    suspend fun stop(): JSONObject = request("shutdown")
    suspend fun screenshot(expectedDisplayId: Int? = null): BackgroundScreenshot {
        val response = request("screenshot", expected(expectedDisplayId))
        return BackgroundScreenshot(Base64.decode(response.getString("pngBase64"), Base64.NO_WRAP), response.getInt("width"), response.getInt("height"), response.getLong("capturedAtElapsedMs"), response.getLong("ageMs"))
    }
    /** Forget activation locally; stopping the shell helper is a separate explicit action. */
    fun forgetActivation() {
        BackgroundBinderHub.forget()
        android.util.AtomicFile(configFile).delete()
    }
    private fun expected(displayId: Int?) = JSONObject().apply {
        if (displayId != null) { require(displayId > 0) { "独立屏 ID 必须大于零。" }; put("expectedDisplayId", displayId) }
    }

    private suspend fun request(operation: String, arguments: JSONObject = JSONObject(), beforeDispatch: (() -> Unit)? = null): JSONObject = withContext(Dispatchers.IO) {
        val config = BackgroundBinderHub.readConfig(app)
        if (config.optInt("version") != 2 || config.optInt("appUid") != Process.myUid() ||
            config.optString("appPackage") != app.packageName || config.optString("appApk") != app.applicationInfo.sourceDir)
            throw BackgroundBridgeException("invalid_activation", "后台助手 UID 与当前安装不匹配，请重新激活。")
        val binder = BackgroundBinderHub.current(config)
            ?: throw BackgroundBridgeException("helper_unavailable", "后台助手尚未完成 Binder 交接或连接已失效，请等待连接或重新激活。")
        coroutineContext.ensureActive()
        // Last authorization check is after the IO hop/config read and immediately before the Binder call.
        // Keep it outside transport error handling so revoked scopes/cancellation retain their real code.
        beforeDispatch?.invoke()
        try {
            val payload = arguments.put("op", operation).put("token", config.getString("token")).toString()
            val response = JSONObject(BackgroundBinderContract.request(binder, payload))
            if (!response.optBoolean("ok")) throw BackgroundBridgeException(response.optString("code", "helper_error"), response.optString("message", "后台操作未完成。"))
            response
        } catch (error: BackgroundBridgeException) { throw error }
        catch (_: Exception) { throw BackgroundBridgeException("helper_unavailable", "后台助手 Binder 连接已失效；未自动重试动作，请核对状态后重新连接。") }
    }
}

data class BackgroundScreenshot(val png: ByteArray, val width: Int, val height: Int, val capturedAtElapsedMs: Long, val ageMs: Long)
class BackgroundBridgeException(val code: String, message: String) : Exception(message)
