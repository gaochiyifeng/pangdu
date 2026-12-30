package cn.pocket.assistant.ledger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerSummaryTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1794880800000L
    private val monthStart = now - 10 * day

    private fun record(cents: Long, merchant: String, category: String, time: Long, direction: LedgerDirection = LedgerDirection.PAY) =
        LedgerRecord(0, time, cents, merchant, category, "wechat", direction)

    @Test
    fun totalsAndCategoryShares() {
        val records = listOf(
            record(1800, "瑞幸咖啡", "餐饮", now - day),
            record(8200, "海底捞", "餐饮", now - 2 * day),
            record(30000, "中国石化加油站", "交通", now - 3 * day),
            record(5000, "京东商城", "购物", now - 4 * day)
        )
        val result = LedgerSummary.compute(records, monthStart, now + 1)
        assertEquals(45000, result.totalCents)
        assertEquals(4, result.count)
        assertEquals(listOf("交通", "餐饮", "购物"), result.categories.map { it.category })
        assertEquals(30000, result.categories.first().cents)
        assertEquals(66, result.categories.first().share) // 30000/45000
        assertTrue(result.categories.first().cents > result.categories.last().cents)
    }

    @Test
    fun refundAndIncomeAreSeparateFromSpending() {
        val records = listOf(
            record(1800, "瑞幸咖啡", "餐饮", now - day),
            record(1200, "退款", "其他", now - day, LedgerDirection.REFUND),
            record(20000, "张三", "其他", now - day, LedgerDirection.INCOME)
        )
        val result = LedgerSummary.compute(records, monthStart, now + 1)
        assertEquals(1800, result.totalCents)
        assertEquals(1200, result.refundCents)
        assertEquals(20000, result.incomeCents)
        assertEquals(1, result.count)
    }

    @Test
    fun comparesWithPreviousPeriodOfSameLength() {
        val span = now - monthStart + 1
        val previous = monthStart - span / 2
        val records = listOf(
            record(3000, "瑞幸咖啡", "餐饮", now - day),
            record(1000, "便利店", "购物", previous)
        )
        val result = LedgerSummary.compute(records, monthStart, now + 1)
        assertTrue(result.previousTotalCents > 0)
        assertEquals(200, result.deltaPercent) // 3000 vs 1000
    }

    @Test
    fun cardCarriesTitleRowsAndFootnote() {
        val records = listOf(
            record(1800, "瑞幸咖啡", "餐饮", now - day),
            record(8200, "海底捞", "餐饮", now - 2 * day),
            record(30000, "中国石化加油站", "交通", now - 3 * day)
        )
        val result = LedgerSummary.compute(records, monthStart, now + 1)
        val card = LedgerSummary.card(result, "本月")
        assertEquals(cn.pocket.assistant.cards.CardType.LEDGER, card.type)
        assertTrue(card.title.contains("本月支出 ¥400"))
        assertTrue(card.rows.any { it.cells[0] == "交通" && it.cells[1] == "¥300" })
        assertTrue(card.subtitle.contains("共 3 笔"))
        assertTrue(card.rows.any { it.highlight })
    }

    @Test
    fun rangeKeywordsResolveToStartOfPeriod() {
        val (todayStart, _) = LedgerSummary.rangeOf("today", now)
        assertTrue(todayStart <= now)
        val (weekStart, _) = LedgerSummary.rangeOf("week", now)
        assertTrue(weekStart <= todayStart)
        val (allStart, _) = LedgerSummary.rangeOf("all", now)
        assertEquals(0L, allStart)
        assertEquals("本月", LedgerSummary.labelOf("month"))
        assertEquals("今天", LedgerSummary.labelOf("today"))
    }

    @Test
    fun yuanFormatting() {
        assertEquals("18", LedgerSummary.yuanText(1800))
        assertEquals("18.05", LedgerSummary.yuanText(1805))
        assertEquals("0.50", LedgerSummary.yuanText(50))
    }
}
