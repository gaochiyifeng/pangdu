package cn.pocket.assistant.usage

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

class UsageArchiveRetentionTest {
    @get:Rule val folder = TemporaryFolder()
    private val zone = ZoneId.systemDefault()
    private val first = LocalDate.parse("2026-11-01").atStartOfDay(zone).toInstant().toEpochMilli()
    private val second = LocalDate.parse("2026-11-02").atStartOfDay(zone).toInstant().toEpochMilli()
    private val third = LocalDate.parse("2026-11-03").atStartOfDay(zone).toInstant().toEpochMilli()
    private val usage = ApiUsage(inputTokens = 100, outputTokens = 20, totalTokens = 120, reportedCost = Money(BigDecimal("0.01"), "USD"))
    private fun entry(id: Int, day: Long, conversation: String) = UsageEntry(
        UsageTicket("r$id", day + 3600000, "openai", "relay", "Relay", "https://example.com:443", "exact-model", "RESPONSES", "chat", null, conversation, "task$id"),
        usage, "completed", UsageAccounting.cost(usage, null), elapsedMillis = 1000)

    @Test fun realFiveThousandDetailLimitRetainsSessionTotalsDatedMoneyAndDurationAfterReload() = runBlocking {
        // Seed the previous valid ledger once; avoid 5,000 redundant full-file writes in the test.
        val previous = (0 until UsageLedger.MAX_ENTRIES).map { i -> if (i < 2500) entry(i, first, "chat-a") else entry(i, second, "chat-b") }
        val file = File(folder.root, "ledger.json")
        file.writeText(JSONObject().put("version", 1).put("entries", JSONArray(previous.map(UsageJson::entry))).put("prices", JSONArray()).put("archives", JSONArray()).toString())
        val ledger = UsageLedger(file)
        repeat(2) { i -> assertTrue(ledger.record(entry(5000 + i, second, "chat-b").ticket, usage, elapsedMillis = 3000)) }
        val reloaded = UsageLedger(file); reloaded.refresh()
        val state = reloaded.state.value
        assertEquals(5000, state.entries.size)
        assertEquals(2L, state.prunedRequests)
        assertEquals(1, state.archives.size)
        assertEquals("chat-a", state.archives.single().conversationId)
        assertEquals("2026-11-01", state.archives.single().dayBucket)
        assertEquals(2, state.archives.single().measuredRequests)
        val all = UsageAnalytics.dashboard(state, zone = zone)
        assertEquals(5002, all.summary.requests); assertEquals(5002, all.measuredRequests)
        assertEquals(0, BigDecimal("50.02").compareTo(all.summary.costs.getValue("USD").upstream))
        assertEquals(listOf(2500, 2502), all.days.map { it.summary.requests })
        val chat = UsageAnalytics.dashboard(state, UsageFilter(conversationId = "chat-a"), zone)
        assertEquals(2500, chat.summary.requests); assertEquals(300000L, chat.summary.total.known)
        assertEquals(0, BigDecimal("25").compareTo(chat.summary.costs.getValue("USD").upstream))
        val dated = UsageAnalytics.dashboard(state, UsageFilter("relay", "exact-model", first, second, "chat-a"), zone)
        assertEquals(2500, dated.summary.requests); assertEquals(0, dated.excludedArchiveRequests)
        assertEquals(0, BigDecimal("25").compareTo(dated.summary.costs.getValue("USD").upstream))
        assertEquals(2502, UsageAnalytics.dashboard(state, UsageFilter(startInclusive = second, endExclusive = third), zone).summary.requests)
    }

    @Test fun oldArchiveMissingDateAndSessionStaysUnknownWithoutMigrationGuess() {
        val json = UsageJson.archive(UsageArchive.from(entry(1, first, "chat-a"), zone))
        listOf("conversation_id", "day_bucket", "day_zone", "elapsed_total_ms", "measured_requests").forEach(json::remove)
        val old = UsageJson.readArchive(json)
        assertNull(old.conversationId); assertNull(old.dayBucket); assertNull(old.dayZone)
        assertEquals(0, old.measuredRequests); assertEquals(0L, old.elapsedTotalMillis)
        val state = UsageLedgerState(archives = listOf(old))
        assertEquals(1, UsageAnalytics.dashboard(state).summary.requests)
        assertEquals(0, UsageAnalytics.dashboard(state, UsageFilter(startInclusive = first, endExclusive = second), zone).summary.requests)
    }
}
