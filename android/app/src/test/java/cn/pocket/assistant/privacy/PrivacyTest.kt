package cn.pocket.assistant.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrivacyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val hour = 60L * 60 * 1000

    @Test
    fun allowsSixPerHourThenBlocks() {
        var now = 1_000_000_000_000L
        val limiter = ShopRateLimiter { now }
        repeat(6) { assertTrue("第 ${it + 1} 次应允许", limiter.allow("com.sankuai.meituan", now)) }
        assertFalse(limiter.allow("com.sankuai.meituan", now))
        assertEquals(0, limiter.remaining("com.sankuai.meituan", now))
        // A different platform has its own bucket.
        assertTrue(limiter.allow("com.taobao.taobao", now))
        // Next hour resets.
        now += hour
        assertTrue(limiter.allow("com.sankuai.meituan", now))
    }

    @Test
    fun limitCanOnlyBeLowered() {
        val limiter = ShopRateLimiter { 0L }
        limiter.limit = 3
        assertEquals(3, limiter.limit)
        limiter.limit = 99
        assertEquals(ShopRateLimiter.MAX_LIMIT, limiter.limit)
        limiter.limit = 0
        assertEquals(1, limiter.limit)
    }

    @Test
    fun riskNoticeShowsExactlyOnce() {
        val gate = RiskNoticeGate(RiskNoticeGate.MemoryFlagStore())
        assertTrue(gate.shouldShow(RiskNoticeGate.SHOP_READ))
        gate.acknowledge(RiskNoticeGate.SHOP_READ)
        assertFalse(gate.shouldShow(RiskNoticeGate.SHOP_READ))
        // A second look at the same feature must not show it again.
        assertFalse(gate.shouldShow(RiskNoticeGate.SHOP_READ))
        assertTrue(RiskNoticeGate.TEXT.contains("不会替你付款"))
    }

    @Test
    fun ledgerRecordsCapsAndRevokes() {
        val file = File(tmp.root, "privacy.json")
        var now = 1_000_000_000_000L
        val ledger = PrivacyLedger(file) { now }
        ledger.record("微信", "支付通知", "自动记账")
        now += 1000
        ledger.record("短信", "快递取件码", "快递取件码")
        assertEquals(2, ledger.load().size)
        // Newest first.
        assertEquals("短信", ledger.load().first().app)

        ledger.revoke("微信")
        assertEquals(listOf("短信"), ledger.load().map { it.app })

        // A fresh instance reads the same file back.
        assertEquals(1, PrivacyLedger(file) { now }.load().size)

        repeat(PrivacyLedger.MAX_ENTRIES + 20) { ledger.record("微信", "读屏", "比价") }
        assertEquals(PrivacyLedger.MAX_ENTRIES, ledger.load().size)

        ledger.clear()
        assertTrue(ledger.load().isEmpty())
    }

    @Test
    fun parcelAccessAuditsKeepPurposeAndSourceWithoutOldOrNewMessageBodies() {
        val file = File(tmp.root, "privacy.json")
        file.writeText("""[
            {"time":100,"app":"短信","what":"短信：取件码 883211 私人地址","purpose":"快递取件码"},
            {"time":90,"app":"微信","what":"支付通知","purpose":"自动记账"}
        ]""")
        val ledger = PrivacyLedger(file) { 200L }
        assertEquals(PrivacyLedger.PARCEL_READ, ledger.load().first().what)
        assertFalse(file.readText().contains("883211"))
        ledger.record("京东", "通知：取件码 775533 私人地址", PrivacyLedger.PARCEL_PURPOSE)
        val records = PrivacyLedger(file).load()
        assertEquals(listOf("京东", "短信", "微信"), records.map { it.app })
        assertEquals("支付通知", records.last().what)
        assertTrue(records.take(2).all { it.what == PrivacyLedger.PARCEL_READ })
        assertFalse(file.readText().contains("775533") || file.readText().contains("私人地址"))
    }

    @Test
    fun fileFlagStorePersists() {
        val file = File(tmp.root, "flags.json")
        val store = RiskNoticeGate.FileFlagStore(file)
        RiskNoticeGate(store).acknowledge(RiskNoticeGate.SHOP_READ)
        assertFalse(RiskNoticeGate(RiskNoticeGate.FileFlagStore(file)).shouldShow(RiskNoticeGate.SHOP_READ))
    }
}
