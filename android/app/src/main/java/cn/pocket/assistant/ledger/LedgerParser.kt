package cn.pocket.assistant.ledger

/**
 * T09-04: parses WeChat / Alipay payment notifications into ledger entries.
 * Pure Kotlin so the 20-sample acceptance test runs on the JVM. Only "payment succeeded"-style
 * notifications are booked; 收款 / 红包 / 退款 are recorded under their own direction instead of
 * being mixed into spending.
 */
object LedgerParser {
    const val WECHAT = "com.tencent.mm"
    const val ALIPAY = "com.eg.android.AlipayGphone"

    private val AMOUNT = Regex("""[¥￥]\s?([0-9]{1,6}(?:\.[0-9]{1,2})?)|([0-9]{1,6}(?:\.[0-9]{1,2}))\s?元""")
    private val MERCHANT_FROM_TO = Regex("""向\s*([^\s，,。;；:：]{1,24}?)\s*(?:支付|付款|转账)""")
    private val MERCHANT_LABEL = Regex("""(?:收款方|商户|付款给|付款方)[：:]\s*([^\s，,。;；]{1,24})""")
    private val MERCHANT_FROM_AT = Regex("""在\s*([^\s，,。;；]{2,24}?)\s*(?:消费|支付|购买)""")

    private val SUCCESS_MARKERS = listOf("支付成功", "付款成功", "已支付", "交易成功", "消费", "支付", "付款")
    private val NOISE = listOf("微信支付", "支付宝", "支付成功", "付款成功", "交易成功", "已支付", "付款", "支付", "消费", "元", "金额", "通知", "提醒")

    fun sourceOf(packageName: String): String? = when (packageName) {
        WECHAT -> "wechat"
        ALIPAY -> "alipay"
        else -> null
    }

    fun parse(packageName: String, title: String, text: String, now: Long = System.currentTimeMillis()): LedgerEntry? {
        val source = sourceOf(packageName) ?: return null
        val combined = "$title $text".trim()
        if (combined.isBlank()) return null
        // Notification titles are often just "微信支付"/"支付宝"; that must not count as a payment marker.
        val body = combined.replace("微信支付", " ").replace("支付宝", " ")

        val direction = directionOf(body) ?: return null
        val amount = amountOf(body) ?: return null
        if (amount <= 0) return null

        val merchant = merchantOf(body).ifBlank { "未知商户" }
        return LedgerEntry(
            amountCents = amount,
            merchant = merchant,
            category = LedgerCategory.of(merchant),
            source = source,
            direction = direction,
            rawHash = LedgerHash.of(source, title, text),
            time = now
        )
    }

    private fun directionOf(text: String): LedgerDirection? {
        // Refunds / red packets / incoming transfers are kept apart from spending.
        if (text.contains("退款")) return LedgerDirection.REFUND
        if (text.contains("红包")) return LedgerDirection.RED_PACKET
        if (text.contains("收款") || text.contains("到账")) return LedgerDirection.INCOME
        return if (SUCCESS_MARKERS.any { text.contains(it) }) LedgerDirection.PAY else null
    }

    private fun amountOf(text: String): Long? {
        val match = AMOUNT.find(text) ?: return null
        val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
        return raw.toBigDecimalOrNull()?.let { (it * java.math.BigDecimal(100)).toLong() }
    }

    internal fun merchantOf(text: String): String {
        MERCHANT_FROM_TO.find(text)?.groupValues?.get(1)?.let { return clean(it) }
        MERCHANT_LABEL.find(text)?.groupValues?.get(1)?.let { return clean(it) }
        MERCHANT_FROM_AT.find(text)?.groupValues?.get(1)?.let { return clean(it) }
        // Last resort: the longest non-numeric chunk that is not boilerplate.
        val boilerplate = listOf("支付", "付款", "成功", "消费", "交易", "通知", "提醒", "凭证", "已", "的", "笔", "元", "¥", "￥")
        return text.split(Regex("""[\s，,。;；:：|（）()]"""))
            .asSequence()
            .map { clean(it) }
            .filter { it.length in 2..24 }
            .filter { it.none { ch -> ch.isDigit() } }
            .filter { chunk -> boilerplate.none { chunk.contains(it) } }
            .filter { chunk -> NOISE.none { chunk == it } }
            .maxByOrNull { it.length }
            .orEmpty()
    }

    private fun clean(raw: String): String =
        raw.replace(Regex("""[¥￥0-9.]"""), "")
            .replace(Regex("""^(?:的|了|用户|您|你)"""), "")
            .trim(' ', '，', ',', '。', '!', '！', '、')
}
