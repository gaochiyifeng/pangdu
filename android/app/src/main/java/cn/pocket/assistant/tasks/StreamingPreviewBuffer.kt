package cn.pocket.assistant.tasks

import cn.pocket.assistant.core.StreamDelta

/** Live text shown above the composer while a reply is still arriving. */
data class StreamingPreview(val text: String = "", val reasoning: String = "")

/**
 * Accumulates provider deltas on the network thread and publishes a bounded-rate snapshot
 * for Compose. Closing is final: late callbacks from a cancelled OkHttp call cannot append.
 */
class StreamingPreviewBuffer(
    private val intervalMillis: Long = 50,
    private val now: () -> Long = System::currentTimeMillis,
    private val publish: (StreamingPreview) -> Unit,
) {
    private val lock = Any()
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private var lastPublish: Long? = null
    private var closed = false

    fun accept(delta: StreamDelta) {
        val changed = synchronized(lock) {
            if (closed) return
            when (delta) {
                is StreamDelta.Text -> { text.append(delta.text); true }
                is StreamDelta.Reasoning -> { reasoning.append(delta.text); true }
                else -> false
            }
        }
        if (changed) publishIfDue(force = false)
    }

    fun flush() = publishIfDue(force = true)

    fun textSnapshot(): String = synchronized(lock) { text.toString().trimEnd() }

    fun reasoningSnapshot(): String = synchronized(lock) { reasoning.toString().trimEnd() }

    /** Marks the stream finished and drops buffered text; [textSnapshot] must be read first. */
    fun close() {
        synchronized(lock) {
            closed = true
            text.clear(); reasoning.clear()
        }
    }

    private fun publishIfDue(force: Boolean) {
        val snapshot = synchronized(lock) {
            if (closed) return
            val time = now()
            val last = lastPublish
            if (!force && last != null && time - last < intervalMillis) return
            lastPublish = time
            StreamingPreview(text.toString(), reasoning.toString())
        }
        publish(snapshot)
    }
}
