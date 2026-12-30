package cn.pocket.assistant.parcels

import java.text.Normalizer
import java.util.Locale

/**
 * Extracts parcel pickup information from notification/SMS text (T09-03).
 * Pure Kotlin so it can be unit-tested with 20+ samples without Android.
 */

data class Parcel(
    val code: String,
    val station: String,
    val carrier: String,
    /** When this pickup was first seen, epoch millis. Used for the 30-day retention rule. */
    val createdAt: Long = 0L
)

object ParcelExtractor {

    // Primary pickup-code pattern from the task card, plus a few common variants.
    private const val SEGMENTS = """[0-9]{1,2}-[0-9]{1,2}-[0-9]{3,5}"""
    private const val CODE = """(?:$SEGMENTS|[0-9A-Za-z]{4,10})"""
    private val VALID_CODE = Regex(CODE)
    private val CODE_REGEX = Regex("""(取件码|取货码|提货码|凭码|凭)[:\s]*($CODE)(?![0-9A-Za-z-])""")
    private val BARE_CODE_REGEX = Regex("""(?<![0-9A-Za-z-])($SEGMENTS|[0-9]{6,8})(?![0-9A-Za-z-])""")
    private val DASH = Regex("""[ \t]*[-‐‑‒–—﹣−][ \t]*""")
    private val PRIVATE_OR_CLOSED = Regex(
        """验证码|校验码|动态码|动态口令|安全码|一次性密码|登录码|支付密码|\bOTP\b|已取件|已取走|取件成功|已领取|已签收|已过期|已失效|已取消|已退回""",
        RegexOption.IGNORE_CASE
    )
    private val PICKUP = Regex("""取件|取货|取快递|提货|领取|待取|已入柜""")
    private val OTHER_NUMBER = Regex("""运单号|订单号|物流单号|快递单号|手机号|联系电话|尾号""")

    private val STATION_HINTS = listOf(
        "菜鸟驿站", "丰巢", "兔喜", "妈妈驿站", "驿站", "快递柜", "柜子", "快递点", "代收点"
    )
    private val CARRIERS = listOf(
        "顺丰", "京东快递", "京东物流", "中通", "圆通", "韵达", "申通", "ems", "邮政", "极兔", "菜鸟"
    )

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).trim().replace(DASH, "-")

    internal fun normalizedCode(value: String): String? = normalize(value)
        .takeIf { VALID_CODE.matches(it) }?.uppercase(Locale.ROOT)

    // Only known labels are accepted when migrating pre-existing local records.
    internal fun knownStation(value: String) = STATION_HINTS.firstOrNull { it == value }.orEmpty()
    internal fun knownCarrier(value: String) = CARRIERS.firstOrNull { it == value }.orEmpty()

    /** Expanded Android notifications often repeat a truncated preview. Parse just one body. */
    internal fun notificationText(title: String, preview: String, expanded: String): String =
        listOf(title, expanded.ifBlank { preview }).joinToString(" ").trim()

    /** Returns null when the text has no recognizable pickup code. */
    fun extract(text: String): Parcel? {
        if (text.isBlank() || text.length > 8192) return null
        val message = normalize(text)
        if (PRIVATE_OR_CLOSED.containsMatchIn(message)) return null

        val station = STATION_HINTS.firstOrNull { message.contains(it, ignoreCase = true) }
        val carrier = CARRIERS.firstOrNull { message.contains(it, ignoreCase = true) }

        val match = CODE_REGEX.find(message)
        val candidate = if (match != null) {
            if (match.groupValues[1] == "凭" && !PICKUP.containsMatchIn(message) && station == null) return null
            match.groupValues[2]
        } else {
            if (OTHER_NUMBER.containsMatchIn(message) ||
                (station == null && (carrier == null || !PICKUP.containsMatchIn(message)))) return null
            BARE_CODE_REGEX.find(message)?.groupValues?.get(1) ?: return null
        }

        return Parcel(
            code = normalizedCode(candidate) ?: return null,
            station = station ?: "",
            carrier = carrier ?: ""
        )
    }

    /**
     * Filters a batch of texts (notifications/SMS) down to distinct parcels.
     * Deduplicates by code so repeated notifications don't create duplicates.
     */
    fun extractAll(texts: List<String>): List<Parcel> {
        val result = linkedMapOf<String, Parcel>()
        for (text in texts) {
            val parcel = extract(text) ?: continue
            result[parcel.code] = result[parcel.code]?.withHints(parcel) ?: parcel
        }
        return result.values.toList()
    }
}

internal fun Parcel.withHints(other: Parcel): Parcel = copy(
    station = station.ifBlank { other.station },
    carrier = carrier.ifBlank { other.carrier },
    createdAt = minOf(createdAt, other.createdAt)
)
