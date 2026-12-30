package cn.pocket.assistant.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings

/** Reads permission/connection metadata only; never reads app windows or changes system settings. */
data class PhoneControlAvailability(
    val enabled: Boolean,
    val connected: Boolean,
    val canRead: Boolean,
    val canGesture: Boolean,
    val canScreenshot: Boolean
) {
    val ready: Boolean get() = enabled && connected && canRead && canGesture
    val label: String get() = when {
        !enabled -> "未开启"
        !connected -> "已开启 · 未连接"
        !ready -> "已连接 · 能力受限"
        else -> "已连接"
    }
    val message: String get() = when {
        !enabled -> "请在系统无障碍设置中启用胖嘟；可控应用范围会继续保留。"
        !connected -> "系统开关已开启，但胖嘟服务尚未连接。可在系统设置关闭后重新开启胖嘟无障碍，再返回此页检查。"
        !canRead -> "服务已连接，但系统未提供读取界面的能力；请重新连接无障碍服务。"
        !canGesture -> "服务已连接，但系统未提供手势能力；点击与滑动能力受限。"
        else -> "无障碍已连接；仍需当前对话启用工具并允许目标应用的读取、操作范围。"
    }

    companion object {
        fun isolatedDisplaySupported(sdk: Int): Boolean = sdk >= 34
        fun isolatedDisplaySupported(): Boolean = isolatedDisplaySupported(android.os.Build.VERSION.SDK_INT)
        fun windowScreenshotSupported(sdk: Int): Boolean = sdk >= 34
        fun windowScreenshotSupported(): Boolean = windowScreenshotSupported(android.os.Build.VERSION.SDK_INT)

        fun read(context: Context): PhoneControlAvailability {
            val component = ComponentName(context, PhoneAccessibilityService::class.java)
            val enabled = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 &&
                    Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                        .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
            }.getOrDefault(false)
            val service = PhoneAccessibilityService.instance
            val capabilities = runCatching { service?.serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
            return PhoneControlAvailability(enabled, service != null,
                capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0,
                capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0,
                capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0)
        }
    }
}
