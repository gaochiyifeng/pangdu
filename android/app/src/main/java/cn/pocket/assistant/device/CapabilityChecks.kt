package cn.pocket.assistant.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * T70-03: one page that answers "为什么胖嘟用不了" — every capability the app needs, whether it is
 * actually granted, and a button that jumps straight to the right system page.
 */
data class Capability(
    val id: String,
    val title: String,
    val detail: String,
    val ok: Boolean,
    /** Which system page the "去设置" button should open. */
    val target: Target
) {
    enum class Target { MODEL, ACCESSIBILITY, HELPER, NOTIFICATIONS, OVERLAY, BATTERY, NOTIFICATION_READ, SMS_READ, NONE }
}

object CapabilityChecks {

    /** `enabled_notification_listeners` is a colon-separated list of ComponentName strings. */
    fun isNotificationListenerEnabled(settingValue: String?, packageName: String): Boolean =
        settingValue.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { it.startsWith("$packageName/") }

    fun read(
        context: Context,
        modelReady: Boolean,
        accessibilityReady: Boolean,
        helperConnected: Boolean
    ): List<Capability> {
        val notificationRead = isNotificationListenerEnabled(
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"),
            context.packageName
        )
        val smsRead = cn.pocket.assistant.parcels.ParcelSmsAccess.enabled(context)
        val notifications = (android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        val overlay = Settings.canDrawOverlays(context)
        val battery = context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
        return listOf(
            Capability("model", "模型连接", if (modelReady) "已连接，可以对话" else "还没有可用的模型连接", modelReady, Capability.Target.MODEL),
            Capability(
                "accessibility", "无障碍（读屏与操作）",
                if (accessibilityReady) "已连接，可读界面与执行手势" else "未连接；手机控制、比价读屏都依赖它",
                accessibilityReady, Capability.Target.ACCESSIBILITY
            ),
            Capability(
                "helper", "后台执行助手",
                if (helperConnected) "已连接，可在后台跑任务" else "未连接；后台任务、独立屏需要它",
                helperConnected, Capability.Target.HELPER
            ),
            Capability(
                "notifications", "发送通知",
                if (notifications) "已允许，能看到任务进度" else "未允许；任务进度和停止入口会看不到",
                notifications, Capability.Target.NOTIFICATIONS
            ),
            Capability(
                "overlay", "悬浮窗",
                if (overlay) "已允许，桌宠可显示在其他应用上方" else "未允许；桌宠只能留在胖嘟里",
                overlay, Capability.Target.OVERLAY
            ),
            Capability(
                "battery", "电池优化",
                if (battery) "已豁免，后台不易被杀" else "未豁免；长时间任务可能被系统中断",
                battery, Capability.Target.BATTERY
            ),
            Capability(
                "notification_read", "读取通知（快递、记账）",
                if (notificationRead) "已授权，只在识别到取件码/支付时入库" else "未授权；快递与自动记账拿不到数据",
                notificationRead, Capability.Target.NOTIFICATION_READ
            ),
            Capability(
                "sms_read", "新短信取件码（可选）",
                if (smsRead) "已开启，仅在本机识别新短信" else "未开启，不影响通知取件",
                smsRead, Capability.Target.SMS_READ
            )
        )
    }

    /** Number of items the user still has to grant — shown as a summary line. */
    fun pendingCount(capabilities: List<Capability>): Int = capabilities.count { !it.ok && it.target != Capability.Target.SMS_READ }

    fun summary(capabilities: List<Capability>): String {
        val pending = pendingCount(capabilities)
        return if (pending == 0) "全部就绪" else "$pending 项还需要你授权或处理"
    }
}
