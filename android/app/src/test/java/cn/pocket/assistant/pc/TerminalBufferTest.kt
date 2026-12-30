package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test

class TerminalBufferTest {
    private val esc = "\u001b"
    private val csi = esc + "["

    private fun assertCursorKeys(b: TerminalBuffer, application: Boolean) {
        val prefix = if (application) esc + "O" else csi
        for ((key, suffix) in mapOf(TerminalKey.UP to "A", TerminalKey.DOWN to "B",
            TerminalKey.RIGHT to "C", TerminalKey.LEFT to "D", TerminalKey.HOME to "H", TerminalKey.END to "F")) {
            assertEquals(key.name, prefix + suffix, b.keyBytes(key))
        }
        assertEquals(esc, b.keyBytes(TerminalKey.ESC))
        assertEquals("\t", b.keyBytes(TerminalKey.TAB))
        assertEquals("\r", b.keyBytes(TerminalKey.ENTER))
        assertEquals("\u007f", b.keyBytes(TerminalKey.BACKSPACE))
        assertEquals("\u0003", b.keyBytes(TerminalKey.INTERRUPT))
    }

    @Test fun cursorKeyModeChangesOnlyAfterACompletePrivateModeSequence() {
        for (enable in listOf(csi + "?1h", csi + "?25;1h", "\u009b?1;7h")) {
            for (split in 0..enable.length) {
                val b = TerminalBuffer()
                assertCursorKeys(b, false)
                assertEquals("中文", b.append("中文" + enable.take(split)))
                assertCursorKeys(b, split == enable.length)
                assertEquals("中文", b.append(enable.drop(split)))
                assertCursorKeys(b, true)
                b.append(csi + "?1")
                assertCursorKeys(b, true)
                b.append("l")
                assertCursorKeys(b, false)
            }
        }
    }

    @Test fun fullscreenResizeAndOutputKeepTheLivePtyModeIsolated() {
        val shell = TerminalBuffer(12, 3)
        shell.append("原窗口" + csi + "?1049h")
        assertCursorKeys(shell, false)
        shell.append(csi + "?1h" + esc + "=" + "全屏内容\n".repeat(500))
        shell.resize(20, 5)
        assertCursorKeys(shell, true)
        assertCursorKeys(TerminalBuffer(), false)
        assertEquals("原窗口", shell.append(csi + "?1049l"))
        assertCursorKeys(shell, true)
        shell.append(csi + "?1l" + esc + ">")
        assertCursorKeys(shell, false)
        assertEquals("原窗口", shell.text)
    }

    @Test fun saveRestoreAndResetsHaveNoEffectOnAnotherSession() {
        val b = TerminalBuffer()
        val other = TerminalBuffer()
        other.append(csi + "?1h")
        b.append("中文" + csi + "?1h" + csi + "?1s" + csi + "?1l")
        assertCursorKeys(b, false)
        b.append(csi + "?1r")
        assertCursorKeys(b, true)
        assertEquals("中文", b.append(csi + "!p"))
        assertCursorKeys(b, false)
        b.append(csi + "?1h" + esc + "c")
        assertCursorKeys(b, false)
        b.append(csi + "?1h")
        b.clear()
        assertCursorKeys(b, false)
        assertCursorKeys(other, true)
    }

    @Test fun unrelatedModesCancelledSequencesAndPayloadsCannotSwitchCursorKeys() {
        val b = TerminalBuffer()
        for (ignored in listOf(esc + "=", csi + "1h", csi + "?1001h", csi + "?1?7h",
            csi + "?1\u0018h", csi + "?1;" + "7;".repeat(80) + "7h",
            esc + "]0;" + csi + "?1h\u0007", esc + "P" + csi + "?1h" + esc + "\\")) {
            b.append(ignored)
            assertCursorKeys(b, false)
        }
    }

