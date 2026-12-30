package cn.pocket.assistant.mika

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.provider.Settings
import org.json.JSONObject
import java.io.File

/** A bounded, privacy-safe record of the helper connection lifecycle. */
class HelperLifecycleLog internal constructor(
    private val file: File,
    private val snapshot: () -> Snapshot,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    data class Snapshot(
        val adbEnabled: Boolean?,
        val wirelessAdbEnabled: Boolean?,
        val wifiConnected: Boolean,
        val helperBinderAlive: Boolean,
    )

    constructor(context: Context, helperBinder: () -> IBinder?) : this(
        file = File(context.applicationContext.filesDir, FILE_NAME),
        snapshot = { androidSnapshot(context.applicationContext, helperBinder) },
    )

    @Synchronized
    fun record(event: String) {
        require(EVENT.matches(event)) { "Invalid helper lifecycle event" }
        runCatching {
            val state = snapshot()
            val row = JSONObject()
                .put("timestamp_ms", clockMillis())
                .put("event", event)
                .putNullable("adb_enabled", state.adbEnabled)
                .putNullable("adb_wifi_enabled", state.wirelessAdbEnabled)
                .put("wifi_connected", state.wifiConnected)
                .put("helper_binder_alive", state.helperBinderAlive)
                .toString()

            val rows = readRows().takeLast(MAX_ROWS - 1) + row
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(rows.joinToString(separator = "\n", postfix = "\n"), Charsets.UTF_8)
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
        }
    }

    @Synchronized
    fun recent(limit: Int = DEFAULT_RECENT_ROWS): List<String> {
        require(limit >= 0) { "limit must not be negative" }
        return readRows().takeLast(limit.coerceAtMost(MAX_ROWS))
    }

    private fun readRows(): List<String> = runCatching {
        if (!file.isFile) emptyList() else file.readLines(Charsets.UTF_8).filter(String::isNotBlank)
    }.getOrDefault(emptyList())

    private fun JSONObject.putNullable(name: String, value: Boolean?): JSONObject =
        put(name, value ?: JSONObject.NULL)

    companion object {
        const val FILE_NAME = "helper-lifecycle.jsonl"
        const val MAX_ROWS = 500
        const val DEFAULT_RECENT_ROWS = 50
        private val EVENT = Regex("[a-z][a-z0-9_]{0,63}")

        private fun androidSnapshot(context: Context, helperBinder: () -> IBinder?): Snapshot {
            val resolver = context.contentResolver
            val adb = runCatching {
                Settings.Global.getString(resolver, Settings.Global.ADB_ENABLED)?.let { it == "1" }
            }.getOrNull()
            val wirelessAdb = runCatching {
                Settings.Global.getString(resolver, "adb_wifi_enabled")?.let { it == "1" }
            }.getOrNull()
            val wifi = runCatching {
                val connectivity = context.getSystemService(ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                connectivity.allNetworks.any { network ->
                    connectivity.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
            }.getOrDefault(false)
            val binderAlive = runCatching { helperBinder()?.isBinderAlive == true }.getOrDefault(false)
            return Snapshot(adb, wirelessAdb, wifi, binderAlive)
        }
    }
}
