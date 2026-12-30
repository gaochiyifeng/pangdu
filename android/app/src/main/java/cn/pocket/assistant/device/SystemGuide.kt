package cn.pocket.assistant.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.TimeUnit

internal object SystemGuide {
    fun identify(): RomInfo {
        val guide = BackgroundGuide.identify(Build.MANUFACTURER, Build.BRAND, Build.MODEL)
        // Read only fixed firmware metadata on a worker thread. No shell, elevation or writes.
        val properties = RomInfo.propertyKeys[guide].orEmpty().associateWith { key ->
            runCatching {
                val process = ProcessBuilder("/system/bin/getprop", key).start()
                try {
                    if (process.waitFor(300, TimeUnit.MILLISECONDS) && process.exitValue() == 0)
                        process.inputStream.bufferedReader().use { it.readLine().orEmpty() }
                    else ""
                } finally { process.destroy() }
            }.getOrDefault("")
        }
        return RomInfo.detect(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.VERSION.RELEASE, properties)
    }

    @Suppress("DEPRECATION")
    fun open(context: Context, item: GuideItem): String {
        val uri = Uri.fromParts("package", context.packageName, null)
        val actions = buildList {
            item.candidates.forEach { target ->
                val component = ComponentName.unflattenFromString(target) ?: return@forEach
                val info = runCatching { context.packageManager.getActivityInfo(component, 0) }.getOrNull()
                // Missing visibility or untrusted component falls back to Android's own settings.
                if (info != null && info.exported && info.enabled &&
                    info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) {
                    add(Intent().setComponent(component))
                }
            }
            when (item.step) {
                GuideStep.BATTERY -> add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                GuideStep.NOTIFICATIONS -> add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                GuideStep.OVERLAY -> add(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri))
                else -> Unit
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
        }
        for (intent in actions) {
            if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) {
                return if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    "已打开应用信息。找不到对应选项时，可在系统设置中搜索「${item.step.title}」。" else ""
            }
        }
        return "无法打开设置，请手动查找胖嘟的应用信息。"
    }
}

/** The system setting cannot tell us whether the user or OS changed it. Never write it back. */
internal object AccessSwitchHistory {
    private const val STORE = "access_switch_history"
    private const val EVENTS = "events"
    private const val LAST = "last_enabled"

    fun register(context: Context) {
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) { record(app) }
        }
        runCatching {
            app.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
        }
        record(app)
    }

    fun recent(context: Context, now: Long = System.currentTimeMillis()): List<AccessChange> {
        val saved = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(EVENTS, "").orEmpty()
        val events = saved.split(',').mapNotNull { entry ->
            val at = entry.drop(1).toLongOrNull() ?: return@mapNotNull null
            AccessChange(entry.startsWith("+"), at)
        }
        return recentAccessEvents(events, now)
    }

    @Synchronized
    fun record(context: Context) {
        val component = ComponentName(context, PhoneAccessibilityService::class.java)
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.any { ComponentName.unflattenFromString(it) == component }
        }.getOrNull() ?: return
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val previous = if (prefs.contains(LAST)) prefs.getBoolean(LAST, false) else null
        val now = System.currentTimeMillis()
        val entries = recordAccessChange(recent(context, now), previous, enabled, now)
        val encoded = entries.joinToString(",") { (if (it.enabled) "+" else "-") + it.at }
        if (previous != enabled || prefs.getString(EVENTS, "") != encoded) {
            prefs.edit().putBoolean(LAST, enabled).putString(EVENTS, encoded).apply()
        }
    }
}
