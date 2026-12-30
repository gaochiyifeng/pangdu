package cn.pocket.assistant.pc

import java.util.ArrayDeque

/** Direct SSH shortcuts. Only cursor keys have distinct normal (CSI) and application (SS3) forms. */
internal enum class TerminalKey(val label: String, val bytes: String, val applicationBytes: String = bytes) {
    ESC("Esc", "\u001b"), TAB("Tab", "\t"),
    UP("↑", "\u001b[A", "\u001bOA"), DOWN("↓", "\u001b[B", "\u001bOB"),
    LEFT("←", "\u001b[D", "\u001bOD"), RIGHT("→", "\u001b[C", "\u001bOC"),
    BACKSPACE("⌫", "\u007f"), ENTER("回车", "\r"), INTERRUPT("Ctrl C", "\u0003"),
    HOME("Home", "\u001b[H", "\u001bOH"), END("End", "\u001b[F", "\u001bOF")
}

/**
 * A bounded plain-text VT display. Feed raw decoded characters in order, before any CR/ANSI
 * cleanup. Incoming data never triggers terminal replies, links, clipboard or title changes.
 * Owned by a single connection and thread.
 */
internal class TerminalBuffer(cols: Int = 80, rows: Int = 24, maxChars: Int = 64_000) {
    private val limit = maxChars.coerceIn(1, 256_000)
    private var w = cols.coerceIn(1, 400)
    private var h = rows.coerceIn(1, 200)
    private val history = ArrayDeque<String>()
    private var retained = 0

    // Zero means empty. A negative cell continues the wide character immediately to its left.
    private class Line(width: Int) {
        val cells = IntArray(width)
        private var accents: MutableMap<Int, String>? = null
        private var cached: String? = null

        fun erase(from: Int, until: Int) {
            if (from >= until) return
            val start = if (from > 0 && cells[from] < 0) from - 1 else from
            val end = if (until < cells.size && cells[until] < 0) until + 1 else until
            cells.fill(0, start, end)
            accents?.keys?.removeAll { it in start until end }
            cached = null
        }

        fun accent(at: Int, cp: Int) {
            if (at !in cells.indices) return
            val x = if (cells[at] < 0) at - 1 else at
            if (x < 0 || cells[x] <= 0) return
            val map = accents ?: mutableMapOf<Int, String>().also { accents = it }
            val previous = map[x].orEmpty()
            if (previous.length < 8) map[x] = previous + String(Character.toChars(cp))
            cached = null
        }

        fun copy(width: Int, split: Int = cells.size, delta: Int = 0): Line {
            val next = Line(width)
            for (i in cells.indices) {
                val x = if (i >= split) i + delta else i
                if (x !in next.cells.indices || cells[i] <= 0 ||
                    (delta < 0 && i in (split + delta) until split)) continue
                val wide = cells.getOrNull(i + 1) == -1
                if (wide && (x + 1 >= width || i + 1 == split || i + 1 == split + delta)) continue
                next.cells[x] = cells[i]
                if (wide) next.cells[x + 1] = -1
                accents?.get(i)?.let { value ->
                    if (next.accents == null) next.accents = mutableMapOf()
                    next.accents?.put(x, value)
                }
            }
            return next
        }

        fun render(): String = cached ?: buildString {
            val end = cells.indexOfLast { it != 0 }
            for (i in 0..end) {
                val cp = cells[i]
                if (cp >= 0) appendCodePoint(if (cp == 0) 32 else cp)
                accents?.get(i)?.let { append(it) }
            }
        }.also { cached = it }
    }

    private inner class Screen {
        val lines = MutableList(h) { Line(w) }
        var x = 0
        var y = 0
        var savedX = 0
        var savedY = 0
        var top = 0
        var bottom = h - 1
        var wrap = true
        var pendingWrap = false
        fun move(col: Int, row: Int) {
            x = col.coerceIn(0, w - 1)
            y = row.coerceIn(0, h - 1)
            pendingWrap = false
        }
        fun save() { savedX = x; savedY = y }
        fun restore() { move(savedX, savedY) }
        fun resize() {
            val drop = (y + 1 - h).coerceAtLeast(0)
            repeat(drop) {
                val line = lines.removeAt(0)
                if (this === main) rememberLine(line)
            }
            while (lines.size > h) lines.removeAt(lines.lastIndex)
            for (i in lines.indices) if (lines[i].cells.size != w) lines[i] = lines[i].copy(w)
            while (lines.size < h) lines.add(Line(w))
            top = 0
            bottom = h - 1
            savedY = (savedY - drop).coerceAtLeast(0)
            move(x, y - drop)
        }
    }

