package cn.pocket.assistant.pc

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import cn.pocket.assistant.ComputerActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val CHANNEL = "pc_agent_confirmation"
private const val ACTION = "cn.pocket.assistant.REVIEW_AGENT_REQUEST"
private const val SECOND_ACTION = "cn.pocket.assistant.REVIEW_AGENT_REQUEST_SLOT_2"
private const val NOTICE_ID = 8641

private fun Context.noticesEnabled(): Boolean = runCatching {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(
        CHANNEL, "电脑智能体确认", NotificationManager.IMPORTANCE_DEFAULT
    ))
    (Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}.getOrDefault(false)

/** Watches live state even while the screen's Compose recomposer is paused. No service or wake lock. */
internal class AgentApprovalNotices(
    private val activity: ComponentActivity,
    private val session: ComputerSession
) : DefaultLifecycleObserver {
    companion object {
        fun intentSlot(intent: Intent?): Int? = when (intent?.action) {
            ACTION -> 1
            SECOND_ACTION -> 2
            else -> null
        }
    }
    private val gate = AgentNoticeGate(session.slot)
    private val manager = activity.getSystemService(NotificationManager::class.java)
    private var pending: PendingIntent? = null
    private var expiry: Job? = null
    private var background = false

    private fun current(): AgentNoticeTarget? {
        val visit = session.activeVisit ?: return null
        val request = session.permission ?: return null
        if (!session.connected || !session.ready || session.mode == null || !session.awaiting) return null
        return AgentNoticeTarget(visit, request, gate.slot)
    }

    fun bind() {
        activity.lifecycle.addObserver(this)
        activity.lifecycleScope.launch {
            snapshotFlow { current() }.collect { refresh() }
        }
    }

    /** Never reconnect, recreate an old request, or send a decision in response to an Intent. */
    fun handle(intent: Intent?): Boolean {
        val targetSlot = intentSlot(intent) ?: return true
        val valid = targetSlot == gate.slot && gate.consume(intent?.identifier, current(), SystemClock.elapsedRealtime())
        if (valid) clear()
        else Toast.makeText(activity, "这条确认提醒已失效", Toast.LENGTH_SHORT).show()
        return valid
    }

    override fun onStop(owner: LifecycleOwner) {
        background = !activity.isFinishing && !activity.isChangingConfigurations
        refresh()
    }

    override fun onResume(owner: LifecycleOwner) {
        background = false
        refresh()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        background = false
        clear()
    }

    private fun refresh() {
        val target = current()
        val old = gate.marker
        val enabled = background && target != null && activity.noticesEnabled()
        gate.update(target, background, enabled, SystemClock.elapsedRealtime())
        val token = gate.marker
        if (old == token) return
        clear()
        if (token == null) return
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val intent = Intent(activity, ComputerActivity::class.java).apply {
                action = if (gate.slot == 1) ACTION else SECOND_ACTION
                identifier = token
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val tap = PendingIntent.getActivity(activity, gate.slot, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            pending = tap
            val reminder = NotificationCompat.Builder(activity, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("电脑操作需要确认 · 槽位 ${gate.slot}")
                .setContentText("返回会话查看详情，操作需你亲自确认。")
                .setContentIntent(tap).setAutoCancel(true).setLocalOnly(true)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setTimeoutAfter(AgentNoticeGate.LIFETIME_MS)
                .build()
            manager.notify(token, NOTICE_ID, reminder)
            shown = token
            expiry = activity.lifecycleScope.launch {
                delay(AgentNoticeGate.LIFETIME_MS)
                refresh()
            }
        }.onFailure { clear() }
    }

    private var shown: String? = null
    private fun clear() {
        expiry?.cancel()
        expiry = null
        pending?.cancel()
        pending = null
        shown?.let { runCatching { manager.cancel(it, NOTICE_ID) } }
        shown = null
    }
}

@Composable
internal fun AgentNotificationSettings() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var enabled by remember(context) { mutableStateOf(context.noticesEnabled()) }
    DisposableEffect(owner, context) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { enabled = context.noticesEnabled() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (!enabled) {
        TextButton(modifier = Modifier.testTag("agent-notifications-off"),
            contentPadding = PaddingValues(horizontal = 4.dp), onClick = {
                runCatching {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val action = if (manager.areNotificationsEnabled()) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                        else Settings.ACTION_APP_NOTIFICATION_SETTINGS
                    context.startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL))
                }.onFailure {
                    Toast.makeText(context, "请在系统设置中开启胖嘟通知", Toast.LENGTH_SHORT).show()
                }
            }) { Text("后台确认提醒已关闭 · 去设置", style = MaterialTheme.typography.labelMedium) }
    }
}
