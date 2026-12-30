package cn.pocket.assistant.updates

import android.content.Context
import android.content.SharedPreferences
import cn.pocket.assistant.BuildConfig

data class UpdateConfiguration(val feedUrl: String, val automatic: Boolean, val revision: Long)
data class UpdateStatus(val checkedAt: Long, val message: String, val latest: UpdateManifest?, val notification: String)

/** Only a public URL and release metadata are persisted. Model credentials are never consulted. */
class UpdateStore internal constructor(internal val preferences: SharedPreferences, private val trust: UpdateTrust? = null) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("software_updates", Context.MODE_PRIVATE), UpdateTrust.production()) {
        // The release channel is maintained by the app, including migrations from editable sources.
        if (configuration().feedUrl != DEFAULT_FEED_URL) configure(DEFAULT_FEED_URL, configuration().automatic)
    }
    fun configuration(): UpdateConfiguration = synchronized(LOCK) {
        UpdateConfiguration(preferences.getString("feed", DEFAULT_FEED_URL).orEmpty(), preferences.getBoolean("automatic", true), preferences.getLong("revision", 0))
    }
    fun status(): UpdateStatus = synchronized(LOCK) {
        UpdateStatus(preferences.getLong("checked_at", 0), preferences.getString("message", "尚未检查更新").orEmpty(),
            preferences.getString("latest", null)?.let { raw ->
                runCatching { UpdateRules.parse(raw, UpdateUrlPolicy()).also { trust?.verify(it) } }.getOrNull()
            },
            preferences.getString("notification", "").orEmpty())
    }
    fun configure(feedUrl: String, automatic: Boolean) = synchronized(LOCK) {
        val clean = if (feedUrl.isBlank()) "" else UpdateClient.validateFeedUrl(feedUrl)
        val old = configuration()
        if (old.feedUrl == clean && old.automatic == automatic) return@synchronized
        val edit = preferences.edit().putString("feed", clean).putBoolean("automatic", automatic).putLong("revision", old.revision + 1)
        if (old.feedUrl != clean) edit.remove("latest").remove("checked_at").remove("notification").remove("notified_version")
            .putString("message", "更新源已保存，尚未检查")
        if (!edit.commit()) throw UpdateException("storage_error", "更新设置未能保存，请重试。")
    }
    internal fun record(config: UpdateConfiguration, result: UpdateCheck?, error: String? = null): Boolean = synchronized(LOCK) {
        if (configuration() != config) return@synchronized false
        val edit = preferences.edit().putLong("checked_at", System.currentTimeMillis())
            .putString("message", error ?: if (result?.available == true) "发现新版本 ${result.manifest.versionName}" else "当前已是最新版本")
        if (result != null) {
            if (result.available) edit.putString("latest", result.manifest.toJson().toString()) else edit.remove("latest")
        } else if (trust != null) {
            edit.remove("latest").remove("notification")
        }
        edit.commit()
    }
    internal fun notifyOnce(config: UpdateConfiguration, manifest: UpdateManifest, send: () -> UpdateNotificationResult): UpdateNotificationResult? = synchronized(LOCK) {
        if (configuration() != config || !config.automatic || manifest.versionCode <= preferences.getLong("notified_version", 0)) return@synchronized null
        val result = send()
        val edit = preferences.edit().putString("notification", when (result) {
            UpdateNotificationResult.POSTED -> "已提交系统更新提醒"
            UpdateNotificationResult.DISABLED -> "系统通知未开启；新版本仍保留在此页面"
            UpdateNotificationResult.FAILED -> "系统未接受更新提醒；请在此页面查看结果"
        })
        if (result == UpdateNotificationResult.POSTED) edit.putLong("notified_version", manifest.versionCode)
        edit.commit()
        result
    }
    companion object {
        const val DEFAULT_FEED_URL = BuildConfig.UPDATE_FEED
        private val LOCK = Any()
    }
}
