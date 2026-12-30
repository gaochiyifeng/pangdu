package cn.pocket.assistant.pc

import java.util.UUID

/** Identity stays in this process. The PendingIntent gets only a random, one-use marker. */
internal class AgentNoticeTarget(val visit: String, private val request: Any, val slot: Int = 1) {
    init { requireAgentSlot(slot) }
    override fun equals(other: Any?) = other is AgentNoticeTarget &&
        slot == other.slot && visit == other.visit && request === other.request
    override fun hashCode() = 31 * (31 * visit.hashCode() + System.identityHashCode(request)) + slot
}

internal class AgentNoticeGate(val slot: Int = 1) {
    init { requireAgentSlot(slot) }
    companion object { const val LIFETIME_MS = 5 * 60_000L }
    private var last: AgentNoticeTarget? = null
    private var issuedAt = 0L
    var marker: String? = null
        private set

    fun update(target: AgentNoticeTarget?, background: Boolean, enabled: Boolean, now: Long) {
        val candidate = target?.takeIf { background && enabled && it.slot == slot }
        if (candidate != last) {
            last = candidate
            marker = candidate?.let { UUID.randomUUID().toString() }
            issuedAt = now
        }
        if (now - issuedAt !in 0L until LIFETIME_MS) marker = null
    }

    fun consume(token: String?, target: AgentNoticeTarget?, now: Long): Boolean {
        if (token == null || token != marker || target == null || target != last) return false
        marker = null
        return now - issuedAt in 0L until LIFETIME_MS
    }
}
