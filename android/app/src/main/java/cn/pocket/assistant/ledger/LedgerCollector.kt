package cn.pocket.assistant.ledger

import android.content.Context

/**
 * T09-04: ingestion + summary facade over [LedgerDb]. Only authorized WeChat/Alipay notifications
 * reach this class; nothing is uploaded and no receipt data leaves the device.
 */
class LedgerCollector(context: Context) {
    private val db = LedgerDb(context.applicationContext)

    fun ingest(packageName: String, title: String, text: String, now: Long = System.currentTimeMillis()): Boolean {
        val entry = LedgerParser.parse(packageName, title, text, now) ?: return false
        return db.insertIfNew(entry)
    }

    fun summary(range: String, now: Long = System.currentTimeMillis()): LedgerSummaryResult {
        val (start, end) = LedgerSummary.rangeOf(range, now)
        return LedgerSummary.compute(db.since(start), start, end)
    }

    fun setCategory(merchant: String, category: String) = db.setCategory(merchant, category)

    fun learned(): Map<String, String> = db.learnedMap()

    companion object {
        @Volatile
        private var instance: LedgerCollector? = null
        fun get(context: Context): LedgerCollector =
            instance ?: synchronized(this) { instance ?: LedgerCollector(context.applicationContext).also { instance = it } }
    }
}

/** T09-04: matches a payment-success page (read only when the user opts in) to a notification. */
object LedgerMerchantMatcher {
    data class Pending(val amountCents: Long, val time: Long)
    data class PageReading(val amountCents: Long, val merchant: String, val time: Long)

    /**
     * A page reading only fills a merchant when the amount is identical and the two events are within
     * [windowMillis] (default 60s, per the task card). Returns null when nothing matches.
     */
    fun match(pending: Pending, readings: List<PageReading>, windowMillis: Long = 60_000): String? =
        readings.asSequence()
            .filter { it.amountCents == pending.amountCents && kotlin.math.abs(it.time - pending.time) <= windowMillis }
            .minByOrNull { kotlin.math.abs(it.time - pending.time) }
            ?.merchant
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}
