package cn.pocket.assistant.tasks

import cn.pocket.assistant.core.StreamDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingPreviewBufferTest {
    private var clock = 1_000L
    private val published = mutableListOf<StreamingPreview>()

    private fun buffer() = StreamingPreviewBuffer(intervalMillis = 50, now = { clock }, publish = { published += it })

    @Test fun firstDeltaPublishesAndBurstIsCoalesced() {
        val buffer = buffer()
        buffer.accept(StreamDelta.Text("你"))
        assertEquals(listOf(StreamingPreview(text = "你")), published)

        buffer.accept(StreamDelta.Text("好"))
        buffer.accept(StreamDelta.Reasoning("思考"))
        assertEquals(1, published.size)

        clock += 50
        buffer.accept(StreamDelta.Text("！"))
        assertEquals("你好！", published.last().text)
        assertEquals("思考", published.last().reasoning)
    }

    @Test fun flushPublishesTheLatestSnapshotWithoutWaiting() {
        val buffer = buffer()
        buffer.accept(StreamDelta.Text("先出现"))
        buffer.accept(StreamDelta.Text("，再完整"))
        buffer.flush()
        assertEquals("先出现，再完整", published.last().text)
        assertEquals(2, published.size)
    }

    @Test fun closeKeepsTheSnapshotForPersistenceAndRejectsLateDeltas() {
        val buffer = buffer()
        buffer.accept(StreamDelta.Text("已经收到的文字"))
        buffer.accept(StreamDelta.Reasoning("已经收到的思考"))
        val text = buffer.textSnapshot()
        val reasoning = buffer.reasoningSnapshot()
        buffer.close()

        val count = published.size
        buffer.accept(StreamDelta.Text("停止后追加"))
        buffer.flush()
        assertEquals(text, "已经收到的文字")
        assertEquals(reasoning, "已经收到的思考")
        assertEquals(count, published.size)
        assertTrue(buffer.textSnapshot().isEmpty())
        assertTrue(buffer.reasoningSnapshot().isEmpty())
    }
}
