package cn.pocket.assistant

import cn.pocket.assistant.core.*
import cn.pocket.assistant.attachments.*
import org.junit.Assert.*
import org.junit.Test

class ConversationReplayTest {
    private val old = listOf(
        Turn("user", "帮我开空调"),
        Turn("assistant", "正在处理", listOf(ToolCall("old-call", "ir_transmit", "{\"command_id\":\"cool\"}")), native = "private-old-provider-signature"),
        Turn("tool", "{\"code\":\"SIGNAL_SENT\",\"physical_confirmed\":false}", toolCallId = "old-call"),
        Turn("assistant", "已发送红外信号", native = "private-final-signature")
    )
    @Test fun allFourProtocolsReceivePortableHistoryWithoutOldProviderSignaturesOrExecutableCalls() {
        val canonical = old + Turn("user", "现在改成26度")
        val portable = ConversationReplay.forRequest(canonical, old.size)
        assertTrue(portable.all { it.native == null && it.toolCalls.isEmpty() && it.role != "tool" })
        assertTrue(portable.any { it.text.contains("SIGNAL_SENT") && it.text.contains("先核验当前状态") })
        for (protocol in Protocol.entries) {
            val connection = Connection("next", "test", "Next", "https://example.test/v1", "test-key", protocol)
            val request = ProtocolCodec.request(connection, "next-model", portable, emptyList(), "auto").toString()
            assertFalse(request.contains("private-old-provider-signature"))
            assertFalse(request.contains("private-final-signature"))
            assertTrue(request.contains("帮我开空调"))
            assertTrue(request.contains("SIGNAL_SENT"))
            assertTrue(request.contains("现在改成26度"))
        }
        assertEquals("private-old-provider-signature", canonical[1].native)
        assertEquals("old-call", canonical[1].toolCalls.single().id)
    }
    @Test fun liveProviderToolPairsRemainIntactAfterTheSwitchBoundary() {
        val live = listOf(Turn("user", "继续"), Turn("assistant", "", listOf(ToolCall("new-call", "get_time", "{}")), native = "new-native"), Turn("tool", "time", toolCallId = "new-call"))
        val replay = ConversationReplay.forRequest(old + live, old.size)
        assertEquals(live, replay.takeLast(live.size))
    }
    @Test fun switchingBackDoesNotRestoreEarlierOpaqueStateAndDoesNotInventToolSuccess() {
        val uncertain = old + Turn("assistant", "", listOf(ToolCall("uncertain", "input_text", "{}")), native = "intermediate-native")
        val closed = SessionHistory.closePending(uncertain)
        val replay = ConversationReplay.forRequest(closed + Turn("user", "继续"), closed.size)
        assertTrue(replay.all { it.native == null })
        assertTrue(replay.any { it.text.contains("result_unavailable") })
        assertTrue(replay.any { it.text.contains("可能已生效") })
    }
    @Test fun imageInCanonicalHistoryIsKeptWhenSwitchingToTextOnlyModel() {
        val ref = AttachmentRef("10000000-0000-0000-0000-000000000001", "photo.png", "image/png", AttachmentKind.IMAGE, 8, "0".repeat(64), 1, 1)
        val source = listOf(Turn("user", "这是什么", attachments = listOf(ref)), Turn("user", "继续"))
        val replay = ConversationReplay.forRequest(source, 1, allowImageAttachments = false)
        assertTrue(replay.first().attachments.isEmpty())
        assertTrue(replay.first().text.contains("当前模型明确不支持图片"))
        assertEquals(listOf(ref), source.first().attachments)
    }
    @Test fun noSwitchPreservesTheOriginalProtocolHistory() {
        assertEquals(old, ConversationReplay.forRequest(old, 0))
    }

    @Test fun sourceIndexTracksBothSplitCallsAndSkippedFramesWithoutChangingTheRequest() {
        val frame = Turn("user", "瞬时帧", imageDataUrl = "data:image/png;base64,AA==")
        val turns = listOf(frame, frame) + old + Turn("user", "现在继续")
        val projection = ConversationReplay.indexedForRequest(turns, turns.lastIndex, false)
        assertEquals(ConversationReplay.forRequest(turns, turns.lastIndex, false), projection.turns)
        assertEquals(listOf(2, 3, 3, 4, 5, 6), projection.sourceIndices)
        assertEquals(turns[3].text, projection.turns[1].text)
        assertTrue(projection.turns[2].text.contains("历史工具记录"))
    }
}
