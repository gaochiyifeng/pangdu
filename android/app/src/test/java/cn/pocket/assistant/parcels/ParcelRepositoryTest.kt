package cn.pocket.assistant.parcels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ParcelRepositoryTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun repo() = ParcelRepository(File(tmp.root, "parcels.json"))

    @Test
    fun persistsAndDeduplicates() {
        val r = repo()
        val first = r.addFromTexts(listOf("菜鸟驿站取件码 3-2-1056"))
        assertEquals(1, first.size)

        val second = r.addFromTexts(listOf("【菜鸟驿站】提醒 取件码 3-2-1056", "丰巢取件码 12345678"))
        assertEquals(2, second.size)
        assertEquals(setOf("3-2-1056", "12345678"), second.map { it.code }.toSet())

        // A fresh repository reads the same data back from disk.
        assertEquals(2, repo().load().size)
    }

    @Test
    fun removeByCode() {
        val r = repo()
        r.addFromTexts(listOf("菜鸟驿站取件码 3-2-1056", "丰巢取件码 12345678"))
        r.removeByCode("3-2-1056")
        assertEquals(listOf("12345678"), r.load().map { it.code })
    }

    @Test
    fun cardJsonContainsItems() {
        val r = repo()
        r.addFromTexts(listOf("菜鸟驿站取件码 3-2-1056"))
        val json = cn.pocket.assistant.cards.CardTools.serialize(ParcelTools.buildCard(r.load()))
        assertTrue(json.contains("parcels"))
        assertTrue(json.contains("3-2-1056"))
        assertTrue(json.contains("已取"))
    }

    @Test
    fun dropsPickupsOlderThanRetentionWindow() {
        var now = 1_000_000_000_000L
        val file = File(tmp.root, "parcels.json")
        val r = ParcelRepository(file) { now }

        r.addFromTexts(listOf("菜鸟驿站取件码 3-2-1056"))
        assertEquals(1, r.load().size)

        // 29 days later it is still listed; the day after the 30-day window it is gone for good.
        now += 29L * DAY
        assertEquals(1, r.load().size)
        now += 2L * DAY
        assertTrue(r.load().isEmpty())
        // The file itself must also shrink, not just the in-memory view.
        assertEquals("[]", file.readText())
    }

    @Test
    fun repeatedNotificationKeepsOriginalTimestamp() {
        var now = 1_000_000_000_000L
        val r = ParcelRepository(File(tmp.root, "parcels.json")) { now }

        r.addFromTexts(listOf("菜鸟驿站取件码 3-2-1056"))
        now += 20L * DAY
        // A repeated push of the same code must not extend its lifetime indefinitely.
        r.addFromTexts(listOf("【菜鸟驿站】取件码 3-2-1056 请及时领取"))
        assertEquals(1_000_000_000_000L, r.load().single().createdAt)

        now += 11L * DAY
        assertTrue(r.load().isEmpty())
    }

    @Test
    fun staleEventCannotReappearAtTheBoundaryAndReplayDoesNotRenewAge() {
        val seen = 1_700_000_000_000L
        var now = seen + 29 * DAY
        val file = File(tmp.root, "parcels.json")
        val r = ParcelRepository(file) { now }
        val message = listOf("菜鸟驿站取件码 3-2-1056")
        assertEquals(seen, r.addFromTexts(message, seen).single().createdAt)
        assertEquals(seen, r.addFromTexts(message, now).single().createdAt)
        now = seen + 30 * DAY
        assertTrue(r.addFromTexts(message, seen).isEmpty())
        assertTrue(r.addFromTexts(message, now + DAY).isEmpty())
        assertEquals("[]", file.readText())
        assertEquals(now, r.addFromTexts(message, now).single().createdAt)
    }

    @Test
    fun legacyRawAndDuplicateRowsAreRemovedAndUndatedRowsExpire() {
        val seen = 1_700_000_000_000L
        var now = seen + DAY
        val file = File(tmp.root, "parcels.json")
        file.writeText("""[
          {"code":"ab1234","station":"丰巢","carrier":"","raw":"private-body","createdAt":1700000000000},
          {"code":"ＡＢ１２３４","station":"","carrier":"顺丰","createdAt":1700086400000},
          {"code":"8866","station":"private-address","carrier":"private-name","raw":"private-phone"}
        ]""")
        assertTrue(file.setLastModified(seen))
        val r = ParcelRepository(file) { now }
        val rows = r.load()
        assertEquals(listOf("AB1234","8866"), rows.map { it.code })
        assertEquals("顺丰", rows.first().carrier)
        assertEquals("丰巢", rows.first().station)
        assertTrue(rows.all { it.createdAt == seen })
        assertFalse(file.readText().contains("private"))
        assertFalse(file.readText().contains("raw"))
        now = seen + 30 * DAY
        assertTrue(r.load().isEmpty())
        assertEquals("[]", file.readText())
    }

    @Test
    fun activeCodeStaysOnLocalCardButNotInNotificationToolOrStoredMessageText() {
        val pickups = repo().addFromTexts(listOf(
            "顺丰取件码 682741，private-address", "丰巢再次提醒，取件码 ６８２７４１"
        ))
        assertEquals(1, pickups.size)
        val stored = File(tmp.root, "parcels.json").readText()
        assertFalse(stored.contains("private-address"))
        assertFalse(stored.contains("raw"))
        assertTrue(ParcelTools.buildCard(pickups).items.single().title.contains("682741"))
        val summary = cn.pocket.assistant.library.notificationSummary(pickups, listOf(
            cn.pocket.assistant.privacy.PrivacyEntry(1, "短信", "旧通知 682741 private-address", "快递取件码"),
            cn.pocket.assistant.privacy.PrivacyEntry(2, "微信", "private-body", "自动记账")
        ))
        assertEquals(2, org.json.JSONObject(summary).getInt("count"))
        assertTrue(summary.contains("丰巢") && summary.contains("顺丰"))
        assertFalse(summary.contains("682741") || summary.contains("private"))
        repo().removeByCode("６８２７４１")
        assertTrue(repo().load().isEmpty())
    }

    @Test
    fun concurrentReadsAndIngestsDoNotLoseDistinctEvents() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val writes = (0 until 20).map { index ->
                pool.submit {
                    val r = repo()
                    r.load()
                    r.addFromTexts(listOf("取件码 " + (1000 + index % 10)))
                }
            }
            writes.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals((1000..1009).map { it.toString() }.toSet(), repo().load().map { it.code }.toSet())
            assertEquals(10, repo().load().size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun unreadableJsonIsNotSilentlyReplaced() {
        val file = File(tmp.root, "parcels.json")
        file.writeText("partial-json")
        repo().addFromTexts(listOf("取件码 4321"))
        assertTrue(runCatching { repo().load() }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching { repo().removeByCode("4321") }.exceptionOrNull() is java.io.IOException)
        assertEquals("partial-json", file.readText())
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
