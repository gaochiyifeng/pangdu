package cn.pocket.assistant.core

import okio.BufferedSource

/** Incrementally reads complete events from a text/event-stream response. */
class SseReader(private val source: BufferedSource) {
    data class Event(val event: String?, val data: String)

    private var ended = false

    /** Returns the next complete event, or null after [DONE] or end of input. */
    fun next(): Event? {
        if (ended) return null

        var eventName: String? = null
        val data = StringBuilder()
        var hasData = false

        while (true) {
            val line = source.readUtf8Line()?.removeSuffix("\r") ?: run {
                // An event is complete only after its terminating empty line.
                ended = true
                return null
            }

            if (line.isEmpty()) {
                if (!hasData) {
                    eventName = null
                    continue
                }

                val payload = data.toString()
                if (payload == "[DONE]") {
                    ended = true
                    return null
                }
                return Event(eventName?.takeIf(String::isNotEmpty), payload)
            }

            if (line.startsWith(':')) continue

            val separator = line.indexOf(':')
            val field = if (separator < 0) line else line.substring(0, separator)
            val value = if (separator < 0) "" else line.substring(separator + 1).removePrefix(" ")
            when (field) {
                "event" -> eventName = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
        }
    }
}