    private var main = Screen()
    private var screen = main
    private enum class Mode { TEXT, ESC, CHARSET, CSI, PAYLOAD, PAYLOAD_ESC }
    private var mode = Mode.TEXT
    private val params = StringBuilder()
    private var overflow = false
    private var high: Char? = null
    private var osc = false
    // DECCKM belongs to this PTY, independently of screen selection, resizing or the file panel.
    private var applicationCursor = false
    private var savedCursorMode: Boolean? = null

    fun keyBytes(key: TerminalKey): String = if (applicationCursor) key.applicationBytes else key.bytes

    fun clear() {
        history.clear()
        retained = 0
        main = Screen()
        screen = main
        params.setLength(0)
        mode = Mode.TEXT
        overflow = false
        high = null
        osc = false
        applicationCursor = false
        savedCursorMode = null
    }

    fun resize(cols: Int, rows: Int) {
        val newW = cols.coerceIn(1, 400)
        val newH = rows.coerceIn(1, 200)
        if (w == newW && h == newH) return
        w = newW
        h = newH
        main.resize()
        if (screen !== main) screen.resize()
    }

    private fun rememberLine(row: Line) {
        val line = row.render()
        retained += line.length + 1
        history.addLast(line)
        while (retained > limit || history.size > 4096) retained -= history.removeFirst().length + 1
    }

    val text: String get() {
        val output = buildString {
            if (screen === main) history.forEach { append(it).append('\n') }
            val end = maxOf(screen.y, screen.lines.indexOfLast { it.render().isNotEmpty() })
            for (i in 0..end) {
                if (i > 0) append('\n')
                append(screen.lines[i].render())
            }
        }
        if (output.length <= limit) return output
        val from = output.length - limit
        return output.substring(if (output[from].isLowSurrogate()) from + 1 else from)
    }

    fun append(chunk: String): String {
        for (c in chunk) {
            val lead = high
            if (lead != null) {
                high = null
                if (c.isLowSurrogate()) {
                    put(Character.toCodePoint(lead, c))
                    continue
                }
                put(0xfffd)
            }
            if (c == '\u0018' || c == '\u001a') {
                mode = Mode.TEXT
                continue
            }
            if (mode == Mode.PAYLOAD || mode == Mode.PAYLOAD_ESC) {
                mode = when {
                    c == '\u009c' || (osc && c == '\u0007') ||
                        (c == '\\' && mode == Mode.PAYLOAD_ESC) -> Mode.TEXT
                    c == '\u001b' -> Mode.PAYLOAD_ESC
                    else -> Mode.PAYLOAD
                }
                continue
            }
            when (c) {
                '\u001b' -> mode = Mode.ESC
                '\u009b' -> startCsi()
                '\u0090', '\u0098', '\u009d', '\u009e', '\u009f' -> payload(c == '\u009d')
                else -> when (mode) {
                    Mode.ESC -> escape(c)
                    Mode.CHARSET -> if (c in '0'..'~') mode = Mode.TEXT
                    Mode.CSI -> {
                        if (c in '@'..'~') {
                            mode = Mode.TEXT
                            if (!overflow) csi(c)
                        } else if (params.length < 96 && (c in '0'..'9' || c == ';' ||
                                    (params.isEmpty() && (c == '?' || c == '!')))) {
                            params.append(c)
                        } else overflow = true
                    }
                    Mode.TEXT -> when (c) {
                        '\r' -> screen.move(0, screen.y)
                        '\n', '\u000b', '\u000c' -> advance(true)
                        '\b' -> screen.move(screen.x - 1, screen.y)
                        '\t' -> screen.move((screen.x / 8 + 1) * 8, screen.y)
                        else -> when {
                            c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' -> Unit
                            c.isHighSurrogate() -> high = c
                            c.isLowSurrogate() -> put(0xfffd)
                            else -> put(c.code)
                        }
                    }
                    else -> Unit
                }
            }
        }
        return text
    }

    private fun startCsi() {
        mode = Mode.CSI
        params.setLength(0)
        overflow = false
    }

    private fun payload(isOsc: Boolean) {
        mode = Mode.PAYLOAD
        osc = isOsc
    }

    private fun escape(c: Char) {
        mode = Mode.TEXT
        when (c) {
            '[' -> startCsi()
            ']', 'P', 'X', '^', '_' -> payload(c == ']')
            in ' '..'/' -> mode = Mode.CHARSET
            '7' -> screen.save()
            '8' -> screen.restore()
            'D', 'E' -> advance(c == 'E')
            'M' -> with(screen) {
                if (y == top) {
                    lines.removeAt(bottom)
                    lines.add(top, Line(w))
                    move(x, y)
                } else move(x, y - 1)
            }
            'c' -> clear()
        }
    }

