package cn.pocket.assistant.integrations.feishu

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** The notification is visible; the service never starts an Activity or resumes phone actions. */
class FeishuGatewayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runtime: FeishuGatewayRuntime? = null
    private var foreground = false
    private var latestStartId = 0
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟飞书接收", NotificationManager.IMPORTANCE_LOW))
        scope.launch { FeishuGatewayController.state.collect { if (foreground) getSystemService(NotificationManager::class.java).notify(ID, notification(it)) } }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == STOP) { FeishuGatewayController.stop(this); stopSelf(startId); return START_NOT_STICKY }
        val connectionId = intent?.getStringExtra("connection_id")
        if (connectionId == null || !connectionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { stopSelf(startId); return START_NOT_STICKY }
        try {
            startForeground(ID, notification(FeishuGatewayState(connectionId = connectionId, status = "正在启动飞书接收…")), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            foreground = true
        } catch (_: Exception) {
            foreground = false
            runtime?.close("系统未允许继续飞书接收", notifyService = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(ID)
            FeishuGatewayController.failStart(connectionId, "系统不允许启动飞书接收服务，请打开胖嘟后重试。")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runtime?.close("已切换飞书连接", notifyService = false)
        lateinit var next: FeishuGatewayRuntime
        val finished: () -> Unit = {
            if (runtime === next) { foreground = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(latestStartId) }
        }
        val testFactory = if (BuildConfig.DEBUG) runtimeFactoryForTests else null
        next = testFactory?.invoke(applicationContext, connectionId, finished)
            ?: FeishuGatewayRuntime(applicationContext, connectionId, onFinished = finished)
        runtime = next
        FeishuGatewayController.attach(next)
        next.start()
        return START_NOT_STICKY
    }
    private fun notification(state: FeishuGatewayState): Notification {
        val open = PendingIntent.getActivity(this, 41, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 42, Intent(this, FeishuGatewayService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("胖嘟 · 飞书接收中").setContentText(if (state.busy) "正在处理远程任务" else if (state.boundSenderOpenId == null) "等待绑定飞书账号" else "仅接收已绑定账号的单聊文字")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "停止接收", stop).build()
    }
    override fun onDestroy() {
        foreground = false; scope.cancel(); runtime?.close(notifyService = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ID)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "pangdu_feishu_gateway"
        private const val ID = 2004
        private const val STOP = "cn.pocket.assistant.STOP_FEISHU_GATEWAY"
        /** In-process instrumentation seam only; release builds ignore it and no Intent can select it. */
        @Volatile internal var runtimeFactoryForTests: ((Context, String, () -> Unit) -> FeishuGatewayRuntime)? = null
    }
}
