package cn.pocket.assistant.core

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseReaderTest {
    private fun reader(value: String) = SseReader(Buffer().writeUtf8(value))

    @Test fun readsSingleEvent() {
        val stream = reader("data: hello\n\n")

        assertEquals(SseReader.Event(null, "hello"), stream.next())
        assertNull(stream.next())
    }

    @Test fun joinsMultipleDataLines() {
        val stream = reader("data: first\ndata: second\ndata:\n\n")

        assertEquals("first\nsecond\n", stream.next()?.data)
    }

    @Test fun retainsEventName() {
        val stream = reader("event: response.output_text.delta\ndata: text\n\n")

        assertEquals(SseReader.Event("response.output_text.delta", "text"), stream.next())
    }

    @Test fun ignoresCommentLines() {
        val stream = reader(": keep-alive\ndata: payload\n: ignored too\n\n")

        assertEquals(SseReader.Event(null, "payload"), stream.next())
    }

    @Test fun doneMarkerEndsTheReader() {
        val stream = reader("data: [DONE]\n\ndata: must-not-be-read\n\n")

        assertNull(stream.next())
        assertNull(stream.next())
    }

    @Test fun acceptsCrLfLineEndings() {
        val stream = reader("event: message\r\ndata: hello\r\ndata: world\r\n\r\n")

        assertEquals(SseReader.Event("message", "hello\nworld"), stream.next())
    }

    @Test fun discardsAnEventCutOffAtEndOfInput() {
        val stream = reader("event: message\ndata: incomplete")

        assertNull(stream.next())
        assertNull(stream.next())
    }
}
