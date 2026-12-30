package cn.pocket.assistant.ledger

import cn.pocket.assistant.cards.Card
import cn.pocket.assistant.cards.CardRow
import cn.pocket.assistant.cards.CardType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CategoryTotal(val category: String, val cents: Long, val share: Int)

data class LedgerSummaryResult(
    val totalCents: Long,
    val incomeCents: Long,
    val refundCents: Long,
    val count: Int,
    val categories: List<CategoryTotal>,
    val previousTotalCents: Long,
    val dealSavingCents: Long
) {
    val deltaPercent: Int? = if (previousTotalCents == 0L) null
    else (((totalCents - previousTotalCents) * 100.0) / previousTotalCents).toInt()
}

/**
 * T09-04: summaries and the `ledger` card. Pure aggregation, so the numbers can be asserted without
 * Android. Refunds are not subtracted from spending by default (the card shows them separately) —
 * that matches how the notification says "退款" rather than "撤销支付".
 */
object LedgerSummary {

    fun compute(records: List<LedgerRecord>, start: Long, end: Long): LedgerSummaryResult {
        val inRange = records.filter { it.time in start until end }
        val spend = inRange.filter { it.direction == LedgerDirection.PAY }
        val total = spend.sumOf { it.amountCents }
        val byCategory = spend.groupBy { it.category }
            .map { (category, list) ->
                CategoryTotal(
                    category = category,
                    cents = list.sumOf { it.amountCents },
                    share = if (total == 0L) 0 else ((list.sumOf { it.amountCents } * 100) / total).toInt()
                )
            }
            .sortedByDescending { it.cents }
        val span = (end - start).coerceAtLeast(1)
        val previous = records.filter { it.time in (start - span) until start && it.direction == LedgerDirection.PAY }
            .sumOf { it.amountCents }
        return LedgerSummaryResult(
            totalCents = total,
            incomeCents = inRange.filter { it.direction == LedgerDirection.INCOME }.sumOf { it.amountCents },
            refundCents = inRange.filter { it.direction == LedgerDirection.REFUND }.sumOf { it.amountCents },
            count = spend.size,
            categories = byCategory,
            previousTotalCents = previous,
            dealSavingCents = inRange.filter { it.category == LedgerCategory.DEAL_SAVING }.sumOf { it.amountCents }
        )
    }

    fun card(result: LedgerSummaryResult, rangeLabel: String): Card {
        val rows = result.categories.map { c ->
            CardRow(
                cells = listOf(c.category, yuan(c.cents), "${c.share}%"),
                highlight = c.cents == result.categories.maxOfOrNull { it.cents }
            )
        }
        val delta = result.deltaPercent?.let { if (it >= 0) "比上期多 $it%" else "比上期少 ${-it}%" } ?: "上期没有可比数据"
        val footnote = buildString {
            append(delta)
            if (result.refundCents > 0) append("；退款 ¥${yuanText(result.refundCents)} 未抵扣")
            if (result.incomeCents > 0) append("；另有收款 ¥${yuanText(result.incomeCents)}")
            if (result.dealSavingCents > 0) append("；比价省下 ¥${yuanText(result.dealSavingCents)}")
        }
        return Card(
            type = CardType.LEDGER,
            title = "${rangeLabel}支出 ¥${yuanText(result.totalCents)}",
            subtitle = "共 ${result.count} 笔 · $footnote",
            columns = listOf("分类", "金额", "占比"),
            rows = rows,
            footnote = "只统计你授权的微信/支付宝支付通知，数据仅存本机"
        )
    }

    fun yuan(cents: Long): String = "¥" + yuanText(cents)

    fun yuanText(cents: Long): String {
        val sign = if (cents < 0) "-" else ""
        val abs = kotlin.math.abs(cents)
        return if (abs % 100 == 0L) "$sign${abs / 100}" else "$sign${abs / 100}.${"%02d".format(abs % 100)}"
    }

    /** Range keywords accepted by the `ledger_summary` tool. */
    fun rangeOf(keyword: String, now: Long): Pair<Long, Long> {
        val day = 24L * 60 * 60 * 1000
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        return when (keyword.lowercase(Locale.ROOT)) {
            "today", "今天" -> {
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0)
                cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
                cal.timeInMillis to now + 1
            }
            "week", "本周", "这周" -> {
                cal.set(java.util.Calendar.DAY_OF_WEEK, cal.firstDayOfWeek)
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0)
                cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
                cal.timeInMillis to now + 1
            }
            "all", "全部" -> 0L to now + 1
            else -> {
                // default: this month
                cal.set(java.util.Calendar.DAY_OF_MONTH, 1)
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0)
                cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
                cal.timeInMillis to now + 1
            }
        }.let { (s, e) -> s to e }
    }

    fun labelOf(keyword: String): String = when (keyword.lowercase(Locale.ROOT)) {
        "today", "今天" -> "今天"
        "week", "本周", "这周" -> "本周"
        "all", "全部" -> "累计"
        else -> "本月"
    }

    fun dayLabel(millis: Long): String =
        SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(millis))
}
