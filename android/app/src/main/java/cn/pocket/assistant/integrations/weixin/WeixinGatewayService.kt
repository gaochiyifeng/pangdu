package cn.pocket.assistant.integrations.weixin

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

/** Visible, explicitly started service; does not auto-open an Activity or restart after force-stop. */
class WeixinGatewayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runtime: WeixinGatewayRuntime? = null
    private var foreground = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟微信接收", NotificationManager.IMPORTANCE_LOW))
        scope.launch { WeixinGatewayController.state.collect { if (foreground) getSystemService(NotificationManager::class.java).notify(ID, notification(it)) } }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { WeixinGatewayController.stop(this); stopSelf(startId); return START_NOT_STICKY }
        val id = intent?.getStringExtra("connection_id")
        if (id == null || !id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { stopSelf(startId); return START_NOT_STICKY }
        try { startForeground(ID, notification(WeixinGatewayState(id)), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE); foreground = true }
        catch (_: Exception) {
            foreground = false
            runtime?.close("系统未允许继续微信接收", notifyService = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(ID)
            WeixinGatewayController.failStart(id, "系统拒绝启动微信接收，请打开胖嘟后重试。")
            stopSelf(startId); return START_NOT_STICKY
        }
        runtime?.close("切换微信连接", notifyService = false)
        lateinit var next: WeixinGatewayRuntime
        val finished: () -> Unit = { if (runtime === next) { foreground = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
        val testFactory = if (BuildConfig.DEBUG) runtimeFactoryForTests else null
        next = testFactory?.invoke(applicationContext, id, finished)
            ?: WeixinGatewayRuntime(applicationContext, id, onFinished = finished)
        runtime = next; WeixinGatewayController.attach(next); next.start()
        return START_NOT_STICKY
    }
    private fun notification(state: WeixinGatewayState): Notification {
        val open = PendingIntent.getActivity(this, 51, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 52, Intent(this, WeixinGatewayService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("胖嘟 · 微信接收")
            .setContentText(if (state.busy) "正在处理绑定账号的任务" else "仅接收绑定账号的单聊文字")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).addAction(android.R.drawable.ic_media_pause, "停止接收", stop).build()
    }
    override fun onDestroy() {
        // Closing the runtime publishes a final state; stop collection first to avoid recreating a removed notification.
        foreground = false; scope.cancel(); runtime?.close(notifyService = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ID)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "pangdu_weixin_gateway"
        private const val ID = 2005
        private const val STOP = "cn.pocket.assistant.STOP_WEIXIN_GATEWAY"
        /** In-process instrumentation seam only; release builds ignore it and no Intent can select it. */
        @Volatile internal var runtimeFactoryForTests: ((Context, String, () -> Unit) -> WeixinGatewayRuntime)? = null
    }
}