    private fun advance(returnToStart: Boolean) = with(screen) {
        if (y == bottom) {
            val line = lines.removeAt(top)
            if (this === main && top == 0 && bottom == h - 1) rememberLine(line)
            lines.add(bottom, Line(w))
            move(if (returnToStart) 0 else x, y)
        } else move(if (returnToStart) 0 else x, y + 1)
    }

    private fun put(cp: Int) = with(screen) {
        if (Character.getType(cp) in 6..8 || cp == 0x200d || cp in 0x1f3fb..0x1f3ff) {
            lines[y].accent(if (pendingWrap) x else x - 1, cp)
            return@with
        }
        val wide = w > 1 && (cp in 0x1100..0x115f || cp in 0x2e80..0xa4cf ||
            cp in 0xac00..0xd7a3 || cp in 0xf900..0xfaff || cp in 0xfe10..0xfe6f ||
            cp in 0xff01..0xff60 || cp in 0x1f300..0x1faff || cp in 0x20000..0x3fffd)
        if (wrap && (pendingWrap || (wide && x == w - 1))) advance(true)
        val span = if (wide && x + 1 < w) 2 else 1
        val line = lines[y]
        line.erase(x, x + span)
        line.cells[x] = cp
        if (span == 2) line.cells[x + 1] = -1
        pendingWrap = x + span >= w && wrap
        x = minOf(w - 1, x + span)
    }

    private fun csi(final: Char) = with(screen) {
        if (final == 'm') return@with
        val raw = params.toString()
        if (raw.startsWith('!')) {
            if (raw == "!" && final == 'p') { // DECSTR soft reset leaves the displayed text intact.
                applicationCursor = false
                savedCursorMode = null
            }
            return@with
        }
        val values = raw.removePrefix("?").split(';').map {
            if (it.isEmpty()) 0 else it.toIntOrNull()?.coerceIn(0, 9999) ?: 9999
        }
        val p = values[0]
        val n = maxOf(1, p)
        val second = values.getOrNull(1) ?: 0
        if (raw.startsWith('?')) {
            if (1 in values) when (final) {
                'h' -> applicationCursor = true
                'l' -> applicationCursor = false
                's' -> savedCursorMode = applicationCursor
                'r' -> savedCursorMode?.let { applicationCursor = it }
            }
            if (final != 'h' && final != 'l') return@with
            val set = final == 'h'
            for (value in values) when (value) {
                7 -> { screen.wrap = set; screen.pendingWrap = false }
                47, 1047, 1049 -> {
                    if (set && screen === main) screen = Screen()
                    if (!set) screen = main
                }
            }
            return@with
        }
        when (final) {
            'A' -> move(x, y - n)
            'B', 'e' -> move(x, y + n)
            'C', 'a' -> move(x + n, y)
            'D' -> move(x - n, y)
            'E' -> move(0, y + n)
            'F' -> move(0, y - n)
            'G', '\u0060' -> move(n - 1, y)
            'd' -> move(x, n - 1)
            'H', 'f' -> move(second - 1, n - 1)
            's' -> save()
            'u' -> restore()
            'r' -> if (n < (if (second == 0) h else second) && second <= h) {
                top = n - 1
                bottom = (if (second == 0) h else second) - 1
                move(0, 0)
            }
            'K', 'J' -> {
                pendingWrap = false
                val page = final == 'J'
                when (p) {
                    0 -> {
                        lines[y].erase(x, w)
                        if (page) for (i in y + 1 until h) lines[i] = Line(w)
                    }
                    1 -> {
                        lines[y].erase(0, x + 1)
                        if (page) for (i in 0 until y) lines[i] = Line(w)
                    }
                    2 -> if (page) {
                        for (i in lines.indices) lines[i] = Line(w)
                    } else lines[y] = Line(w)
                    3 -> if (page && this === main) { history.clear(); retained = 0 }
                }
            }
            'X' -> lines[y].erase(x, minOf(w, x + n))
            '@' -> lines[y] = lines[y].copy(w, x, n)
            'P' -> lines[y] = lines[y].copy(w, x + n, -n)
            'S', 'T', 'L', 'M' -> {
                val from = if (final == 'L' || final == 'M') y else top
                if (from in top..bottom) repeat(minOf(n, bottom - from + 1)) {
                    if (final == 'S' || final == 'M') {
                        lines.removeAt(from)
                        lines.add(bottom, Line(w))
                    } else {
                        lines.removeAt(bottom)
                        lines.add(from, Line(w))
                    }
                }
                pendingWrap = false
            }
            // SGR (color/style), device queries and unsupported operations have no side effects.
            else -> Unit
        }
        Unit
    }
}
