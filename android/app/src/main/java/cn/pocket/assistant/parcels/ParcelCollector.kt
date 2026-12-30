package cn.pocket.assistant.parcels

import android.content.Context
import java.io.File

/**
 * Owns the local parcel repository and feeds it text captured from notifications/SMS (T09-03).
 * Never reads anything by itself; the notification listener / SMS receiver push authorized text in.
 */
class ParcelCollector(context: Context) {
    private val repository = ParcelRepository(File(context.filesDir, "parcels.json"))

    fun current(): List<Parcel> = repository.load()

    fun summary(block: (List<Parcel>) -> String): String {
        val items = try { current() } catch (_: Exception) {
            return org.json.JSONObject().put("ok", false).put("code", "parcel_unavailable")
                .put("message", "无法读取本机取件记录，当前数量未知。").toString()
        }
        return block(items)
    }

    /** Adds recognition results from a batch of authorized notification/SMS texts. */
    fun ingest(texts: List<String>, postedAt: Long? = null): List<Parcel> = repository.addFromTexts(texts, postedAt)

    fun markPicked(item: Parcel) = repository.removeByCode(item.code, item.createdAt)

    companion object {
        @Volatile
        private var instance: ParcelCollector? = null
        fun get(context: Context): ParcelCollector =
            instance ?: synchronized(this) { instance ?: ParcelCollector(context.applicationContext).also { instance = it } }
    }
}
