package cn.pocket.assistant.usage

import java.math.BigDecimal
import java.math.RoundingMode

/** Display-only conversion. Original billing amounts, currencies and price snapshots stay intact. */
data class ReferenceExchangeRate(val usdToCny: BigDecimal, val date: String, val source: String, val version: String) {
    init { require(usdToCny.signum() > 0 && usdToCny <= BigDecimal("100") && usdToCny.scale() <= 18) }
    // A sum of legitimate per-request amounts can exceed Money's input precision.
    internal fun displayAmount(amount: BigDecimal, currency: String): BigDecimal? = when (currency) {
        "CNY" -> amount
        "USD" -> amount.multiply(usdToCny)
        else -> null
    }
    fun convert(money: Money): Money? = when (money.currency) {
        "CNY" -> money
        "USD" -> Money(money.amount.multiply(usdToCny).setScale(18, RoundingMode.HALF_EVEN).stripTrailingZeros(), "CNY")
        else -> null
    }
    companion object {
        // ECB published EUR/USD=1.1172 and EUR/CNY=7.4326 for 2026-10-30.
        // Cross-rate snapshot is intentionally dated; it is not a live merchant conversion rate.
        val BUNDLED = ReferenceExchangeRate(BigDecimal("7.4326").divide(BigDecimal("1.1172"), 12, RoundingMode.HALF_EVEN),
            "2026-10-30", "https://www.ecb.europa.eu/stats/eurofxref/", "ecb-20261030-v1")
    }
}

object CnyDisplay {
    fun format(value: BigDecimal): String = when {
        value.signum() > 0 && value < BigDecimal("0.000001") -> "<¥0.000001"
        else -> "¥" + value.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
    fun money(value: Money, approximate: Boolean = true, rate: ReferenceExchangeRate = ReferenceExchangeRate.BUNDLED): String {
        val converted = rate.displayAmount(value.amount, value.currency) ?: return "${value.amount.stripTrailingZeros().toPlainString()} ${value.currency}"
        return (if (approximate || value.currency != "CNY") "约 " else "") + format(converted)
    }
    fun assessment(cost: CostAssessment): String = cost.money?.let {
        (if (cost.partial) "基础参考 " else "") + money(it, cost.kind != "upstream")
    } ?: when {
        cost.note.contains("冲突") || cost.note.contains("不一致") || cost.note.contains("无效") -> "用量待核对"
        cost.note.contains("价格待匹配") -> "待匹配价格"
        cost.note.contains("用量未知") || cost.note.contains("用量缺失") -> "上游用量未完整返回"
        else -> "费用待核对"
    }
    fun summary(summary: UsageSummary, rate: ReferenceExchangeRate = ReferenceExchangeRate.BUNDLED): String {
        if (summary.requests == 0) return "暂无消费"
        if (summary.costs.isEmpty()) return "费用待核对"
        var cny = BigDecimal.ZERO
        var included = 0
        val other = mutableListOf<String>()
        summary.costs.forEach { (currency, totals) ->
            val original = totals.upstream.add(totals.estimated)
            val converted = rate.displayAmount(original, currency)
            if (converted == null) other += "${original.stripTrailingZeros().toPlainString()} $currency"
            else { cny = cny.add(converted); included += totals.upstreamRequests + totals.estimatedRequests }
        }
        val prefix = when { summary.unknownCostRequests > 0 -> "已知部分 "; summary.partialCostRequests > 0 -> "基础参考 "; else -> "" }
        return prefix + (listOfNotNull(if (included > 0) "约 " + format(cny) else null) + other).joinToString(" / ")
    }

    fun sources(summary: UsageSummary, rate: ReferenceExchangeRate = ReferenceExchangeRate.BUNDLED): List<String> = buildList {
        fun show(label: String, requests: Int, amount: BigDecimal, currency: String) {
            if (requests == 0) return
            val cny = if (currency == "USD") rate.displayAmount(amount, currency)?.let { " · 约 ${format(it)}" } else null
            add("$label $requests 次 · ${amount.stripTrailingZeros().toPlainString()} $currency${cny.orEmpty()}")
        }
        summary.costs.toSortedMap().forEach { (currency, totals) ->
            show("上游报告", totals.upstreamRequests, totals.upstream, currency)
            show("本地估算", totals.estimatedRequests, totals.estimated, currency)
        }
        if (summary.partialCostRequests > 0) add("其中 ${summary.partialCostRequests} 次估算含假设")
        if (summary.unknownCostRequests > 0) add("费用未知 ${summary.unknownCostRequests} 次 · 未计入金额")
    }
    fun exchangeDetails(money: Money, rate: ReferenceExchangeRate = ReferenceExchangeRate.BUNDLED): String =
        "原币：${money.amount.stripTrailingZeros().toPlainString()} ${money.currency}" + if (money.currency == "USD")
            "\n参考汇率：1 USD = ${rate.usdToCny.stripTrailingZeros().toPlainString()} CNY\n日期：${rate.date} · ${rate.version}\n来源：${rate.source}\n仅展示换算，不代表商家结算汇率。" else ""
}
