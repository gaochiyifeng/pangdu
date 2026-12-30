package cn.pocket.assistant.ledger

import java.security.MessageDigest

/** T09-04: a single payment event parsed from an authorized WeChat/Alipay notification. */
enum class LedgerDirection { PAY, INCOME, REFUND, RED_PACKET }

data class LedgerEntry(
    val amountCents: Long,
    val merchant: String,
    val category: String,
    val source: String,
    val direction: LedgerDirection,
    /** Stable hash of the source text; the DB unique index uses it to stop double booking. */
    val rawHash: String,
    val time: Long
)

data class LedgerRecord(
    val id: Long,
    val time: Long,
    val amountCents: Long,
    val merchant: String,
    val category: String,
    val source: String,
    val direction: LedgerDirection
)

object LedgerHash {
    fun of(source: String, title: String, text: String): String {
        val normalized = "$source|${title.trim()}|${text.trim()}".replace(Regex("\\s+"), " ")
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
