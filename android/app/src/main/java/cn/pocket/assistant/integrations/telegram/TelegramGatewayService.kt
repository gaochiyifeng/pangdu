package cn.pocket.assistant.integrations.telegram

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

/** T70-15a：用户显式启动的前台服务，只为保持 Telegram 长轮询；通知里随时可停。 */
class TelegramGatewayService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟 Telegram 消息", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            TelegramGateway.stop("已在通知里停止")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = TelegramGateway.start(this)
        if (!started) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            START_STICKY
        } catch (_: Exception) {
            TelegramGateway.stop("系统不允许启动前台服务")
            stopSelf(startId)
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        TelegramGateway.stop("服务已结束")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, TelegramGatewayService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("胖嘟 · Telegram 消息")
            .setContentText("正在接收 Telegram 消息，回复会原路发回")
            .setContentIntent(open)
            .addAction(0, "停止接收", stop)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "pangdu_telegram"
        private const val ID = 0x7A11
        const val STOP = "cn.pocket.assistant.telegram.STOP"

        fun start(context: Context): Boolean = runCatching {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, TelegramGatewayService::class.java)
            )
            true
        }.getOrDefault(false)

        fun stop(context: Context) {
            context.stopService(Intent(context, TelegramGatewayService::class.java))
            TelegramGateway.stop()
        }
    }
}
