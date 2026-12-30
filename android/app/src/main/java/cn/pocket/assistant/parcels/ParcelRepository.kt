package cn.pocket.assistant.parcels

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Local pickup codes only. The notification and SMS source texts never enter the store. */
class ParcelRepository(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun load(): List<Parcel> = synchronized(lock) { readLocked(clock()) ?: throw java.io.IOException("取件记录暂时无法读取") }

    // Never replace malformed or unreadable data with a new, apparently valid empty list.
    private fun readLocked(now: Long): List<Parcel>? {
        if (!file.exists()) return emptyList()
        val rows = runCatching { JSONArray(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val legacyTime = file.lastModified().coerceAtMost(now)
        val merged = linkedMapOf<String, Parcel>()
        var changed = false
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return null
            val code = ParcelExtractor.normalizedCode(row.optString("code", "")) ?: return null
            // Migrate old, undated entries once. Subsequent reads cannot renew the timestamp.
            val timestamp = row.optLong("createdAt", 0L).takeUnless { it == 0L } ?: legacyTime
            val parcel = Parcel(
                code,
                ParcelExtractor.knownStation(row.optString("station", "")),
                ParcelExtractor.knownCarrier(row.optString("carrier", "")),
                timestamp.coerceAtMost(now)
            )
            if (row.length() != 4 || row.has("raw") || code != row.optString("code") ||
                parcel.station != row.optString("station") || parcel.carrier != row.optString("carrier") ||
                parcel.createdAt != row.optLong("createdAt", 0L)) changed = true
            merged[code] = merged[code]?.withHints(parcel) ?: parcel
        }
        val kept = merged.values.filter { current(it.createdAt, now) }
        if (changed || kept.size != rows.length()) saveLocked(kept)
        return kept
    }

    private fun saveLocked(parcels: List<Parcel>) {
        val rows = JSONArray()
        parcels.forEach { p ->
            rows.put(JSONObject().put("code", p.code).put("station", p.station)
                .put("carrier", p.carrier).put("createdAt", p.createdAt))
        }
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(rows.toString(), Charsets.UTF_8)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    /** Use the event time, not the callback time, so delayed stale messages cannot revive a code. */
    fun addFromTexts(texts: List<String>, postedAt: Long? = null): List<Parcel> = synchronized(lock) {
        val now = clock()
        val existing = readLocked(now) ?: return@synchronized emptyList()
        val seen = postedAt ?: now
        if (!current(seen, now)) return@synchronized existing
        val merged = existing.associateByTo(linkedMapOf()) { it.code }
        ParcelExtractor.extractAll(texts).forEach { parcel ->
            val incoming = parcel.copy(createdAt = seen)
            merged[incoming.code] = merged[incoming.code]?.withHints(incoming) ?: incoming
        }
        val result = merged.values.toList()
        if (result != existing) saveLocked(result)
        result
    }

    fun removeByCode(code: String, createdAt: Long? = null) = synchronized(lock) {
        val normalized = ParcelExtractor.normalizedCode(code) ?: return@synchronized
        val existing = readLocked(clock()) ?: throw java.io.IOException("取件记录暂时无法读取")
        val kept = existing.filterNot { it.code == normalized && (createdAt == null || it.createdAt == createdAt) }
        if (kept.size != existing.size) saveLocked(kept)
    }

    private fun current(seen: Long, now: Long): Boolean =
        seen > 0L && seen <= now && now - seen < RETENTION_DAYS * DAY_MILLIS

    companion object {
        // Reads can migrate data. Serialize the entire read/modify/replace cycle across instances.
        private val lock = Any()
        const val RETENTION_DAYS = 30
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }
}
