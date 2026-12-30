package cn.pocket.assistant.storage

import java.io.InputStream

/**
 * Compatible helper for [InputStream.readNBytes], which was added in API 33.
 * Supports Android 12 and 13 (API 31 and 32).
 */
fun InputStream.readNBytesCompat(len: Int): ByteArray {
    require(len >= 0) { "len < 0: $len" }
    var buf = ByteArray(minOf(len, DEFAULT_BUFFER_SIZE.coerceAtLeast(1024)))
    var total = 0
    while (total < len) {
        if (total == buf.size) {
            val newSize = (buf.size.toLong() * 2).coerceAtMost(len.toLong()).toInt()
            buf = buf.copyOf(newSize)
        }
        val read = read(buf, total, buf.size - total)
        if (read == -1) break
        total += read
    }
    return if (total == buf.size) buf else buf.copyOf(total)
}
