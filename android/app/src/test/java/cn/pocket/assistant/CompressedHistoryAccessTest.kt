package cn.pocket.assistant

import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentRef
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextCompactor
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.Turn
import org.junit.Assert.*
import org.junit.Test

class CompressedHistoryAccessTest {
    private val key = "chat-a"
    private val connection = Connection("relay", "fixture", "中转", "https://invalid.example/v1", "fixture-key",
        Protocol.RESPONSES, maxOutputTokens = 512)
    private val model = ModelInfo("fixture", "文本模型", 8192, """{"supports_vision":false}""")
    private val route = ConversationRoute(connection.id, model.id, false)
    private val plain = listOf(Turn("user", "旧要求"), Turn("assistant", "x".repeat(8_000)), Turn("user", "新要求"))

    private fun compressed(turns: List<Turn> = plain, boundary: Int = 0): StoredState {
        val compactor = ContextCompactor()
        val projected = ConversationReplay.forRequest(turns, boundary, allowImageAttachments = false)
        compactor.deterministicWindow(projected, "新要求", ContextBudget.resolve(connection, model)).requireReady()
        val snapshot = requireNotNull(compactor.snapshot(key))
        return StoredState(connections = listOf(SavedConnection(connection, listOf(model), model.id)),
            selectedConnection = connection.id, selectedModel = model.id, activeConversationKey = key,
            sessions = mapOf(key to turns), conversationRoutes = mapOf(key to route),
            conversationContextStarts = mapOf(key to boundary), conversationSummaries = mapOf(key to snapshot))
    }

    @Test fun restartKeepsOnlyTheVerifiedPrefixAndAcceptsLaterChatMessages() {
        val state = StateJson.decode(StateJson.encode(compressed()))
        val history = requireNotNull(verifiedCompressedHistory(state))
        assertEquals(2, history.requestCount)
        assertEquals(2, history.sourceCount)
        assertEquals(plain.take(2).map { it.text }, history.originals.map { it.text })
        assertEquals(state.conversationSummaries.getValue(key).summary, history.summary)
        val appended = state.copy(sessions = mapOf(key to plain + Turn("assistant", "新消息")))
        assertEquals(history, verifiedCompressedHistory(appended))
    }

    @Test fun mismatchedChatModelCredentialsAndRewrittenPrefixAreRejected() {
        val state = compressed()
        val snapshot = state.conversationSummaries.getValue(key)
        assertNull(verifiedCompressedHistory(state.copy(conversationSummaries =
            mapOf(key to snapshot.copy(conversationId = "chat-b")))))
        val other = model.copy(id = "other")
        assertNull(verifiedCompressedHistory(state.copy(selectedModel = other.id,
            conversationRoutes = mapOf(key to route.copy(modelId = other.id)),
            connections = listOf(SavedConnection(connection, listOf(other), other.id)))))
        assertNull(verifiedCompressedHistory(state.copy(connections =
            listOf(SavedConnection(connection.copy(apiKey = "changed"), listOf(model), model.id)))))
        assertNull(verifiedCompressedHistory(state.copy(sessions =
            mapOf(key to (listOf(Turn("user", "篡改过的旧要求")) + plain.drop(1))))))
        assertNull(verifiedCompressedHistory(state.copy(conversationContextStarts = mapOf(key to 9_999))))
        assertNull(verifiedCompressedHistory(state.copy(sessions = mapOf(key to plain.take(1)))))
    }

    @Test fun switchedModelUsesCanonicalIndicesAndNeverRendersToolPayloadsFramesOrNotes() {
        val image = AttachmentRef("10000000-0000-0000-0000-000000000001", "hidden-name.png", "image/png",
            AttachmentKind.IMAGE, 8, "0".repeat(64), 1, 1)
        val frame = Turn("user", "hidden-frame", imageDataUrl = "data:image/png;base64,AA==")
        val turns = listOf(frame, frame, Turn("user", "看这张图", attachments = listOf(image)),
            Turn("assistant", "hidden-tool-status", listOf(ToolCall("old", "write", """{"arg":"hidden-argument"}""")),
                native = "hidden-native"),
            Turn("tool", "hidden-receipt", toolCallId = "old"), Turn("user", "hidden-note", internalNote = true),
            Turn("assistant", "可见答复"), Turn("assistant", "x".repeat(8_000)), Turn("user", "新要求"))
        val state = compressed(turns, turns.lastIndex)
        val snapshot = state.conversationSummaries.getValue(key).copy(summary = "hidden-argument and hidden-note")
        val result = requireNotNull(verifiedCompressedHistory(state.copy(conversationSummaries = mapOf(key to snapshot))))
        assertEquals(7, result.requestCount)
        assertEquals(6, result.sourceCount)
        assertEquals(listOf(2, 6, 7), result.originals.map { it.sourceIndex })
        assertEquals("看这张图", result.originals.first().text)
        assertEquals(1, result.originals.first().attachmentCount)
        assertNull(result.summary)
        assertFalse(result.toString().contains("hidden-"))
        assertFalse(result.toString().contains("当前模型明确不支持图片"))
        assertFalse(result.toString().contains("新要求"))
    }

    @Test fun longOriginalBlocksRoundTripWithoutBreakingEmojiAtTheBoundary() {
        val text = "字".repeat(1535) + "🐱" + "a".repeat(1534) + "🐱" + "原文结尾"
        val reading = HistoryReading("原文", text)
        val blocks = (0 until reading.blockCount).map { reading.block(it) }
        assertTrue(blocks.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        assertEquals(text, blocks.joinToString(""))
    }
}
