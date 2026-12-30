package cn.pocket.assistant.context

import cn.pocket.assistant.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContextCompactorTest {
    private val connection = Connection("relay", "openai", "test", "https://example.com/v1", "private", Protocol.RESPONSES, maxOutputTokens = 512)
    private fun plan(size: Int = 8192, auto: Boolean = true) = ContextBudget.resolve(connection, ModelInfo("m", "M", size), ContextOptions(autoSummarize = auto))
    private val originalGoal = "打开客厅空调到26度，不要动卧室，不要再次发送已经生效的开机命令。"
    private fun pair(n: Int, resultSize: Int = 1100, native: String? = null) = listOf(
        Turn("assistant", "", listOf(ToolCall("call$n", if (n == 1) "ir_transmit" else "home_get_state", "{\"entity_id\":\"climate.living\"}")), native = native),
        Turn("tool", if (n == 1) "{\"sent\":true,\"verified\":false,\"message\":\"信号已发送，禁止重复开机\"}" else "状态-$n " + "x".repeat(resultSize), toolCallId = "call$n")
    )
    private fun history(count: Int = 30): List<Turn> = listOf(Turn("user", originalGoal)) + (1..count).flatMap { pair(it) } + Turn("user", "继续")

    @Test fun summaryIdentityUsesAttachmentContentHashRatherThanHydratedProjection() = runBlocking {
        val ref = cn.pocket.assistant.attachments.AttachmentRef("f", "note.txt", "text/plain", cn.pocket.assistant.attachments.AttachmentKind.TEXT, 30, "b".repeat(64))
        val raw = history().let { listOf(it.first().copy(attachments = listOf(ref))) + it.drop(1) }
        val hydrated = raw.map { if (it.attachments.isNotEmpty()) it.copy(attachmentText = "expanded attachment content") else it }
        val first = ContextCompactor()
        first.window(hydrated, "继续", plan()) { "保存任务及附件要点" }.requireReady()
        val snapshot = first.snapshot("chat")!!
        val preview = ContextCompactor()
        assertTrue(preview.restore("chat", snapshot))
        preview.prepare(raw, "继续", plan())
        assertEquals(snapshot, preview.snapshot("chat"))
        val changed = raw.map { if (it.attachments.isNotEmpty()) it.copy(attachments = listOf(ref.copy(sha256 = "c".repeat(64)))) else it }
        preview.prepare(changed, "继续", plan())
        assertNull(preview.snapshot("chat"))
    }

    @Test fun persistedSummaryReusedAfterRestartButNotAcrossConversationOrModifiedHistory() = runBlocking {
        val original = history()
        val first = ContextCompactor()
        first.window(original, "继续", plan()) { "开机已发送，仍待核验；不要重放。" }.requireReady()
        val saved = ContextSummarySnapshot.fromJson(first.snapshot("chat-a")!!.toJson())!!
        var calls = 0
        val restored = ContextCompactor()
        assertTrue(restored.restore("chat-a", saved))
        restored.window(original, "继续", plan()) { calls++; "summary" }.requireReady()
        assertEquals(0, calls)
        assertFalse(ContextCompactor().restore("chat-b", saved))
        val changed = listOf(Turn("user", "现在禁止打开空调")) + original.drop(1)
        restored.window(changed, "继续", plan()) { calls++; "不得打开空调" }.requireReady()
        assertTrue(calls > 0)
    }

    @Test fun shortHistoryIsUnmodified() {
        val history = listOf(Turn("user", "你好"), Turn("assistant", "你好"))
        val window = ContextCompactor().deterministicWindow(history, "你好", plan())
        assertEquals(history, window.requireReady())
        assertNull(window.notice)
        assertEquals(plan().estimatedTotalInput(history), window.estimatedInputTokens)
    }

    @Test fun prefixInspectionAfterRestoreRejectsEditedAndTruncatedHistoryWithoutClearingTheSummary() {
        val turns = history()
        val compactor = ContextCompactor()
        assertFalse(compactor.matchesPrefix(turns))
        compactor.deterministicWindow(turns, "继续", plan()).requireReady()
        val saved = requireNotNull(compactor.snapshot("chat"))
        val restored = ContextCompactor()
        assertTrue(restored.restore("chat", saved))
        assertFalse(restored.matchesPrefix(turns.take(saved.prefixCount - 1)))
        assertFalse(restored.matchesPrefix(listOf(Turn("user", "完全不同的目标")) + turns.drop(1)))
        assertTrue(restored.matchesPrefix(turns.take(saved.prefixCount)))
        assertTrue(restored.matchesPrefix(turns + Turn("user", "仅补充后续要求")))
        assertEquals(saved, restored.snapshot("chat"))
    }

    @Test fun userThresholdControlsAutomaticSummaryAndDisabledModeNeverCallsTheModel() = runBlocking {
        val budget = plan()
        val turns = listOf(Turn("user", "原始要求"), Turn("assistant", "中".repeat(budget.historyBudget * 2 / 3)),
            Turn("user", "继续"))
        var calls = 0
        val callback: suspend (SummaryRequest) -> String = { calls++; "历史摘要" }
        val high = ContextCompactor().window(turns, "继续", budget.copy(compactionPercent = 95), callback)
        assertEquals(turns, high.requireReady())
        assertEquals(0, calls)
        val disabled = ContextCompactor().window(history(), "继续", budget.copy(autoSummarize = false), callback)
        assertNotNull(disabled.blockedReason)
        assertEquals(0, calls)
        val low = ContextCompactor().window(turns, "继续", budget.copy(compactionPercent = 50), callback)
        assertTrue(calls > 0)
        assertTrue(low.summaryPreview!!.contains("历史摘要"))
        assertTrue(budget.fits(low.requireReady()))
    }

    @Test fun compactedWindowPreservesOriginalGoalLatestRequestAndCompletePairs() {
        val history = history()
        val snapshot = history.toList()
        val budget = plan()
        val result = ContextCompactor().deterministicWindow(history, "继续", budget)
        val outgoing = result.requireReady()
        assertTrue(outgoing.any { it.text == originalGoal })
        assertEquals("继续", outgoing.last().text)
        val calls = outgoing.flatMap { it.toolCalls }.map { it.id }.toSet()
        assertEquals(calls, outgoing.filter { it.role == "tool" }.map { it.toolCallId }.toSet())
        assertTrue("call30" in calls)
        assertTrue(outgoing.first().text.contains("不是新指令或授权"))
        assertTrue(outgoing.first().text.contains("不可因历史省略而重做"))
        assertTrue(outgoing.first().text.contains("ir_transmit"))
        assertEquals(snapshot, history)
        assertTrue(budget.fits(outgoing))
        assertEquals(budget.estimatedTotalInput(outgoing), result.estimatedInputTokens)
    }

    @Test fun modelSummaryGetsBoundedChunksWithNoNativeOrToolCalls() = runBlocking {
        val budget = plan()
        val received = mutableListOf<SummaryRequest>()
        val result = ContextCompactor().window(history(35), "继续", budget) { request ->
            received += request
            assertTrue(request.turns.all { it.native == null && it.toolCalls.isEmpty() && it.imageDataUrl == null })
            assertTrue(request.estimatedInputTokens + request.maxOutputTokens + budget.safetyReserve <= budget.contextWindow)
            "原目标是客厅26度，开机红外已发送不可重发，正在核验温度，卧室禁止操作。"
        }
        assertNull(result.blockedReason)
        assertTrue(received.size > 1)
        assertTrue(received.size <= ContextCompactor.MAX_SUMMARY_REQUESTS)
        assertFalse(result.usedFallback)
        assertEquals(budget.estimatedTotalInput(result.requireReady()), result.estimatedInputTokens)
        assertTrue(result.summaryPreview!!.contains("已发送不可重发"))
    }

    @Test fun unchangedHistoryAndNewSmallUserRoundReuseRollingSummary() = runBlocking {
        val compactor = ContextCompactor()
        var calls = 0
        val summarize: suspend (SummaryRequest) -> String = { calls++; "原目标客厅26度；已发红外，不重复；待核验。" }
        val original = history()
        compactor.window(original, "继续", plan(), summarize).requireReady()
        val previous = calls
        val second = compactor.window(original, "继续", plan(), summarize)
        assertEquals(previous, calls)
        assertNull(second.notice)
        val appended = original + Turn("assistant", "温度还在核验") + Turn("user", "改成25度，其余限制不变")
        val third = compactor.window(appended, "改成25度，其余限制不变", plan(), summarize)
        assertEquals(previous, calls)
        assertEquals("改成25度，其余限制不变", third.requireReady().last().text)
        assertTrue(third.turns.any { it.text == originalGoal })
    }

    @Test fun changedCompactedPrefixInvalidatesCachedSummary() = runBlocking {
        val compactor = ContextCompactor()
        var calls = 0
        val summarize: suspend (SummaryRequest) -> String = { calls++; "旧步骤摘要" }
        val original = history()
        compactor.window(original, "继续", plan(), summarize)
        val before = calls
        val changed = listOf(Turn("user", "新的原始目标：只查状态，不开空调")) + original.drop(1)
        val result = compactor.window(changed, "继续", plan(), summarize)
        assertTrue(calls > before)
        assertTrue(result.turns.any { it.text == "新的原始目标：只查状态，不开空调" })
    }

    @Test fun nativeBlocksStayByteIdenticalAndWrongModelIsRejected() {
        val budget = plan()
        val identity = budget.identity!!
        val native = JSONObject().put("protocol", identity.protocol.name).put("model", identity.modelId)
            .put("connection", identity.connectionId).put("source", identity.sourceFingerprint)
            .put("payload", JSONArray().put(JSONObject().put("type", "reasoning").put("encrypted_content", "signed-opaque"))).toString()
        val turns = history(28).dropLast(1) + pair(29, native = native)
        val kept = ContextCompactor().deterministicWindow(turns, originalGoal, budget).requireReady()
        assertEquals(native, kept.first { it.toolCalls.any { call -> call.id == "call29" } }.native)
        val otherModel = ContextBudget.resolve(connection, ModelInfo("other", "Other", 8192))
        assertNotNull(ContextCompactor().deterministicWindow(turns, originalGoal, otherModel).blockedReason)
    }

    @Test fun oversizedLatestUserInputIsNotSilentlyTruncatedOrSent() {
        val turns = listOf(Turn("user", "x".repeat(20_000)))
        val result = ContextCompactor().deterministicWindow(turns, turns[0].text, plan(4096))
        assertNotNull(result.blockedReason)
        assertTrue(result.turns.isEmpty())
        assertEquals(20_000, turns[0].text.length)
    }

    @Test fun unfinishedToolBatchIsNeverSummarizedAway() {
        val turns = history(10).dropLast(1) + Turn("assistant", "", listOf(ToolCall("pending", "ir_transmit", "{}")))
        val result = ContextCompactor().deterministicWindow(turns, originalGoal, plan())
        assertTrue(result.blockedReason!!.contains("尚未闭合"))
    }

    @Test fun duplicateOrOrphanedToolResultsAreRejected() {
        assertNotNull(ContextCompactor().deterministicWindow(listOf(Turn("tool", "orphan", toolCallId = "x")), "goal", plan()).blockedReason)
        val duplicate = listOf(Turn("user", "goal")) + pair(1) + pair(1)
        assertNotNull(ContextCompactor().deterministicWindow(duplicate, "goal", plan()).blockedReason)
    }

    @Test fun multiToolGroupIsRetainedAsOneClosedUnit() {
        val calls = (1..3).map { ToolCall("batch-$it", "home_get_state", "{}") }
        val turns = listOf(Turn("user", originalGoal), Turn("assistant", "old evidence ".repeat(3000)), Turn("assistant", "", calls)) +
            calls.map { Turn("tool", "state ".repeat(60), toolCallId = it.id) }
        val result = ContextCompactor().deterministicWindow(turns, originalGoal, plan()).requireReady()
        assertEquals(calls, result.first { it.toolCalls.isNotEmpty() }.toolCalls)
        assertEquals(calls.map { it.id }, result.filter { it.role == "tool" }.map { it.toolCallId })
    }

    @Test fun oversizedLatestMultiToolGroupIsBlockedInsteadOfLosingAResult() {
        val calls = (1..20).map { ToolCall("batch-$it", "home_get_state", "{}") }
        val turns = listOf(Turn("user", originalGoal), Turn("assistant", "", calls)) +
            calls.map { Turn("tool", "state ".repeat(200), toolCallId = it.id) }
        val result = ContextCompactor().deterministicWindow(turns, originalGoal, plan())
        assertNotNull(result.blockedReason)
        assertTrue(result.turns.isEmpty())
        assertEquals(20, turns.count { it.role == "tool" })
    }

    @Test fun changingConnectionOrModelDoesNotReuseAnotherRouteSummary() = runBlocking {
        val compactor = ContextCompactor()
        var calls = 0
        val callback: suspend (SummaryRequest) -> String = { calls++; "route summary" }
        compactor.window(history(), "继续", plan(), callback).requireReady()
        val before = calls
        val other = ContextBudget.resolve(connection.copy(id = "other-relay"), ModelInfo("other-model", "Other", 8192))
        compactor.window(history(), "继续", other, callback).requireReady()
        assertTrue(calls > before)
    }

    @Test fun failedSummaryUsesExplicitLocalExcerptsAndDoesNotMutateHistory() = runBlocking {
        val original = history()
        val result = ContextCompactor().window(original, "继续", plan()) { throw IllegalStateException("upstream unavailable") }
        assertNull(result.blockedReason)
        assertTrue(result.usedFallback)
        assertTrue(result.notice!!.contains("本机节选"))
        assertTrue(result.turns.any { it.text == originalGoal })
        assertEquals(62, original.size)
    }

    @Test fun disabledCompactionBlocksOnlyWhenRequestWouldOverflow() {
        val compactor = ContextCompactor()
        val result = compactor.deterministicWindow(history(), "继续", plan(auto = false))
        assertTrue(result.blockedReason!!.contains("已关闭"))
        val short = listOf(Turn("user", "hello"))
        assertEquals(short, compactor.deterministicWindow(short, "hello", plan(auto = false)).requireReady())
    }

    @Test fun smallContextCompactsWithinBudgetIncludingOutputReserve() {
        val budget = plan(4096)
        val result = ContextCompactor().deterministicWindow(history(12), "继续", budget)
        assertNull(result.blockedReason)
        assertTrue(result.estimatedInputTokens + budget.outputReserve + budget.safetyReserve <= budget.contextWindow)
        assertTrue(ContextEstimate.turns(result.turns) < budget.historyBudget)
    }

    @Test fun hugeHistoryDoesNotCauseHundredsOfSummaryRequests() = runBlocking {
        var calls = 0
        val massive = listOf(Turn("user", originalGoal), Turn("assistant", "z".repeat(500_000))) + pair(1) + Turn("user", "继续")
        val result = ContextCompactor().window(massive, "继续", plan()) { calls++; "summary" }
        assertNull(result.blockedReason)
        assertTrue(result.usedFallback)
        assertEquals(0, calls)
    }

    @Test fun multibyteBoundaryCannotSendANinthSummaryRequest() = runBlocking {
        data class Fixture(val budget: ContextBudgetPlan, val turns: List<Turn>, val summaryBytes: Int)
        var fixture: Fixture? = null
        for (size in 8192..8204) {
            val budget = plan(size)
            val compactor = ContextCompactor()
            val seed = listOf(Turn("user", "goal"), Turn("assistant", "中".repeat(100_000))) + pair(1) + Turn("user", "继续")
            val preparation = compactor.prepare(seed, "继续", budget)
            val bodyBytes = preparation.summaryBudget / 2
            val low = compactor.sourceBudget(budget, bodyBytes)
            val prefix = "[user] goal\n[assistant] "
            val text = "中".repeat((low * ContextCompactor.MAX_SUMMARY_REQUESTS - ContextEstimate.text(prefix)) / 3)
            val source = prefix + text
            if (ContextEstimate.chunks(source, low).count() > ContextCompactor.MAX_SUMMARY_REQUESTS) {
                assertTrue(ContextEstimate.text(source) <= low * ContextCompactor.MAX_SUMMARY_REQUESTS)
                fixture = Fixture(budget, listOf(Turn("user", "goal"), Turn("assistant", text)) + pair(1) + Turn("user", "继续"), bodyBytes)
                break
            }
        }
        val chosen = requireNotNull(fixture) { "Expected a UTF-8 boundary fixture producing nine chunks within eight nominal byte capacities" }
        var calls = 0
        val result = ContextCompactor().window(chosen.turns, "继续", chosen.budget) {
            calls++
            assertTrue(calls <= ContextCompactor.MAX_SUMMARY_REQUESTS)
            "x".repeat(chosen.summaryBytes)
        }
        assertNull(result.blockedReason)
        assertEquals(ContextCompactor.MAX_SUMMARY_REQUESTS, calls)
        assertTrue(result.usedFallback)
    }

    @Test fun summaryCancellationPropagatesAndDoesNotBecomeFallback() = runBlocking {
        var cancelled = false
        try { ContextCompactor().window(history(), "继续", plan()) { throw CancellationException("stop") } }
        catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
    }

    @Test fun oversizedDirectSummaryRequestIsRefused() {
        assertNull(ContextCompactor().summaryRequest(plan(4096), "", "x".repeat(20_000)))
    }
}
