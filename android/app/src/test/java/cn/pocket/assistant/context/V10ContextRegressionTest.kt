package cn.pocket.assistant.context

import cn.pocket.assistant.StateJson
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.SavedConnection
import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentRef
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelContextLimits
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class V10ContextRegressionTest {
    private fun connection(output: Int = 4096) = Connection("v10-relay", "v10-provider", "离线模型", "https://invalid.example/v1", "", Protocol.RESPONSES, maxOutputTokens = output)

    @Test fun inputOnlyDeclarationIsNotMislabelledTotalOrSubtractedTwiceAfterMigration() {
        val row = """{"max_input_tokens":32768,"max_output_tokens":8192}"""
        val limits = ModelContextLimits.read(JSONObject(row))
        assertNull(limits.total)
        assertEquals(32768, limits.input)
        // Old builds copied the input limit into contextWindow; production migration must repair it.
        val legacy = ModelInfo("fixture", "Fixture", contextWindow = 32768, metadata = row)
        assertNull(ModelContextLimits.stored(legacy).total)
        val plan = ContextBudget.resolve(connection(), legacy)
        assertEquals(32768 + 4096, plan.contextWindow)
        assertEquals(32768, plan.inputLimit)
        assertEquals(4096, plan.outputReserve)
        assertEquals(32768 - plan.safetyReserve, plan.inputBudget)
        assertEquals(ContextLimitSource.UPSTREAM_INPUT, plan.limitSource)
    }

    @Test fun totalInputAndOutputDeclarationsStayIndependentAndUserCanLowerTotal() {
        val model = ModelInfo("fixture", "Fixture", 128000, inputTokenLimit = 100000, outputTokenLimit = 8000)
        val original = ContextBudget.resolve(connection(16000), model)
        assertEquals(8000, original.outputReserve)
        assertEquals(100000 - original.safetyReserve, original.inputBudget)
        val lowered = ContextBudget.resolve(connection(16000), model, ContextOptions(40000, true, 70))
        assertEquals(40000, lowered.contextWindow)
        assertEquals(40000 - 8000 - lowered.safetyReserve, lowered.inputBudget)
        assertEquals(70, lowered.compactionPercent)
        assertEquals(ContextLimitSource.MANUAL, lowered.limitSource)
        assertEquals(128000, ContextBudget.resolve(connection(), model, ContextOptions(1_000_000)).contextWindow)
    }

    @Test fun partialMetadataDoesNotEraseTheStoredTotalOrLoosenOtherLimits() {
        val model = ModelInfo("fixture", "Fixture", 8_192, metadata = """{"max_input_tokens":9000,"outputTokenLimit":512}""",
            inputTokenLimit = 10_000, outputTokenLimit = 4_096)
        assertEquals(ModelContextLimits(8_192, 9_000, 512), ModelContextLimits.stored(model))
        assertEquals(8_192, ContextBudget.resolve(connection(), model).contextWindow)
        val equalButIndependent = model.copy(contextWindow = 9_000, inputTokenLimit = 9_000)
        assertEquals(9_000, ModelContextLimits.stored(equalButIndependent).total)
    }

    @Test fun conflictingAliasesUseTheSmallestDeclaredPositiveInteger() {
        val row = JSONObject("""{"context_window":65536,"context_length":"32768","inputTokenLimit":-1,
            "capabilities":{"input_token_limit":30000},"metadata":{"maxOutputTokens":1024},
            "max_output_tokens":4096,"max_tokens":64}""")
        assertEquals(ModelContextLimits(32768, 30000, 1024), ModelContextLimits.read(row))
        val malformed = JSONObject("""{"context_window":4294967297,"max_input_tokens":128.5,"max_tokens":4096}""")
        assertEquals(ModelContextLimits(null, null, null), ModelContextLimits.read(malformed))
    }

    @Test fun conversationOptionsRetainTheThresholdWhenReadBackAndOldRecordsUseTheDefault() {
        val saved = ConversationModelOptions(ContextOptions(12_000, false, 61), effort = "medium")
        assertEquals(saved, ConversationModelOptions.fromJson(saved.toJson()))
        assertEquals(82, ConversationModelOptions.fromJson(JSONObject("""{"window":12000}""")).context.compactionPercent)
    }

    @Test fun persistedModelRoundtripDoesNotLoseInputOutputOrRefreshTime() {
        val model = ModelInfo("fixture", "Fixture", 128000, metadata = """{"context_window":128000,"inputTokenLimit":100000,"outputTokenLimit":8000}""",
            inputTokenLimit = 100000, outputTokenLimit = 8000, capabilitiesFetchedAtMillis = 1794000000000L)
        val saved = StateJson.decode(StateJson.encode(StoredState(connections = listOf(SavedConnection(connection(), listOf(model), model.id)))))
        assertEquals(model, saved.connections.single().models.single())
        assertEquals(ModelContextLimits(128000, 100000, 8000), ModelContextLimits.stored(saved.connections.single().models.single()))
    }

    @Test fun summariesCannotMoveAcrossChatsEvenWhenModelSettingsAreShared() {
        val plan = ContextBudget.resolve(connection(512), ModelInfo("fixture", "Fixture", 8192), ContextOptions(8192, true, 65))
        val history = listOf(Turn("user", "A 的独立任务")) + (1..20).flatMap { i ->
            listOf(Turn("assistant", "仅属于 A 的第 $i 段 " + "a".repeat(700)), Turn("user", "继续 A $i"))
        }
        val a = ContextCompactor()
        assertNull(a.deterministicWindow(history, "继续 A", plan).blockedReason)
        val snapshot = requireNotNull(a.snapshot("chat-a"))
        val b = ContextCompactor()
        assertFalse(b.restore("chat-b", snapshot))
        val bHistory = listOf(Turn("user", "B 的新任务"))
        assertEquals(bHistory, b.deterministicWindow(bHistory, "B 的新任务", plan).requireReady())
        assertNull(b.snapshot("chat-b"))
        assertTrue(ContextCompactor().restore("chat-a", snapshot))
    }

    @Test fun pendingDraftAndAttachmentReserveIncreasePreviewWithoutInventingBilledTokens() {
        val blank = Turn("user", "")
        val draft = blank.copy(text = "预算预览".repeat(100))
        val image = AttachmentRef("00000000-0000-4000-8000-000000000001", "preview.png", "image/png", AttachmentKind.IMAGE,
            100, "0".repeat(64), 16, 16)
        val pending = draft.copy(attachments = listOf(image))
        assertTrue(ContextEstimate.turn(draft) > ContextEstimate.turn(blank))
        assertTrue(ContextEstimate.turn(pending) - ContextEstimate.turn(draft) >= ContextEstimate.IMAGE_RESERVE)
        // Base64 size is never counted as text tokens.
        val hydrated = pending.copy(attachmentText = "[图片附件]", attachmentImageDataUrls = listOf("data:image/png;base64," + "a".repeat(200000)))
        assertTrue(ContextEstimate.turn(hydrated) < 20000)
    }
}
