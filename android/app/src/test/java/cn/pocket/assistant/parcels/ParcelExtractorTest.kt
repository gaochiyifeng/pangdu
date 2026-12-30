package cn.pocket.assistant.parcels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ParcelExtractorTest {

    private data class Case(val text: String, val expectedCode: String?, val station: String = "", val carrier: String = "")

    private val samples = listOf(
        Case("菜鸟驿站：取件码 3-2-1056，请凭码取件", "3-2-1056", "菜鸟驿站"),
        Case("您的包裹已到，凭 8-3-2045 到菜鸟驿站取件", "8-3-2045", "菜鸟驿站"),
        Case("丰巢快递柜 取件码：12345678", "12345678", "丰巢"),
        Case("【丰巢】您的快递已放入丰巢柜，取货码 87654321", "87654321", "丰巢"),
        Case("兔喜生活驿站 提货码 5-1-302", "5-1-302", "兔喜"),
        Case("妈妈驿站通知：取件码 2-4-8891", "2-4-8891", "妈妈驿站"),
        Case("顺丰快递 已放至门口快递柜，取件码 6688", "6688", "快递柜", "顺丰"),
        Case("京东快递 您的包裹已放驿站，取件码 1-2-3456", "1-2-3456", "驿站", "京东快递"),
        Case("中通快递取件码: 778899", "778899", carrier = "中通"),
        Case("圆通速递 凭取件码 3-3-12345 到驿站领取", "3-3-12345", "驿站", "圆通"),
        Case("韵达快递，取件码 4-5-2345", "4-5-2345", carrier = "韵达"),
        Case("申通快递包裹到达，取件码 990011", "990011", carrier = "申通"),
        Case("极兔速递：取件码 6-1-4567", "6-1-4567", carrier = "极兔"),
        Case("邮政EMS 取件码 1234ABCD", "1234ABCD", carrier = "ems"),
        Case("您的快递到了，取件码：2-2-100", "2-2-100"),
        Case("凭码 9-9-99999 取件", "9-9-99999"),
        Case("取货码 3344", "3344"),
        Case("菜鸟驿站提醒您取件，取件码 7-8-1234 超时将退回", "7-8-1234", "菜鸟驿站"),
        Case("包裹已在丰巢柜，取件码 55667788，请注意保管", "55667788", "丰巢"),
        // 5 interference samples that must NOT be recognized
        Case("您的订单已发货，运单号 SF1234567890", null),
        Case("支付宝到账 88.00 元", null),
        Case("验证码 123456，请勿泄露给他人", null),
        Case("您有一条新的好友消息，请查收", null),
        Case("快递员正在派送中，预计下午送达，电话 13800138000", null)
    )

    @Test
    fun extractAllSamples() {
        samples.forEachIndexed { index, case ->
            val parcel = ParcelExtractor.extract(case.text)
            if (case.expectedCode == null) {
                assertNull("sample #$index should NOT be recognized: ${case.text}", parcel)
            } else {
                assertNotNull("sample #$index should be recognized: ${case.text}", parcel)
                assertEquals("sample #$index code", case.expectedCode, parcel!!.code)
                if (case.station.isNotEmpty()) assertEquals("sample #$index station", case.station, parcel.station)
                if (case.carrier.isNotEmpty()) assertEquals("sample #$index carrier", case.carrier, parcel.carrier)
            }
        }
    }

    @Test
    fun deduplicatesByCode() {
        val texts = listOf(
            "菜鸟驿站取件码 3-2-1056",
            "【菜鸟驿站】再次提醒，取件码 3-2-1056",
            "丰巢柜取件码 12345678"
        )
        val parcels = ParcelExtractor.extractAll(texts)
        assertEquals(2, parcels.size)
        assertEquals(setOf("3-2-1056", "12345678"), parcels.map { it.code }.toSet())
    }

    @Test
    fun blankTextReturnsNull() {
        assertNull(ParcelExtractor.extract(""))
        assertNull(ParcelExtractor.extract("   "))
    }

    @Test
    fun repeatedAlertsNormalizeSeparatorsCaseAndWidthAndFillMissingHints() {
        val found = ParcelExtractor.extractAll(listOf(
            "取件码 ３－２－１０５６",
            "京东物流 到丰巢，取件码 3 – 2 – 1056",
            "取货码 ab1234", "顺丰取货码 ＡＢ１２３４"
        ))
        assertEquals(listOf("3-2-1056", "AB1234"), found.map { it.code })
        assertEquals("丰巢", found.first().station)
        assertEquals("京东物流", found.first().carrier)
        assertEquals("顺丰", found.last().carrier)
    }

    @Test
    fun expandedBodyWinsOverTruncatedOrRepeatedPreview() {
        val full = ParcelExtractor.notificationText("丰巢", "取件码 1234…", "取件码 12345678")
        assertEquals("12345678", ParcelExtractor.extract(full)?.code)
        val brief = ParcelExtractor.notificationText("顺丰", "取件码 4321", " ")
        assertEquals("4321", ParcelExtractor.extract(brief)?.code)
    }

    @Test
    fun ignoresVerificationTrackingClosedAndTruncatedCodes() {
        listOf(
            "菜鸟驿站 登录验证码 123456", "【顺丰】凭 124578 登录", "丰巢动态口令 758193",
            "京东快递订单号 12345678", "中通驿站 已签收 取件码 2222",
            "丰巢取件码 662266 已失效", "兔喜取件码 3333 已领取", "菜鸟驿站 已过期 123456",
            "丰巢取件码 13800138000", "取件码 1-2-345678", "取件码 ABCD1234567"
        ).forEach { assertNull(it, ParcelExtractor.extract(it)) }
        assertEquals("221144", ParcelExtractor.extract("菜鸟驿站 221144 请及时取件")?.code)
        assertEquals("123456", ParcelExtractor.extract("即将过期，请凭取件码 123456 领取")?.code)
    }
}
