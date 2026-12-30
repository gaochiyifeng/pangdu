package cn.pocket.assistant

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

class TaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine get() = (application as PangduApplication).assistant
    private var watcher: Job? = null
    private var latestStartId = 0
    // Only this instance's accepted starts belong to its teardown. A new start may
    // already be queued while an idle old instance is being destroyed.
    private val acceptedTasks = mutableSetOf<String>()
    private val taskCount get() = engine.serviceTaskCount + BackgroundWorkRegistry.count
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟任务", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == STOP) {
            val requested = intent.getStringExtra("task_id")
            engine.stopServiceTask(requested)
            BackgroundWorkRegistry.cancel(requested)
            watchTasks()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP_ALL) {
            engine.stopServiceTasks()
            BackgroundWorkRegistry.cancelAll()
            watchTasks()
            return START_NOT_STICKY
        }
        val requested = intent?.getStringExtra("task_id")
        requested?.let(acceptedTasks::add)
        // Even a very short job may finish before this start intent arrives. Fulfil the
        // foreground-service contract first; stopping early can leave Android's timer armed.
        try { startForeground(ID, notification("正在处理你的任务"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        catch (_: Exception) {
            engine.stopServiceTask(requested)
            BackgroundWorkRegistry.cancel(requested)
            engine.notify("系统不允许启动后台任务服务，请打开助手后重试。")
            watcher?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!engine.ownsServiceTask(requested) && !BackgroundWorkRegistry.contains(requested) && taskCount == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        watchTasks()
        return START_NOT_STICKY
    }
    private fun watchTasks() {
        if (watcher?.isActive != true) watcher = scope.launch {
            delay(400)
            while (taskCount > 0) {
                val status = listOf(engine.serviceTaskStatus.takeIf { engine.serviceTaskCount > 0 }, BackgroundWorkRegistry.status.takeIf { BackgroundWorkRegistry.count > 0 }).filterNotNull().joinToString(" · ")
                getSystemService(NotificationManager::class.java).notify(ID, notification(status))
                delay(1200)
            }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(latestStartId)
        }
    }
    private fun notification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 30, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 31, Intent(this, TaskService::class.java).setAction(STOP_ALL), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("胖嘟正在工作").setContentText(status.take(100)).setContentIntent(open).setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "停止所有后台任务", stop).build()
    }
    override fun onDestroy() {
        acceptedTasks.forEach { engine.stopServiceTask(it); BackgroundWorkRegistry.cancel(it) }
        scope.cancel()
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "pangdu_tasks"
        private const val ID = 2001
        private const val STOP = "cn.pocket.assistant.STOP_TASK"
        private const val STOP_ALL = "cn.pocket.assistant.STOP_SERVICE_TASKS"
        fun start(context: Context, taskId: String): Boolean = try { ContextCompat.startForegroundService(context, Intent(context, TaskService::class.java).putExtra("task_id", taskId)); true } catch (_: Exception) { false }
    }
}
