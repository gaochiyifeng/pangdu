package cn.pocket.assistant.pet

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

/** User-started job survives leaving the configuration screen; never re-submits on restart. */
class PetGenerationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var destroyed = false
    private lateinit var prefs: PetPreferences
    private val api = MeshyClient()
    override fun onCreate() {
        super.onCreate(); running = true; prefs = PetPreferences(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟 3D 制作", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification("正在准备 3D 制作…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, notification("正在准备 3D 制作…"))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) { job?.cancel(); if (job == null) stopSelf(); return START_NOT_STICKY }
        if (job?.isActive == true) return START_NOT_STICKY
        val references = intent?.getIntExtra("reference_count", 0) ?: 0
        val resume = intent?.action == RESUME
        job = scope.launch {
            try {
                val config = PetConfigStore(this@PetGenerationService).load(); api.validate(config)
                val state = if (resume) JSONObject(prefs.generationTask.ifBlank { error("没有可继续的 3D 任务。") }) else JSONObject().put("origin", config.url.trim()).put("stage", "new")
                require(state.optString("origin") == config.url.trim()) { "生成服务地址已变化，请切回提交任务时的服务。" }
                require(state.optString("stage") !in setOf("model-submit-unknown", "rig-submit-unknown")) { "上一次提交结果未知。请在上游确认任务，避免重复产生费用；不要盲目重新提交。" }
                if (!resume) {
                    require(references in 1..4) { "请选择 1–4 张参考图。" }
                    update("正在上传参考图并创建 3D 任务…")
                    val images = (0 until references).map { index ->
                        val file = File(PetAssets.directory(this@PetGenerationService), "reference-$index.jpg")
                        require(file.isFile && file.length() <= 10 * 1024 * 1024) { "参考图片不存在或过大。" }
                        "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    }
                    state.put("stage", "model-submit-unknown"); saveState(state)
                    val modelId = api.createModel(config, images)
                    state.put("model", modelId).put("stage", "model"); saveState(state)
                    for (index in 0 until references) File(PetAssets.directory(this@PetGenerationService), "reference-$index.jpg").delete()
                }
                if (state.optString("stage") == "model") {
                    poll(config, "multi-image-to-3d", state.getString("model"), "生成立体模型")
                    state.put("stage", "rig-submit-unknown"); saveState(state)
                    update("模型已完成，正在申请骨骼与走路动画…")
                    val rigId = api.createRig(config, state.getString("model"))
                    state.put("rig", rigId).put("stage", "rig"); saveState(state)
                }
                require(state.optString("stage") == "rig") { "生成任务状态不支持，请检查上游记录。" }
                val result = poll(config, "rigging", state.getString("rig"), "绑定骨骼与走路动作")
                val url = result.optJSONObject("result")?.optJSONObject("basic_animations")?.optString("walking_glb_url").orEmpty()
                require(url.isNotBlank()) { "上游未返回带皮肤的走路 GLB。模型生成成功不代表有走路动画，请在上游补齐后导入。" }
                update("正在下载并检查走路模型…")
                val bytes = api.download(url)
                PetAssets.saveModel(this@PetGenerationService, bytes, "我的 3D 胖嘟 · ${config.name}")
                prefs.generationTask = ""
                update("3D 宠物已下载并通过文件检查，可以预览或启用。")
                withContext(Dispatchers.Main) { PetController.refresh(this@PetGenerationService) }
            } catch (e: CancellationException) {
                update("已停止本地等待。上游已提交的任务可能仍在运行和计费；可以继续获取结果。")
            } catch (e: Exception) {
                val raw = e.message.orEmpty().take(250)
                val key = runCatching { PetConfigStore(this@PetGenerationService).load().key }.getOrDefault("")
                update(if (key.isNotBlank()) raw.replace(key, "[已隐藏]") else raw.ifBlank { "3D 制作失败，可检查服务后继续。" })
            } finally { withContext(NonCancellable + Dispatchers.Main) { stopSelf() } }
        }
        return START_NOT_STICKY
    }
    private suspend fun poll(config: PetGenerationConfig, type: String, id: String, label: String): JSONObject {
        repeat(720) {
            currentCoroutineContext().ensureActive()
            val result = api.task(config, type, id)
            when (result.optString("status")) {
                "SUCCEEDED" -> return result
                "FAILED", "CANCELED" -> error("$label 未完成，请在上游查看任务 $id 的原因。")
                "PENDING", "IN_PROGRESS" -> update("$label · ${result.optInt("progress").coerceIn(0, 100)}%")
                else -> error("3D 服务返回了无法识别的任务状态。")
            }
            delay(5000)
        }
        error("等待已超过 1 小时。上游任务保留，可稍后继续获取。")
    }
    private fun saveState(value: JSONObject) { prefs.generationTask = value.toString() }
    private fun update(value: String) { prefs.generationStatus = value; if (!destroyed) getSystemService(NotificationManager::class.java).notify(ID, notification(value)) }
    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val intent = PetController.chatIntent(this, false).setAction(PetController.ACTION_OPEN_SETTINGS)
        val open = PendingIntent.getActivity(this, 41, intent, flags)
        val cancel = PendingIntent.getService(this, 42, Intent(this, PetGenerationService::class.java).setAction(CANCEL), flags)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("胖嘟 · 制作 3D 宠物").setContentText(text).setContentIntent(open).setOngoing(true).setSilent(true)
            .addAction(0, "停止等待", cancel).build()
    }
    override fun onDestroy() { destroyed = true; running = false; scope.cancel(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onTimeout(startId: Int, fgsType: Int) { job?.cancel(); stopSelf() }
    companion object {
        @Volatile var running = false; private set
        private const val CHANNEL = "pangdu_pet_generation"; private const val ID = 7302
        private const val CANCEL = "pet.generation.cancel"; private const val RESUME = "pet.generation.resume"
        @Synchronized fun start(context: Context, count: Int) {
            check(!running) { "已有 3D 制作任务，请先等待或停止。" }
            running = true
            try { ContextCompat.startForegroundService(context, Intent(context, PetGenerationService::class.java).putExtra("reference_count", count)) }
            catch (e: Exception) { running = false; throw e }
        }
        @Synchronized fun resume(context: Context) {
            check(!running) { "已有 3D 制作任务正在等待。" }
            running = true
            try { ContextCompat.startForegroundService(context, Intent(context, PetGenerationService::class.java).setAction(RESUME)) }
            catch (e: Exception) { running = false; throw e }
        }
        fun cancel(context: Context) { context.stopService(Intent(context, PetGenerationService::class.java)) }
    }
}
