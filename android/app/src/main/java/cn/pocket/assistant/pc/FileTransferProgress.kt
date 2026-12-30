package cn.pocket.assistant.pc

import java.util.Locale

internal fun transferSize(bytes: Long): String {
    val unit = when {
        bytes >= 1L shl 30 -> 30
        bytes >= 1L shl 20 -> 20
        bytes >= 1L shl 10 -> 10
        else -> return "$bytes B"
    }
    val label = when (unit) {
        30 -> "GiB"
        20 -> "MiB"
        else -> "KiB"
    }
    val amount = String.format(Locale.ROOT, "%.2f", bytes.toDouble() / (1L shl unit))
    return amount.trimEnd('0').trimEnd('.') + " " + label
}

internal data class FileTransferProgress(val position: Long, val offset: Long, val bytesPerSecond: Long?) {
    // The body can be present while hashing, saving or waiting for the peer. Only the receipt ends the transfer.
    fun percent(total: Long) = if (total == 0L) 0 else minOf(99L, position * 100L / total).toInt()
}

/** The IO thread only updates counters. Compose samples them at a bounded rate, including while blocked. */
internal class FileTransferMeter(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var offset = -1L
    private var position = 0L
    private var since = 0L
    private var baseline = 0L
    private var speed: Long? = null

    @Synchronized fun record(bytes: Long) {
        if (offset < 0) {
            offset = bytes
            baseline = bytes
            since = nowMs()
        }
        position = bytes
    }

    @Synchronized fun sample(): FileTransferProgress? {
        if (offset < 0) return null
        val now = nowMs()
        val elapsed = now - since
        if (elapsed >= 750L) {
            speed = (position - baseline) * 1_000L / elapsed
            baseline = position
            since = now
        }
        return FileTransferProgress(position, offset, speed)
    }
}
