package cn.pocket.assistant.integrations.feishu

import java.security.SecureRandom

data class FeishuGatewayAccess(
    val connectionId: String,
    val credentialFingerprint: String,
    val senderOpenId: String? = null,
    val allowPhoneControl: Boolean = false,
    val boundChatId: String? = null
)

data class FeishuGatewayRecord(val access: FeishuGatewayAccess, val seenMessageIds: Map<String, Long> = emptyMap(),
                               val seenEventIds: Map<String, Long> = emptyMap())
data class FeishuBindingChallenge(val code: String, val expiresAt: Long)
data class FeishuGatewayTask(val connectionId: String, val senderOpenId: String, val messageId: String, val text: String, val allowPhoneControl: Boolean) {
    override fun toString() = "FeishuGatewayTask(connectionId=$connectionId, content=[redacted])"
    val isStopCommand: Boolean get() = text.trim().lowercase() in setOf("停止", "取消任务", "/stop")
}

sealed interface FeishuGatewayDecision {
    data object Ignore : FeishuGatewayDecision
    data class Bind(val senderOpenId: String) : FeishuGatewayDecision
    data class Execute(val task: FeishuGatewayTask) : FeishuGatewayDecision
}

/** Pure authorization gate. A matching code becomes effective only after durable commitAccess. */
class FeishuGatewaySession(record: FeishuGatewayRecord, private val generateCode: () -> String = ::secureCode) {
    var access: FeishuGatewayAccess = record.access
        private set
    private val seen = LinkedHashMap(record.seenMessageIds)
    private val events = LinkedHashMap(record.seenEventIds)
    var challenge: FeishuBindingChallenge? = null
        private set
    private var failedAttempts = 0
    private var lastObservedTime = 0L

    fun beginBinding(now: Long): FeishuBindingChallenge {
        val code = generateCode()
        require(code.matches(Regex("[A-HJ-NP-Z2-9]{8}")))
        failedAttempts = 0
        lastObservedTime = now
        return FeishuBindingChallenge(code, now + BINDING_TTL_MS).also { challenge = it }
    }

    fun expire(now: Long) {
        if (challenge?.let { now >= it.expiresAt } == true || (lastObservedTime > 0 && now < lastObservedTime - FUTURE_SKEW_MS)) challenge = null
        lastObservedTime = maxOf(lastObservedTime, now)
        // A backward wall-clock adjustment must never erase IDs of actions already admitted.
        seen.entries.removeAll { it.value < now - DEDUP_TTL_MS }
        events.entries.removeAll { it.value < now - DEDUP_TTL_MS }
    }

    fun receive(message: FeishuInboundMessage, now: Long): FeishuGatewayDecision {
        expire(now)
        if (message.chatType != "p2p" || message.messageType != "text" || message.senderType != "user") return FeishuGatewayDecision.Ignore
        if (!message.senderOpenId.matches(Regex("ou_[A-Za-z0-9_-]{1,160}")) || !message.messageId.matches(Regex("[A-Za-z0-9_-]{1,180}")) ||
            !ID.matches(message.eventId) || !ID.matches(message.chatId)) return FeishuGatewayDecision.Ignore
        if (access.boundChatId != null && access.boundChatId != message.chatId) return FeishuGatewayDecision.Ignore
        if (message.createTimeMillis <= 0 || message.createTimeMillis < now - EVENT_TTL_MS || message.createTimeMillis > now + FUTURE_SKEW_MS) return FeishuGatewayDecision.Ignore
        val text = message.text.trim()
        if (text.isBlank() || text.length > MAX_TEXT_CHARS || text.any { it.isISOControl() && it !in setOf('\n', '\r', '\t') }) return FeishuGatewayDecision.Ignore
        if (message.messageId in seen || message.eventId in events) return FeishuGatewayDecision.Ignore
        if (seen.size >= MAX_SEEN || events.size >= MAX_SEEN) {
            // Stopping one's own task remains available when the replay cache is full. It
            // never submits a device action, so repeating it cannot replay a prior mutation.
            val stop = FeishuGatewayTask(access.connectionId, message.senderOpenId, message.messageId, text, access.allowPhoneControl)
            return if (message.senderOpenId == access.senderOpenId && stop.isStopCommand) FeishuGatewayDecision.Execute(stop) else FeishuGatewayDecision.Ignore
        }
        val binding = challenge
        val suppliedCode = text.removePrefix("绑定 ").removePrefix("绑定").trim().uppercase()
        if (binding != null && suppliedCode == binding.code) {
            remember(message, now)
            challenge = null
            failedAttempts = 0
            return FeishuGatewayDecision.Bind(message.senderOpenId)
        }
        if (access.senderOpenId != message.senderOpenId) {
            if (binding != null) {
                remember(message, now)
                failedAttempts++
                if (failedAttempts >= MAX_BINDING_ATTEMPTS) challenge = null
            }
            return FeishuGatewayDecision.Ignore
        }
        remember(message, now)
        return FeishuGatewayDecision.Execute(FeishuGatewayTask(access.connectionId, message.senderOpenId, message.messageId, text, access.allowPhoneControl))
    }

    private fun remember(message: FeishuInboundMessage, now: Long) {
        seen[message.messageId] = now
        events[message.eventId] = now
    }

    fun snapshot(): FeishuGatewayRecord = FeishuGatewayRecord(access, seen.toMap(), events.toMap())

    /** The runtime serializes admissions. Preserve the original gate until an inbound
     * callback has committed, including the remaining attempts of an active challenge. */
    internal fun candidate() = FeishuGatewaySession(snapshot(), generateCode).also {
        it.challenge = challenge
        it.failedAttempts = failedAttempts
        it.lastObservedTime = lastObservedTime
    }

    fun commitAccess(value: FeishuGatewayAccess) {
        require(value.connectionId == access.connectionId && value.credentialFingerprint == access.credentialFingerprint)
        require(value.senderOpenId != null || !value.allowPhoneControl)
        require(value.boundChatId == null || (value.senderOpenId != null && ID.matches(value.boundChatId)))
        access = value
    }

    fun cancelBinding() { challenge = null; failedAttempts = 0 }

    companion object {
        internal val ID = Regex("[A-Za-z0-9_-]{1,200}")
        const val BINDING_TTL_MS = 5 * 60_000L
        const val EVENT_TTL_MS = 2 * 60_000L
        const val FUTURE_SKEW_MS = 30_000L
        const val DEDUP_TTL_MS = 10 * 60_000L
        const val MAX_BINDING_ATTEMPTS = 5
        const val MAX_SEEN = 512
        const val MAX_TEXT_CHARS = 12_000
        private fun secureCode(): String {
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val random = SecureRandom()
            return buildString { repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) } }
        }
    }
}
