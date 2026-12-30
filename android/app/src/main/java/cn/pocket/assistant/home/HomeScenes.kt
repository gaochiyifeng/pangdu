package cn.pocket.assistant.home

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class HomeSceneStep(val route: String, val deviceId: String, val service: String, val data: String) {
    fun json() = JSONObject().put("route", route).put("device_id", deviceId).put("service", service).put("data", JSONObject(data))
    companion object {
        fun parse(o: JSONObject): HomeSceneStep {
            require(o.keys().asSequence().toSet() == setOf("route", "device_id", "service", "data")) { "场景步骤字段不正确。" }
            val route = o.getString("route"); require(route in setOf("native_ir", "home_assistant"))
            val id = o.getString("device_id"); require(id.length in 1..160)
            val service = o.getString("service")
            require(if (route == "native_ir") service == "remote" && runCatching { UUID.fromString(id) }.isSuccess else HomePolicy.validEntityId(id) && service.matches(Regex("[a-z_]{1,40}")))
            val data = o.getJSONObject("data").toString(); require(data.length <= 4000)
            return HomeSceneStep(route, id, service, data)
        }
    }
}
data class HomeScene(val id: String, val name: String, val steps: List<HomeSceneStep>, val allowed: Boolean = false) {
    fun json() = JSONObject().put("id", id).put("name", name).put("steps", JSONArray(steps.map { it.json() })).put("allowed", allowed)
    companion object {
        fun parse(o: JSONObject): HomeScene {
            val id = o.getString("id"); require(UUID.fromString(id).toString() == id)
            val name = o.getString("name").trim(); require(name.length in 1..60 && name.none(Char::isISOControl))
            val steps = o.getJSONArray("steps"); require(steps.length() in 1..20)
            require(o.get("allowed") is Boolean)
            return HomeScene(id, name, (0 until steps.length()).map { HomeSceneStep.parse(steps.getJSONObject(it)) }, o.getBoolean("allowed"))
        }
    }
}
data class HomeSceneRun(val id: String, val scene: HomeScene, val scheduledAt: Long, val expiresAt: Long,
    val status: String = "scheduled", val results: List<String> = emptyList(), val message: String = "") {
    fun json() = JSONObject().put("id", id).put("scene", scene.json()).put("scheduled_at", scheduledAt).put("expires_at", expiresAt)
        .put("status", status).put("results", JSONArray(results.map { JSONObject(it) })).put("message", message)
    companion object {
        fun parse(o: JSONObject): HomeSceneRun {
            val id = o.getString("id"); require(UUID.fromString(id).toString() == id)
            fun time(key: String): Long { val n = o.get(key); require(n is Int || n is Long); return (n as Number).toLong().also { require(it >= 0) } }
            val status = o.getString("status"); require(status in setOf("scheduled", "running", "completed", "partial", "failed", "cancelled", "expired", "unknown"))
            val a = o.getJSONArray("results"); require(a.length() <= 20)
            val values = (0 until a.length()).map { a.getJSONObject(it).toString().also { s -> require(s.length <= 4000) } }
            val at = time("scheduled_at"); val expires = time("expires_at"); require(expires >= at)
            return HomeSceneRun(id, HomeScene.parse(o.getJSONObject("scene")), at, expires, status, values, o.optString("message").take(500))
        }
    }
}

/** A one-shot best-effort mobile schedule. It never retries a submitted appliance command. */
class HomeSceneWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("run_id") ?: return Result.failure()
        return try { HomeTools.shared(applicationContext).executeScheduledScene(id); Result.success() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { Result.failure() }
    }
}