    @Test fun redrawProgressAndApplyBackspaceAcrossChunks() {
        val b = TerminalBuffer()
        b.append("开始\r")
        assertEquals("开始\n12%", b.append("\n12%"))
        b.append("\r100%\r")
        assertEquals("开始\nOK", b.append("OX\bK" + csi + "K"))
        assertEquals("开始\nOK\nab      c", b.append("\nab\tc"))
    }

    @Test fun everySplitOfAnsiAndWideTextProducesSameScreen() {
        val stream = "one\r\n" + csi + "31m中文😀e\u0301" + csi + "0m" +
            esc + "]0;private title" + esc + "\\!" + csi + "?25l"
        for (i in 0..stream.length) {
            val b = TerminalBuffer()
            b.append(stream.take(i))
            assertEquals("split " + i, "one\n中文😀e\u0301!", b.append(stream.drop(i)))
        }
    }

    @Test fun ignoreClipboardHyperlinkDcsAndTitleEvenWhenFragmented() {
        val b = TerminalBuffer()
        val stream = "a" + esc + "]52;c;hidden\u0007b" + esc + "]8;;private-url" +
            esc + "\\link" + esc + "]8;;" + esc + "\\c" + esc + "Pdata" + esc + "\\d" +
            "\u009d0;title\u009ce\u202ef"
        for (c in stream) b.append(c.toString())
        assertEquals("ablinkcdef", b.text)
    }

    @Test fun redrawByPositionAndDeleteInsertWithinLine() {
        val b = TerminalBuffer(12, 4)
        b.append("abc\nxyz")
        assertEquals("aQc\nxyz", b.append(csi + "1;2HQ"))
        assertEquals("aQ\nxyz", b.append(csi + "P"))
        assertEquals("a!Q\nxyz", b.append(csi + "2G" + csi + "@!"))
        assertEquals("a!Q\n123", b.append(csi + "E123"))
        assertEquals("fresh", b.append(csi + "2J" + csi + "Hfresh"))
    }

    @Test fun restorePrimaryScreenAndScrollbackAfterFullscreenProgram() {
        val b = TerminalBuffer(10, 2)
        b.append("one\ntwo\nthree")
        assertEquals("one\ntwo\nthree", b.text)
        assertEquals("new", b.append(csi + "?1049hnew"))
        assertEquals("b\nc", b.append("\nb\nc"))
        assertEquals("one\ntwo\nthree!", b.append(csi + "?1049l!"))
        assertEquals("two\nthree!", b.append(csi + "3J"))
    }

    @Test fun preserveFixedHeaderAndFooterInScrollRegion() {
        val b = TerminalBuffer(10, 4)
        b.append("heading\na\nb\nfooter")
        assertEquals("heading\nb\nc\nfooter", b.append(csi + "2;3r" + csi + "3;1H\nc"))
        assertEquals("heading\n\nb\nfooter", b.append(csi + "2;1H" + esc + "M"))
    }

    @Test fun wrapsWideGlyphsWithoutBreakingPairsAndClampsResize() {
        val b = TerminalBuffer(4, 3)
        assertEquals("ab你\n😀x", b.append("ab你😀x"))
        assertEquals("ab你\n Xx", b.append(csi + "2;2HX"))
        b.resize(10, 4)
        assertEquals("ab你\n XY", b.append("Y"))
        b.resize(0, 0)
        b.append("x")
        b.clear()
        assertEquals("", b.text)
        assertEquals("ok", TerminalBuffer(20, 1).append("ok"))
    }

    @Test fun enormousSequencesDoNotLeakOrExceedBoundAndClearResetsParser() {
        val b = TerminalBuffer(8, 3, 27)
        b.append("long output\n".repeat(5000))
        assertTrue(b.text.length <= 27)
        assertTrue(b.append(csi + "9".repeat(12000) + "mOK").endsWith("OK"))
        b.append(esc + "]52;c;" + "hidden".repeat(10000))
        assertFalse(b.text.contains("hidden"))
        b.clear()
        assertEquals("ready", b.append("ready"))
    }
}
