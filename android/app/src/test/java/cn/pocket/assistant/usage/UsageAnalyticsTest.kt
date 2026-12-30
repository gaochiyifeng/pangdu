package cn.pocket.assistant.usage

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

class UsageAnalyticsTest {
    private fun entry(id: String, date: String, connection: String = "a", model: String = "m", conversation: String? = "chat1") = UsageEntry(
        UsageTicket(id, Instant.parse(date).toEpochMilli(), "openai", connection, connection, "https://example.com:443", model, "RESPONSES", "chat", null, conversation, "task1"),
        ApiUsage(inputTokens = 100, outputTokens = 20, totalTokens = 120), "completed", CostAssessment("unknown", note = "unknown"), 2000)

    @Test fun filtersUseExactRelayModelAndRealDatesWithoutSyntheticBuckets() {
        val rows = listOf(entry("1", "2026-11-01T01:00:00Z"), entry("2", "2026-11-03T01:00:00Z"), entry("3", "2026-11-03T02:00:00Z", "b"), entry("4", "2026-11-03T03:00:00Z", model = "other"))
        val data = UsageAnalytics.dashboard(UsageLedgerState(entries = rows), UsageFilter(connectionId = "a", modelId = "m"), ZoneId.of("UTC"))
        assertEquals(2, data.summary.requests)
        assertEquals(listOf("2026-11-01", "2026-11-03"), data.days.map { it.date.toString() })
        assertEquals(2000L, data.averageElapsedMillis)
        assertEquals(2, data.summary.unknownCostRequests)
        val start = Instant.parse("2026-11-03T00:00:00Z").toEpochMilli()
        assertEquals(1, UsageAnalytics.dashboard(UsageLedgerState(entries = rows), UsageFilter("a", "m", start, start + 86400000), ZoneId.of("UTC")).summary.requests)
    }

    @Test fun undatedArchivesCountOnlyInUnrestrictedTotalAndNeverInTrendOrSession() {
        val old = entry("old", "2026-10-01T00:00:00Z", conversation = null)
        val state = UsageLedgerState(entries = listOf(entry("new", "2026-11-03T00:00:00Z")), archives = listOf(UsageArchive.from(old).copy(dayBucket = null, dayZone = null, elapsedTotalMillis = 0, measuredRequests = 0)))
        val all = UsageAnalytics.dashboard(state)
        assertEquals(2, all.summary.requests); assertEquals(1, all.includedArchiveRequests)
        assertEquals(1, all.days.sumOf { it.summary.requests })
        val filtered = UsageAnalytics.dashboard(state, UsageFilter(startInclusive = 0))
        assertEquals(1, filtered.summary.requests); assertEquals(1, filtered.excludedArchiveRequests)
        val session = UsageAnalytics.dashboard(state, UsageFilter(conversationId = "chat1"))
        assertEquals(1, session.summary.requests); assertEquals(1, session.excludedArchiveRequests)
    }

    @Test fun legacyRecordsDoNotInventDurationOrConversationAndNewFieldsRoundTrip() {
        val fresh = entry("new", "2026-11-03T00:00:00Z")
        assertEquals(fresh, UsageJson.readEntry(UsageJson.entry(fresh)))
        val json = UsageJson.entry(fresh)
        json.remove("elapsed_ms"); json.getJSONObject("ticket").remove("conversation_id"); json.getJSONObject("ticket").remove("task_id")
        val restored = UsageJson.readEntry(json)
        assertNull(restored.elapsedMillis); assertNull(restored.ticket.conversationId); assertNull(restored.ticket.taskId)
        val filtered = UsageAnalytics.dashboard(UsageLedgerState(entries = listOf(restored)), UsageFilter(conversationId = "chat1"))
        assertEquals(0, filtered.summary.requests); assertEquals(1, filtered.unassignedConversationRequests)
    }

    @Test fun timezoneChangeDoesNotSplitAnArchivedDayIntoInventedHours() {
        val archive = UsageArchive.from(entry("a", "2026-11-03T10:00:00Z"), ZoneId.of("Asia/Shanghai"))
        val state = UsageLedgerState(archives = listOf(archive))
        val utc = UsageAnalytics.dashboard(state, zone = ZoneId.of("UTC"))
        assertEquals(1, utc.summary.requests); assertTrue(utc.days.isEmpty()); assertEquals(1, utc.undatedTrendRequests)
        val start = Instant.parse("2026-11-03T00:00:00Z").toEpochMilli()
        val partial = UsageAnalytics.dashboard(state, UsageFilter(startInclusive = start, endExclusive = start + 86400000), ZoneId.of("UTC"))
        assertEquals(0, partial.summary.requests); assertEquals(1, partial.excludedArchiveRequests)
    }
}
