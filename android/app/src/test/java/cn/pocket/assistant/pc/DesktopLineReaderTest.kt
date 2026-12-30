package cn.pocket.assistant.pc

import java.io.Reader
import java.io.StringReader
import org.junit.Assert.*
import org.junit.Test

class DesktopLineReaderTest {
    /** Rejects single-character reads and can force arbitrary transport fragmentation. */
    private class Chunks(private val data: String, private val chunk: Int) : Reader() {
        var calls = 0
        var consumed = 0
        override fun read(): Int = error("Unexpected character read")
        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            calls++
            if (consumed == data.length) return -1
            val n = minOf(chunk, len, data.length - consumed)
            data.toCharArray(cbuf, off, consumed, consumed + n)
            consumed += n
            return n
        }
        override fun close() = Unit
    }

    @Test fun readAheadRetainsAllLinesAndOnlyLfTerminates() {
        val input = Chunks("\n \t\nok\r\nlast\r", 100)
        val lines = DesktopLineReader(input)
        assertEquals("", lines.next())
        assertEquals(" \t", lines.next())
        assertEquals("ok\r", lines.next())
        assertEquals(1, input.calls)
        assertEquals("last\r", lines.next())
        assertNull(lines.next())
    }

    @Test fun fragmentBoundariesPreserveCharactersAndBlankEofIsIgnored() {
        for (size in 1..12) {
            val lines = DesktopLineReader(Chunks("桌面😁\n1\n23456\n\n \r\t", size), 5)
            assertEquals("桌面😁", lines.next())
            assertEquals("1", lines.next())
            assertEquals("23456", lines.next())
            assertEquals("", lines.next())
            assertNull(lines.next())
        }
    }

    @Test fun exactLimitWorksBeforeLfAndAtEof() {
        val lines = DesktopLineReader(StringReader("1234\n1234"), 4)
        assertEquals("1234", lines.next())
        assertEquals("1234", lines.next())
        assertNull(lines.next())
        assertNull(DesktopLineReader(StringReader("")).next())
    }

    @Test fun zeroLimitAllowsOnlyEmptyLines() {
        val lines = DesktopLineReader(StringReader("\n\nx"), 0)
        assertEquals("", lines.next())
        assertEquals("", lines.next())
        assertThrows(IllegalStateException::class.java) { lines.next() }
    }

    @Test fun overflowStopsAtFirstExtraCharacterEvenForUnterminatedWhitespace() {
        for (size in listOf(1, 3, 100)) {
            for (tail in listOf("12345\nlater", "     ")) {
                val input = Chunks("a\n" + tail, size)
                val lines = DesktopLineReader(input, 4)
                assertEquals("a", lines.next())
                val ex = assertThrows(IllegalStateException::class.java) { lines.next() }
                assertEquals("消息超过上限", ex.message)
                assertEquals(7, input.consumed)
            }
        }
    }

    @Test fun largeFrameUsesBulkReadsAndLeavesNextFrameReadable() {
        val frame = "x".repeat(1_400_000)
        val input = Chunks("ok\n$frame\nok\n", Int.MAX_VALUE)
        val lines = DesktopLineReader(input)
        assertEquals("ok", lines.next())
        assertEquals(frame, lines.next())
        assertEquals("ok", lines.next())
        assertTrue(input.calls < 200)
        assertNull(lines.next())
    }
}
