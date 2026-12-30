package cn.pocket.assistant.pc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground keep-alive service for persistent PC E2EE tunnels.
 * - Keeps active PC connections alive while user switches apps or locks screen.
 * - Watches ConnectivityManager for Wi-Fi <-> 5G transitions and reconnects within 1s automatically.
 * - Offers a 1-tap "断开全部" notification button and stops immediately when keep-alive is turned off.
 */
class PcKeepAliveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetworkHandle: Long = -1L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startInForeground("正在保持电脑加密在线…")
        registerNetworkWatcher()
        scope.launch {
            PcDirectBridge.connectedPcIds.collect { ids ->
                val routes = PcDirectBridge.routeByPcId.value
                val text = if (ids.isEmpty()) {
                    "已开启后台保活 · 等待电脑连入"
                } else {
                    val pcs = PcDirectBridge.loadPairedComputers(applicationContext).filter { it.id in ids }
                    val names = pcs.joinToString("、") { pc ->
                        val r = routes[pc.id]?.substringBefore(" ") ?: "在线"
                        "${pc.name}($r)"
                    }.ifBlank { "${ids.size} 台电脑在线" }
                    "在线：$names"
                }
                updateNotification(text)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT_ALL) {
            PcDirectBridge.setKeepAliveEnabled(applicationContext, false)
            PcDirectBridge.disconnectAll()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!PcDirectBridge.isKeepAliveEnabled(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch {
            PcDirectBridge.preWarmAllAsync(applicationContext)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkWatcher()
        scope.cancel()
        super.onDestroy()
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val handle = network.networkHandle
                if (lastNetworkHandle != -1L && lastNetworkHandle != handle) {
                    // Wi-Fi <-> 5G switch detected: trigger 1s fast reconnect!
                    scope.launch {
                        delay(700)
                        if (PcDirectBridge.isKeepAliveEnabled(applicationContext)) {
                            PcDirectBridge.reconnectAllAsync(applicationContext)
                        }
                    }
                }
                lastNetworkHandle = handle
            }
        }
        runCatching {
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "电脑后台在线连接", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "保持与已配对电脑的端到端加密连接在线"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 401, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, PcKeepAliveService::class.java).apply { action = ACTION_DISCONNECT_ALL }
        val stopPi = PendingIntent.getService(
            this, 402, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("胖嘟 · 电脑加密在线")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "断开全部", stopPi)
            .build()
    }

    private fun startInForeground(content: String) {
        val notif = buildNotification(content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIF_ID, buildNotification(content)) }
    }

    companion object {
        private const val CHANNEL_ID = "pangdu_pc_keep_alive"
        private const val NOTIF_ID = 41056
        private const val ACTION_DISCONNECT_ALL = "cn.pocket.assistant.pc.DISCONNECT_ALL"

        fun sync(context: Context) {
            val app = context.applicationContext
            val want = PcDirectBridge.isKeepAliveEnabled(app) && PcDirectBridge.loadPairedComputers(app).isNotEmpty()
            val intent = Intent(app, PcKeepAliveService::class.java)
            runCatching {
                if (want) ContextCompat.startForegroundService(app, intent)
                else app.stopService(intent)
            }
        }
    }
}
