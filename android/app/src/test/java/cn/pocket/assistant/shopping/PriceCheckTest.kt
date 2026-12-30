package cn.pocket.assistant.shopping

import cn.pocket.assistant.cards.CardParser
import cn.pocket.assistant.core.ToolCall
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 合成报价，仅测试本地核算，不作为真实跨平台报价或商家验收证据。 */
class PriceCheckTest {
    private val now = 1_800_000_000_000L

    private fun target() = JSONObject().put("product", "测试型号 A").put("spec", "蓝色 250ml × 2瓶").put("quantity", 2)
    private fun quote(platform: String = "jd") = target().put("platform", platform)
        .put("source", "合成样本 $platform").put("observed_at_ms", now - 60_000L)
        .put("subtotal_cents", 3019).put("delivery_cents", 100).put("discount_cents", 0)
    private fun coupon() = quote().put("discount_cents", 500).put("min_spend_cents", 3019)
        .put("eligible", true).put("conditions", "已领会员券，不可叠加")
    private fun compare(vararg rows: JSONObject) = PriceCheck.compare(
        target().put("quotes", JSONArray(rows.toList())), takeout = false, now = now
    )
    private fun card(result: JSONObject) = CardParser.parse(result.getJSONObject("card").toString())

    @Test
    fun countsShippingOnceDisplaysEvidenceAndPreservesCents() {
        val result = compare(coupon().put("checkout_cents", 2619), quote("taobao").put("delivery_cents", 0))
        assertEquals(2619L, result.getLong("lowest_cents"))
        assertEquals("京东", result.getJSONArray("lowest_platforms").getString(0))
        val card = card(result)
        assertTrue(card.rows.first().highlight)
        assertEquals("26.19", card.rows.first().cells[1])
        val info = card.rows.first().cells.last()
        listOf("250ml", "× 2", "小计 30.19", "运费 1.00", "满30.19减5.00", "会员券", "合成样本 jd", "报价 20", "结算金额一致")
            .forEach { assertTrue(it, info.contains(it)) }
        assertTrue(card.actions.isEmpty() && card.rows.all { it.actions.isEmpty() })
    }

    @Test
    fun shippingDoesNotMeetThresholdAndUnconfirmedCouponsDoNotRank() {
        val result = compare(coupon().put("min_spend_cents", 3020), coupon().put("platform", "pdd").put("eligible", false),
            coupon().put("platform", "taobao").apply { remove("eligible") })
        assertEquals(3119L, result.getLong("lowest_cents"))
        assertEquals(2, result.getJSONArray("lowest_platforms").length())
        val card = card(result)
        assertTrue(card.subtitle.contains("并列"))
        assertEquals(listOf(true, true, false), card.rows.map { it.highlight })
        assertTrue(card.rows.last().cells.last().contains("优惠条件待核实"))
    }

    @Test
    fun neverRanksDifferentQuantityVariantSamePlatformOrUnresolvedSource() {
        val result = compare(quote(), quote(), quote("pdd").put("spec", "蓝色 250ml × 1瓶"),
            quote("pdd").put("product", "测试型号 B"), quote("pdd").put("quantity", 1),
            quote("pdd").put("source", "https://item.jd.com/123456.html"),
            quote("taobao").put("source", "https://m.tb.cn/abcdef"), quote("taobao").put("source", ""))
        assertEquals(1, result.getInt("comparable_platforms"))
        assertTrue(result.isNull("lowest_cents"))
        assertTrue(card(result).rows.none { it.highlight })
        assertTrue(card(result).rows.drop(2).all { it.cells[1] == "—" })
    }

    @Test
    fun staleFutureExpiredAndConflictingTotalsStayUnranked() {
        val result = compare(quote().put("observed_at_ms", now - 900_000L),
            quote("taobao").put("observed_at_ms", now - 900_001L),
            quote("pdd").put("observed_at_ms", now + 1), quote("pdd").put("expires_at_ms", now),
            coupon().put("platform", "pdd").put("checkout_cents", 2119))
        assertEquals(1, result.getInt("comparable_platforms"))
        assertTrue(card(result).rows.last().cells.last().contains("结算金额不符"))
        assertTrue(card(result).rows.none { it.highlight })
    }

    @Test
    fun rejectsMissingMalformedNegativeAndOverflowingAmounts() {
        for (invalid in listOf(JSONObject.NULL, 2.5, "0", false, -1L, Long.MAX_VALUE)) {
            val result = compare(quote(), quote("pdd").put("delivery_cents", invalid))
            assertTrue(result.isNull("lowest_cents"))
            assertEquals("—", card(result).rows.last().cells[1])
        }
        for (field in listOf("delivery_cents", "discount_cents", "conditions", "min_spend_cents", "observed_at_ms")) {
            assertEquals(0, compare(coupon().apply { remove(field) }).getInt("comparable_platforms"))
        }
        assertFalse(compare().getBoolean("ok"))
        assertFalse(compare(*Array(9) { quote() }).getBoolean("ok"))
    }

    @Test
    fun checksBranchPackingAndDiscountBasisForTakeout() {
        fun meal() = JSONObject().put("shop", "合成东店").put("dish", "测试饮品").put("spec", "大杯 热").put("quantity", 1)
        fun row(id: String) = meal().put("platform", id).put("source", "合成样本 $id").put("observed_at_ms", now)
            .put("subtotal_cents", 1500).put("delivery_cents", 120).put("packing_cents", 100)
            .put("discount_cents", 500).put("min_spend_cents", 1600).put("eligible", true).put("conditions", "仅商品")
        val quotes = JSONArray().put(row("meituan")).put(row("eleme").put("packing_cents", 0))
            .put(row("jd").apply { remove("packing_cents") }).put(row("jd").put("shop", "合成西店"))
        val result = PriceCheck.compare(meal().put("quotes", quotes), takeout = true, now = now)
        assertEquals(1620L, result.getLong("lowest_cents"))
        assertEquals(listOf("17.20", "16.20", "—", "—"), card(result).rows.map { it.cells[1] })
        assertTrue(card(result).actions.isEmpty())
    }

    @Test
    fun toolsPublishSchemaAndOnlyEmitReadOnlyCards() {
        val specs = ShoppingTools.specs().associateBy { it.name }
        assertTrue(specs.getValue(ShoppingTools.NAME).parameters.has("required"))
        for (name in listOf(ShoppingTools.SHOP_COMPARE, ShoppingTools.TAKEOUT_COMPARE)) {
            assertTrue(ShoppingTools.handles(name))
            val quotes = specs.getValue(name).parameters.getJSONObject("properties").getJSONObject("quotes")
            assertTrue(quotes.getJSONObject("items").getJSONObject("properties").has("source"))
            val empty = JSONObject(ShoppingTools.execute(ToolCall("id", name, "{}")) { error("缺少报价不应生成卡片") })
            assertFalse(empty.getBoolean("shown"))
        }
        var shown = ""
        val input = target().put("quotes", JSONArray().put(quote()))
        val call = ToolCall("id", ShoppingTools.SHOP_COMPARE, input.toString())
        val result = JSONObject(ShoppingTools.execute(call) { shown = it })
        assertTrue(result.getBoolean("shown"))
        assertEquals(card(result), CardParser.parse(shown))
        assertFalse(JSONObject(ShoppingTools.execute(call)).getBoolean("shown"))
    }
}
