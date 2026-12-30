package cn.pocket.assistant.pc

import java.io.Reader

/** One instance per stream. Keep unread lines and reuse storage across desktop frames. */
internal class DesktopLineReader(
    private val reader: Reader,
    private val limit: Int = 1_400_000
) {
    // One extra character distinguishes LF directly after a full frame from overflow.
    private val capacity = (limit.toLong() + 1).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    private var buffer = CharArray(minOf(capacity, 8192))
    private var start = 0
    private var end = 0

    fun next(): String? {
        check(limit >= 0) { "消息超过上限" }
        var scan = start
        while (true) {
            while (scan < end) {
                if (buffer[scan] == '\n') {
                    val line = String(buffer, start, scan - start)
                    start = scan + 1
                    return line
                }
                scan++
            }

            // Only the unconsumed tail can belong to the next frame.
            if (start > 0) {
                if (start < end) buffer.copyInto(buffer, 0, start, end)
                end -= start
                start = 0
            }
            check(end < capacity) { "消息超过上限" }
            if (end == buffer.size) {
                buffer = buffer.copyOf(end + minOf(end, capacity - end))
            }
            scan = end
            val count = reader.read(buffer, end, minOf(8192, buffer.size - end))
            if (count < 0) {
                if (end == 0) return null
                val tail = String(buffer, 0, end)
                end = 0
                return tail.ifBlank { null }
            }
            check(count != 0) { "桌面数据读取停滞" }
            end += count
        }
    }
}
