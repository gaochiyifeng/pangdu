package cn.pocket.assistant.privacy

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One line in the privacy ledger: who read what, when, and for which feature (T09-08). */
data class PrivacyEntry(
    val time: Long,
    val app: String,
    val what: String,
    val purpose: String
)

/**
 * T09-08: every screen/notification/SMS read is recorded locally so the user can audit and revoke.
 * Capped at [MAX_ENTRIES] so the file cannot grow without bound. Never uploaded.
 */
class PrivacyLedger(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    @Synchronized
    fun load(): List<PrivacyEntry> {
        if (!file.exists()) return emptyList()
        val original = runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                PrivacyEntry(
                    time = o.optLong("time", 0),
                    app = o.optString("app", ""),
                    what = o.optString("what", ""),
                    purpose = o.optString("purpose", "")
                )
            }
        }.getOrDefault(emptyList())
        val safe = original.map { it.withoutParcelText() }
        if (safe != original) save(safe)
        return safe
    }

    // Older versions copied up to 40 characters of the source notification or SMS here.
    private fun PrivacyEntry.withoutParcelText(): PrivacyEntry =
        if (purpose == PARCEL_PURPOSE && what != PARCEL_READ) copy(what = PARCEL_READ) else this

    @Synchronized
    fun record(app: String, what: String, purpose: String) {
        val next = (listOf(PrivacyEntry(clock(), app, what, purpose).withoutParcelText()) + load()).take(MAX_ENTRIES)
        save(next)
    }

    /** "按 App 一键撤销": removes that app's records; the caller also sends the user to system settings. */
    @Synchronized
    fun revoke(app: String) {
        save(load().filterNot { it.app == app })
    }

    @Synchronized
    fun clear() {
        save(emptyList())
    }

    private fun save(entries: List<PrivacyEntry>) {
        val arr = JSONArray()
        entries.forEach {
            arr.put(
                JSONObject().put("time", it.time).put("app", it.app)
                    .put("what", it.what).put("purpose", it.purpose)
            )
        }
        runCatching {
            val tmp = File(file.path + ".tmp")
            try {
                tmp.writeText(arr.toString(), Charsets.UTF_8)
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    companion object {
        const val PARCEL_PURPOSE = "快递取件码"
        const val PARCEL_READ = "已识别取件信息"
        const val MAX_ENTRIES = 500
        val KNOWN_APPS = listOf("微信", "支付宝", "美团", "淘宝", "京东", "拼多多", "短信")
    }
}

/**
 * T09-08: per-platform hourly cap for screen-reading style features.
 * Default 6; the user may lower it but never raise it above [MAX_LIMIT].
 */
class ShopRateLimiter(private val clock: () -> Long = System::currentTimeMillis) {
    private val buckets = mutableMapOf<String, MutableList<Long>>()
    var limit: Int = DEFAULT_LIMIT
        set(value) {
            field = value.coerceIn(1, MAX_LIMIT)
        }

    fun allow(packageName: String, now: Long = clock()): Boolean {
        val hourStart = now - (now % HOUR)
        val hits = buckets.getOrPut(packageName) { mutableListOf() }
        hits.removeAll { it < hourStart }
        if (hits.size >= limit) return false
        hits.add(now)
        return true
    }

    fun remaining(packageName: String, now: Long = clock()): Int {
        val hourStart = now - (now % HOUR)
        val used = buckets[packageName].orEmpty().count { it >= hourStart }
        return (limit - used).coerceAtLeast(0)
    }

    fun reset() = buckets.clear()

    companion object {
        const val DEFAULT_LIMIT = 6
        const val MAX_LIMIT = 6
        private const val HOUR = 60L * 60 * 1000
    }
}

/**
 * T09-08: the one-time risk notice shown before the first screen-reading style feature runs.
 * Acknowledgement is persisted per feature so it appears exactly once.
 */
class RiskNoticeGate(private val store: FlagStore) {
    fun shouldShow(feature: String): Boolean = feature !in store.load()

    fun acknowledge(feature: String) {
        store.save(store.load() + feature)
    }

    fun reset(feature: String) {
        store.save(store.load() - feature)
    }

    interface FlagStore {
        fun load(): Set<String>
        fun save(flags: Set<String>)
    }

    class FileFlagStore(private val file: File) : FlagStore {
        override fun load(): Set<String> {
            if (!file.exists()) return emptySet()
            return runCatching {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toSet()
            }.getOrDefault(emptySet())
        }

        override fun save(flags: Set<String>) {
            runCatching {
                file.writeText(JSONArray(flags.toList()).toString(), Charsets.UTF_8)
            }
        }
    }

    class MemoryFlagStore(private var flags: Set<String> = emptySet()) : FlagStore {
        override fun load(): Set<String> = flags
        override fun save(flags: Set<String>) {
            this.flags = flags
        }
    }

    companion object {
        const val TEXT = "胖嘟会用你自己的账号，在后台打开这个 App 读取价格。平台可能把自动操作识别为异常，存在被限制的风险。胖嘟不会替你付款。"
        const val SHOP_READ = "shop_read"
    }
}
