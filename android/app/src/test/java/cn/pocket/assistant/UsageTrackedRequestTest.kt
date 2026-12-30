package cn.pocket.assistant

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.RelayException
import cn.pocket.assistant.core.Reply
import cn.pocket.assistant.usage.ApiUsage
import cn.pocket.assistant.usage.PriceRule
import cn.pocket.assistant.usage.UsageLedger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal

class UsageTrackedRequestTest {
    @get:Rule val folder = TemporaryFolder()
    private val connection = Connection("test", "openai", "测试连接", "https://example.invalid/v1", "test-secret", Protocol.RESPONSES)
    private val usage = ApiUsage(inputTokens = 1000, outputTokens = 200, totalTokens = 1200)
    private fun ledger() = UsageLedger(File(folder.newFolder(), "usage.json"))

    @Test fun attributesRequestToConversationAndTaskWithMeasuredDuration() = runTest {
        val ledger = ledger()
        UsageTrackedRequest(ledger).complete(connection, "model", "chat", conversationId = "conversation-7", taskId = "task-8") { Reply("OK", usage = usage) }
        val entry = ledger.state.value.entries.single()
        assertEquals("conversation-7", entry.ticket.conversationId)
        assertEquals("task-8", entry.ticket.taskId)
        assertNotNull(entry.elapsedMillis)
        assertTrue(entry.elapsedMillis!! >= 0)
    }

    @Test fun recordsEveryLoopRoundAndModelTestWithPriceAtRequestStart() = runTest {
        val ledger = ledger()
        ledger.setPrice(PriceRule("test", currency = "USD", inputPerMillion = BigDecimal.ONE, outputPerMillion = BigDecimal("2")))
        val tracker = UsageTrackedRequest(ledger)
        tracker.complete(connection, "model", "api_test") { Reply("OK", usage = usage) }
        repeat(3) { tracker.complete(connection, "model", "chat") { Reply("result", usage = usage) } }
        tracker.complete(connection, "model", "chat") {
            ledger.setPrice(PriceRule("test", currency = "USD", inputPerMillion = BigDecimal("10"), outputPerMillion = BigDecimal("20")))
            Reply("last", usage = usage)
        }
        val entries = ledger.state.value.entries
        assertEquals(5, entries.size)
        assertEquals("api_test", entries.first().ticket.purpose)
        assertEquals(5, entries.map { it.ticket.id }.distinct().size)
        assertEquals(0, entries.last().cost.money!!.amount.compareTo(BigDecimal("0.0014")))
    }

    @Test fun cancellingARequestPersistsUnknownInsteadOfZero() = runTest {
        val ledger = ledger()
        val started = CompletableDeferred<Unit>()
        val job = launch {
            UsageTrackedRequest(ledger).complete(connection, "model", "chat") {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        val entry = ledger.state.value.entries.single()
        assertEquals("cancelled_or_timeout", entry.outcome)
        assertNull(entry.usage.totalTokens)
        assertNull(entry.cost.money)
    }

    @Test fun rejectedResponsePreservesReturnedUsageAndOriginalError() = runTest {
        val ledger = ledger()
        val failure = RelayException("response truncated", usage = usage)
        try {
            UsageTrackedRequest(ledger).complete(connection, "model", "chat") { throw failure }
            fail("must preserve failure")
        } catch (e: RelayException) { assertSame(failure, e) }
        val entry = ledger.state.value.entries.single()
        assertEquals(1200L, entry.usage.totalTokens)
        assertEquals("response_rejected", entry.outcome)
    }

    @Test fun networkErrorDoesNotInventFreeTokensOrLeakErrorContents() = runTest {
        val ledger = ledger()
        try {
            UsageTrackedRequest(ledger).complete(connection, "model", "chat") { error("test-secret") }
            fail("must preserve failure")
        } catch (_: IllegalStateException) { }
        val entry = ledger.state.value.entries.single()
        assertFalse(entry.outcome.contains("test-secret"))
        assertNull(entry.usage.totalTokens)
        assertEquals("unknown", entry.cost.kind)
    }

    @Test fun providerEchoedCredentialsDoNotEnterUsageLedger() = runTest {
        val ledger = ledger()
        UsageTrackedRequest(ledger).complete(connection, "model", "chat") {
            Reply("ok", usage = usage.copy(responseId = "test-secret", reportedModel = "model-test-secret"))
        }
        val saved = ledger.state.value.entries.single().usage
        assertFalse(saved.responseId.orEmpty().contains("test-secret"))
        assertFalse(saved.reportedModel.orEmpty().contains("test-secret"))
    }
}
