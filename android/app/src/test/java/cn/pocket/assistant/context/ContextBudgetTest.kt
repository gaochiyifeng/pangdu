package cn.pocket.assistant.context

import cn.pocket.assistant.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContextBudgetTest {
    private fun connection(output: Int = 1024) = Connection("relay", "openai", "test", "https://example.com/v1", "private", Protocol.RESPONSES, maxOutputTokens = output)

    @Test fun largerManualBudgetCannotExceedUpstreamAndMissingMetadataUsesManual() {
        val upstream = ContextBudget.resolve(connection(), ModelInfo("m", "M", 8192), ContextOptions(32000))
        assertEquals(8192, upstream.contextWindow)
        assertEquals(ContextLimitSource.UPSTREAM, upstream.limitSource)
        val manual = ContextBudget.resolve(connection(), ModelInfo("m", "M"), ContextOptions(24000))
        assertEquals(24000, manual.contextWindow)
        assertEquals(ContextLimitSource.MANUAL, manual.limitSource)
    }

    @Test fun userMayChooseSmallerBudgetEvenWithKnownUpstreamWindow() {
        val capped = ContextBudget.resolve(connection(), ModelInfo("m", "M", 128000), ContextOptions(8192))
        assertEquals(8192, capped.contextWindow)
        assertEquals(ContextLimitSource.MANUAL, capped.limitSource)
        assertEquals(819, capped.safetyReserve)
        assertEquals(capped.contextWindow, capped.historyBudget + capped.fixedInputReserve + capped.outputReserve + capped.safetyReserve)
        assertTrue(capped.compactionThreshold < capped.historyBudget)
        assertTrue(capped.targetHistorySize < capped.compactionThreshold)
        assertEquals(ContextLimitSource.UPSTREAM, ContextBudget.resolve(connection(), ModelInfo("m", "M", 8192), ContextOptions(8192)).limitSource)
    }

    @Test fun unknownModelsUseLabeledEstimateNotInventedMetadata() {
        val model = ModelInfo("unknown", "未知")
        val plan = ContextBudget.resolve(connection(), model)
        assertEquals(ContextBudget.DEFAULT_CONTEXT_WINDOW, plan.contextWindow)
        assertEquals(ContextLimitSource.ESTIMATED, plan.limitSource)
        assertNull(model.contextWindow)
    }

    @Test fun inheritedBudgetsRespectDeclaredLimitsAndAllowUserTuningWhenUndeclared() {
        val inherited = ContextOptions(200_000, true, 65)
        val unknown = ContextBudget.resolve(connection(), ModelInfo("m", "M"), inherited)
        assertEquals(200_000, unknown.contextWindow)
        assertEquals(ContextLimitSource.MANUAL, unknown.limitSource)
        val refreshed = ContextBudget.resolve(connection(), ModelInfo("m", "M", inputTokenLimit = 8_192,
            outputTokenLimit = 512), inherited)
        assertEquals(8_192 + 512, refreshed.contextWindow)
        assertEquals(ContextLimitSource.UPSTREAM_INPUT, refreshed.limitSource)
        assertEquals(65, refreshed.compactionPercent)
        assertEquals(8_192, refreshed.inputBudget + refreshed.safetyReserve)
    }

    @Test fun loweringATotalAboveTheIndependentInputLimitCannotIncreaseAvailableHistory() {
        val model = ModelInfo("m", "M", 128_000, inputTokenLimit = 100_000, outputTokenLimit = 8_000)
        val plans = listOf(null, 120_000, 110_000, 108_000, 105_000, 64_000, 10_000).map {
            ContextBudget.resolve(connection(16_000), model, ContextOptions(it), systemPrompt = "固定系统提示")
        }
        plans.zipWithNext().forEach { (larger, smaller) ->
            assertTrue(smaller.inputBudget <= larger.inputBudget)
            assertTrue(smaller.historyBudget <= larger.historyBudget)
        }
        plans.forEach {
            assertTrue(it.inputBudget + it.safetyReserve <= 100_000)
            assertTrue(it.inputBudget + it.safetyReserve + it.outputReserve <= it.contextWindow)
        }
    }

    @Test fun extremeOutputReserveDoesNotWrapAnAlreadyBlockedWindowIntoPositiveInput() {
        val plan = ContextBudget.resolve(connection(Int.MAX_VALUE), ModelInfo("m", "M", 1))
        assertEquals(0, plan.inputBudget)
        assertEquals(0, plan.historyBudget)
        assertNotNull(plan.blockedReason)
    }

    @Test fun unknownBudgetSupportsProductionSizedPromptToolsAndOneScreenshot() {
        val tools = (0 until 20).map { ToolSpec("tool$it", "x".repeat(400), JSONObject("""{"type":"object"}""")) }
        val budget = ContextBudget.resolve(connection(4096), ModelInfo("unknown", "Unknown"),
            systemPrompt = "s".repeat(2600), tools = tools)
        assertTrue(budget.systemReserve in 500..1500)
        assertEquals(ContextBudget.DEFAULT_CONTEXT_WINDOW, budget.contextWindow)
        assertEquals(ContextLimitSource.ESTIMATED, budget.limitSource)
        val input = listOf(Turn("user", "请检查当前应用界面"), Turn("user", "已授权窗口截图", imageDataUrl = "data:image/png;base64,abcd"))
        assertNull(budget.blockedReason)
        assertTrue(budget.fits(input))
        assertEquals(input, ContextCompactor().deterministicWindow(input, "请检查当前应用界面", budget).requireReady())
    }

    @Test fun smallDeclaredOrManualWindowsNeverInheritTheLargerUnknownDefault() {
        for (window in listOf(4096, 8192)) {
            val upstream = ContextBudget.resolve(connection(), ModelInfo("m", "M", window), ContextOptions(32768))
            assertEquals(window, upstream.contextWindow)
            assertEquals(ContextLimitSource.UPSTREAM, upstream.limitSource)
            val manual = ContextBudget.resolve(connection(), ModelInfo("m", "M"), ContextOptions(window))
            assertEquals(window, manual.contextWindow)
            assertEquals(ContextLimitSource.MANUAL, manual.limitSource)
        }
    }

    @Test fun systemToolsOutputAndMarginReduceAvailableHistory() {
        val tools = listOf(ToolSpec("test", "description", JSONObject("""{"type":"object"}""")))
        val plan = ContextBudget.resolve(connection(), ModelInfo("m", "M", 8192), systemPrompt = "系统约束", tools = tools)
        assertTrue(plan.systemReserve > 0)
        assertTrue(plan.toolsReserve > 0)
        assertEquals(8192, plan.historyBudget + plan.fixedInputReserve + plan.outputReserve + plan.safetyReserve)
        assertTrue(plan.safetyReserve >= 256)
    }

    @Test fun outputCannotConsumeTheEntireSmallModelWindow() {
        val plan = ContextBudget.resolve(connection(4096), ModelInfo("m", "M", 2048))
        assertNotNull(plan.blockedReason)
        assertEquals(0, plan.historyBudget)
    }

    @Test fun excessiveToolSchemasFailBeforeNetworkRequest() {
        val tools = (1..80).map { ToolSpec("tool$it", "d".repeat(500), JSONObject("""{"type":"object"}""")) }
        val plan = ContextBudget.resolve(connection(512), ModelInfo("m", "M", 4096), tools = tools)
        assertNotNull(plan.blockedReason)
    }

    @Test fun imageBudgetIsIndependentOfBase64TextLength() {
        val short = Turn("user", "查看截图", imageDataUrl = "data:image/png;base64,abcd")
        val large = short.copy(imageDataUrl = "data:image/png;base64," + "a".repeat(1_000_000))
        assertEquals(ContextEstimate.turn(short), ContextEstimate.turn(large))
        assertTrue(ContextEstimate.turn(large) < 16_384)
        assertEquals(ContextEstimate.IMAGE_RESERVE, ContextEstimate.turn(short) - ContextEstimate.turn(short.copy(imageDataUrl = null)))
    }

    @Test fun multilingualEstimatesAreConservativeBytesNotCharactersDividedByFour() {
        assertEquals(3, ContextEstimate.text("中"))
        assertEquals(4, ContextEstimate.text("🐱"))
        assertEquals(3, ContextEstimate.text("abc"))
        val source = "开空调🐱".repeat(100)
        val chunks = ContextEstimate.chunks(source, 31).toList()
        assertEquals(source, chunks.joinToString(""))
        assertTrue(chunks.all { ContextEstimate.text(it) <= 31 && !it.contains('\uFFFD') })
        assertTrue(ContextEstimate.text(ContextEstimate.excerpt(source, 80)) <= 80)
    }
}
