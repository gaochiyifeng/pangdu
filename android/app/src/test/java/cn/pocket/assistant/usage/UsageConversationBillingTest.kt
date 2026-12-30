package cn.pocket.assistant.usage

import cn.pocket.assistant.UsageTrackedRequest
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.Reply
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal
import java.time.ZoneId

/** Synthetic requests only. No app store, real credentials, price catalog or network. */
class UsageConversationBillingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = Connection("a", "vendor-a", "同名中转", "https://a.invalid/private", "test-key-a", Protocol.RESPONSES)
    private val b = Connection("b", "vendor-b", "同名中转", "https://b.invalid/private", "test-key-b", Protocol.RESPONSES)
    private val chat = "conversation::1::a::same::chat"
    private val tokens = ApiUsage(inputTokens = 1000, outputTokens = 0, totalTokens = 1000)
    private fun price(connection: Connection, input: String) = PriceRule(connection.id, "same", "CNY",
        BigDecimal(input), BigDecimal.ONE, connectionScope = PriceScope.forConnection(connection))

    @Test fun chatSpansTwoRelaysAndARequestCompletingAfterTheSwitchUsesItsOriginalPrice() = runBlocking {
        val file = File(temporary.root, "switch.json")
        val ledger = UsageLedger(file, limit = 3)
        val tracked = UsageTrackedRequest(ledger)
        assertTrue(ledger.setPrice(price(a, "10")))
        assertTrue(ledger.setPrice(price(b, "20")))
        tracked.complete(a, "same", "chat", chat) {
            // B returns first. Its explicit upstream cost must win over the local price.
            tracked.complete(b, "same", "chat", chat) {
                Reply("ignored", usage = tokens.copy(reportedCost = Money(BigDecimal("0.5"), "USD"), reportedModel = "mapped"))
            }
            assertTrue(ledger.setPrice(price(a, "90")))
            Reply("ignored", usage = tokens)
        }
        tracked.complete(b, "same", "agent_analysis", chat) { Reply("ignored", usage = tokens) }
        tracked.complete(b, "same", "chat", "another-chat") { Reply("ignored", usage = tokens) }
        tracked.complete(a, "test-only", "api_test") { Reply("ignored") }
        val restored = UsageLedger(file, limit = 3)
        restored.refresh()
        val state = restored.state.value
        val data = UsageAnalytics.dashboard(state, UsageFilter(conversationId = chat))
        assertEquals(5, UsageAnalytics.dashboard(state).summary.requests)
        assertEquals(3, data.summary.requests)
        assertEquals(3000L, data.summary.total.known)
        assertEquals(2, data.includedArchiveRequests)
        assertEquals(1, data.unassignedConversationRequests)
        assertEquals(2, data.relayModels.size)
        assertEquals(listOf(UsageSlice("same", 3)), data.models)
        assertEquals(data.summary, UsageAccounting.combine(data.relayModels.map { it.summary }))
        val first = data.relayModels.single { it.relay == a.usageRelay() }
        val second = data.relayModels.single { it.relay == b.usageRelay() }
        assertEquals(0, first.summary.costs.getValue("CNY").estimated.compareTo(BigDecimal("0.01")))
        assertEquals(0, second.summary.costs.getValue("CNY").estimated.compareTo(BigDecimal("0.02")))
        assertEquals(0, second.summary.costs.getValue("USD").upstream.compareTo(BigDecimal("0.5")))
        assertEquals(1, second.summary.costs.getValue("USD").upstreamRequests)
        val choices = state.choices(chat, emptyMap())
        assertEquals(2, choices.labels.values.toSet().size)
        assertEquals(setOf("same"), choices.models.getValue(first.relay))
        assertEquals(second.summary, UsageAnalytics.dashboard(state,
            UsageFilter(conversationId = chat, relay = b.usageRelay(), modelId = "same")).summary)
        assertFalse(file.readText().contains("/private"))
        assertFalse(file.readText().contains("ignored"))
    }

    @Test fun filteringBySnapshotOriginAndDayIncludesOnlyWholeBucketsAndProjectsReassessmentOnce() {
        val zone = ZoneId.of("UTC")
        val original = UsageEntry(UsageTicket("original", 1, "vendor", "relay", "same name", "https://old.invalid:443",
            "same", "RESPONSES", "chat", null, chat), tokens, "completed", CostAssessment("unknown", note = "missing"))
        val old = UsageArchive.from(original, zone)
        val otherOrigin = original.copy(ticket = original.ticket.copy(id = "new", endpointOrigin = "https://new.invalid:443"))
        val otherAccount = otherOrigin.copy(ticket = otherOrigin.ticket.copy(id = "other", connectionId = "another"))
        val revision = UsageReassessment("original", 2, "test", "0".repeat(64), old.key, price(a, "1").copy(connectionId = "relay"),
            original.cost, CostAssessment("estimated", Money(BigDecimal("0.01"), "USD"), "assumption", partial = true))
        val state = UsageLedgerState(entries = listOf(otherOrigin, otherAccount), archives = listOf(old),
            reassessments = listOf(revision, revision.copy(calculatedAt = 3)))
        val filter = UsageFilter(startInclusive = 0L, endExclusive = 86400000L, conversationId = chat)
        val all = UsageAnalytics.dashboard(state, filter, zone)
        assertEquals(3, all.relayModels.size)
        assertEquals(3, state.choices(chat, emptyMap()).labels.values.toSet().size)
        assertEquals(1, all.summary.partialCostRequests)
        assertEquals(2, all.summary.unknownCostRequests)
        val focused = UsageAnalytics.dashboard(state, filter.copy(relay = old.relay), zone)
        assertEquals(1, focused.summary.costs.getValue("USD").estimatedRequests)
        assertEquals(focused.summary, focused.relayModels.single().summary)
        assertEquals(1, old.summary.unknownCostRequests)
        val partialDay = UsageAnalytics.dashboard(state, filter.copy(startInclusive = 1L, relay = old.relay), zone)
        assertEquals(1, partialDay.excludedArchiveRequests)
        assertTrue(partialDay.relayModels.isEmpty())
    }

    @Test fun longKeysWithSharedPrefixRemainDistinctInArchivesAndEvidenceCannotEchoCredentials() = runBlocking {
        val file = File(temporary.root, "private.json")
        val ledger = UsageLedger(file, limit = 1)
        val tracked = UsageTrackedRequest(ledger)
        val prefix = "conversation::" + "z".repeat(180)
        val first = prefix + "a"
        val second = prefix + "b"
        val hidden = "test::${a.apiKey}"
        for (key in listOf(first, second, hidden)) {
            tracked.complete(a, "same", "chat", key) {
                Reply("ignored", usage = tokens.copy(responseId = a.apiKey, reportedModel = a.apiKey,
                    evidence = mapOf("response.service_tier" to a.apiKey, "response.reasoning_effort" to a.apiKey, "usage.input_tokens" to "1000")))
            }
        }
        val restored = UsageLedger(file, limit = 1)
        restored.refresh()
        val state = restored.state.value
        assertEquals(2, state.archives.size)
        for (key in listOf(first, second, hidden)) {
            assertEquals(1, UsageAnalytics.dashboard(state, UsageFilter(conversationId = key)).summary.requests)
            assertEquals(setOf("same"), state.choices(key, emptyMap()).models.getValue(a.usageRelay()))
        }
        assertEquals(0, UsageAnalytics.dashboard(state, UsageFilter(conversationId = prefix.take(180))).summary.requests)
        assertEquals("1000", state.entries.single().usage.evidence["usage.input_tokens"])
        assertFalse(file.readText().contains(a.apiKey))
        assertFalse(file.readText().contains(prefix.take(180)))
    }

    @Test fun scopedManualPriceProtectsOnlyTheCurrentCredentialsAndPreservesRequestSnapshot() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "scope.json"))
        val manual = price(a, "1")
        assertTrue(ledger.setPrice(manual))
        val started = ledger.begin(a, "same")
        assertFalse(ledger.importPrices(a.id, listOf(price(a, "2").copy(sourceKind = "upstream"))))
        val replacement = a.copy(apiKey = "other-key")
        assertNull(ledger.begin(replacement, "same").priceSnapshot)
        val imported = price(replacement, "3").copy(sourceKind = "upstream")
        assertTrue(ledger.importPrices(a.id, listOf(imported)))
        assertEquals(imported, ledger.begin(replacement, "same").priceSnapshot)
        assertEquals(manual, started.priceSnapshot)
        assertTrue(ledger.record(started, tokens))
        assertEquals(0, ledger.state.value.entries.single().cost.money!!.amount.compareTo(BigDecimal("0.001")))
    }

    @Test fun cnySourcesRetainZeroUnknownNonConvertibleCurrenciesAndExactTotalsAbovePerRequestLimit() {
        val fx = ReferenceExchangeRate(BigDecimal("7"), "test", "test", "test")
        val empty = UsageAccounting.summarize(emptyList())
        val mixed = empty.copy(requests = 4, unknownCostRequests = 1, partialCostRequests = 1, costs = mapOf(
            "USD" to CurrencySummary(BigDecimal.ZERO, BigDecimal("0.02"), 1, 1),
            "EUR" to CurrencySummary(BigDecimal("3"), BigDecimal.ZERO, 1, 0)))
        assertEquals("已知部分 约 ¥0.14 / 3 EUR", CnyDisplay.summary(mixed, fx))
        assertEquals(listOf("上游报告 1 次 · 3 EUR", "上游报告 1 次 · 0 USD · 约 ¥0",
            "本地估算 1 次 · 0.02 USD · 约 ¥0.14", "其中 1 次估算含假设", "费用未知 1 次 · 未计入金额"),
            CnyDisplay.sources(mixed, fx))
        val maximum = Money(BigDecimal("9".repeat(40)), "USD")
        val huge = empty.copy(requests = 2, costs = mapOf("USD" to CurrencySummary(maximum.amount, maximum.amount, 1, 1)))
        assertEquals("约 ¥${maximum.amount.multiply(BigDecimal("14")).toPlainString()}", CnyDisplay.summary(huge, fx))
    }
}
