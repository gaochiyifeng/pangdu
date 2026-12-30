package cn.pocket.assistant.ledger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerParserTest {

    private val now = 1794880800000L

    private fun wechat(text: String, title: String = "微信支付") =
        LedgerParser.parse(LedgerParser.WECHAT, title, text, now)

    private fun alipay(text: String, title: String = "支付宝") =
        LedgerParser.parse(LedgerParser.ALIPAY, title, text, now)

    @Test
    fun wechatPaymentSamples() {
        val cases = listOf(
            "向瑞幸咖啡支付 ¥18.00" to (1800L to "瑞幸咖啡"),
            "付款成功 ¥35.50 星巴克" to (3550L to "星巴克"),
            "在美团外卖消费 45.80元" to (4580L to "美团外卖"),
            "微信支付凭证：向麦当劳（国贸店）付款 27.00元" to (2700L to "麦当劳（国贸店）"),
            "已支付 ¥99.90 京东商城" to (9990L to "京东商城"),
            "向中国石化加油站支付 ¥300.00" to (30000L to "中国石化加油站"),
            "向海底捞支付￥268.00" to (26800L to "海底捞")
        )
        cases.forEach { (text, expected) ->
            val entry = wechat(text) ?: error("未识别：$text")
            assertEquals("金额：$text", expected.first, entry.amountCents)
            assertEquals("商户：$text", expected.second, entry.merchant)
            assertEquals(LedgerDirection.PAY, entry.direction)
            assertEquals("wechat", entry.source)
        }
    }

    @Test
    fun wechatNonSpendingDirections() {
        assertEquals(LedgerDirection.INCOME, wechat("收款到账 ¥200.00 来自张三")?.direction)
        assertEquals(LedgerDirection.REFUND, wechat("退款 ¥12.00 已原路退回")?.direction)
        assertEquals(LedgerDirection.RED_PACKET, wechat("你的红包 ¥5.00 已存入零钱")?.direction)
    }

    @Test
    fun wechatDistractorsAreIgnored() {
        assertNull(wechat("张三发来一条消息"))
        assertNull(wechat("你有一笔新的转账待接收"))
        assertNull(wechat("支付成功")) // 没有金额
        assertNull(LedgerParser.parse("com.tencent.mobileqq", "QQ", "向好友支付 ¥1.00", now))
    }

    @Test
    fun alipayPaymentSamples() {
        val cases = listOf(
            "你已成功付款 12.50元" to 1250L,
            "付款成功 ￥68.00 海底捞" to 6800L,
            "向滴滴出行支付 23.40元" to 2340L,
            "你已成功付款 6.00元 便利蜂" to 600L,
            "交易成功 ¥1,080.00".replace(",", "") to 108000L
        )
        cases.forEach { (text, cents) ->
            val entry = alipay(text) ?: error("未识别：$text")
            assertEquals("金额：$text", cents, entry.amountCents)
            assertEquals(LedgerDirection.PAY, entry.direction)
            assertEquals("alipay", entry.source)
        }
        assertEquals("海底捞", alipay("付款成功 ￥68.00 海底捞")?.merchant)
        assertEquals("便利蜂", alipay("你已成功付款 6.00元 便利蜂")?.merchant)
    }

    @Test
    fun alipayNonSpendingAndDistractors() {
        assertEquals(LedgerDirection.INCOME, alipay("收款 ¥150.00 来自李四")?.direction)
        assertEquals(LedgerDirection.REFUND, alipay("退款成功 ¥30.00")?.direction)
        assertEquals(LedgerDirection.RED_PACKET, alipay("红包已领取 ¥8.88")?.direction)
        assertNull(alipay("余额宝昨日收益 0.32元"))
        assertNull(alipay("花呗账单已出，请及时还款"))
    }

    @Test
    fun merchantIsUnknownWhenOnlyBoilerplateRemains() {
        val entry = alipay("你已成功付款 12.50元")!!
        assertEquals("未知商户", entry.merchant)
        assertEquals(LedgerCategory.OTHER, entry.category)
    }

    @Test
    fun categoriesComeFromMerchantKeywords() {
        assertEquals("餐饮", wechat("向瑞幸咖啡支付 ¥18.00")?.category)
        assertEquals("交通", wechat("向中国石化加油站支付 ¥300.00")?.category)
        assertEquals("购物", wechat("已支付 ¥99.90 京东商城")?.category)
        assertEquals("生活", alipay("向国家电网电费支付 ¥120.00")?.category)
    }

    @Test
    fun rawHashIsStableAndUnique() {
        val a = wechat("向瑞幸咖啡支付 ¥18.00")!!
        val b = wechat("向瑞幸咖啡支付 ¥18.00")!!
        val c = wechat("向瑞幸咖啡支付 ¥19.00")!!
        assertEquals(a.rawHash, b.rawHash)
        assertNotEquals(a.rawHash, c.rawHash)
        assertTrue(a.rawHash.matches(Regex("[0-9a-f]{24}")))
    }

    @Test
    fun dedupKeepsOneRowPerNotification() {
        // Models the DB UNIQUE(raw_hash) behaviour without Android: same hash is inserted once.
        val seen = mutableSetOf<String>()
        val entries = listOf(
            wechat("向瑞幸咖啡支付 ¥18.00")!!,
            wechat("向瑞幸咖啡支付 ¥18.00")!!,
            wechat("向星巴克支付 ¥35.00")!!
        )
        val inserted = entries.count { seen.add(it.rawHash) }
        assertEquals(2, inserted)
    }

    @Test
    fun merchantMatcherRequiresSameAmountWithin60s() {
        val pending = LedgerMerchantMatcher.Pending(1800, now)
        assertEquals(
            "瑞幸咖啡",
            LedgerMerchantMatcher.match(
                pending,
                listOf(LedgerMerchantMatcher.PageReading(1800, "瑞幸咖啡", now + 30_000))
            )
        )
        assertNull(
            LedgerMerchantMatcher.match(
                pending,
                listOf(LedgerMerchantMatcher.PageReading(1800, "瑞幸咖啡", now + 61_000))
            )
        )
        assertNull(
            LedgerMerchantMatcher.match(
                pending,
                listOf(LedgerMerchantMatcher.PageReading(1900, "瑞幸咖啡", now + 5_000))
            )
        )
        // Two readings: the closer one wins.
        assertEquals(
            "最近的店",
            LedgerMerchantMatcher.match(
                pending,
                listOf(
                    LedgerMerchantMatcher.PageReading(1800, "很远的店", now + 50_000),
                    LedgerMerchantMatcher.PageReading(1800, "最近的店", now + 2_000)
                )
            )
        )
    }
}
