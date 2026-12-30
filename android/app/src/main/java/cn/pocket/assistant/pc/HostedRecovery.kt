package cn.pocket.assistant.pc

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.json.JSONObject

internal fun validInstance(value: String) = value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal fun requireAgentSlot(slot: Int) {
    require(slot == 1 || slot == 2) { "电脑智能体槽位无效" }
}

/** Only an absent field is a legacy slot-one record. Never coerce strings, floats or null. */
internal fun JSONObject.agentSlot(): Int? = if (!has("slot")) 1 else
    (opt("slot") as? Int)?.takeIf { it == 1 || it == 2 }

/** In-memory for one explicit hosted connection. Never stores prompts, answers or passwords. */
internal class HostedRecovery(val slot: Int = 1) {
    init { requireAgentSlot(slot) }
    var instance: String? = null
        private set
    var retries = 0
        private set

    fun confirm(value: String?, slot: Int = 1) {
        require(this.slot == slot) { "接回的电脑智能体槽位不匹配" }
        if (value == null) return
        require(validInstance(value) && (instance == null || instance == value))
        instance = value
    }

    fun nextDelay(error: Throwable?, ready: Boolean): Long? {
        if (instance == null || retries >= 3) return null
        if (error != null) {
            val chain = generateSequence(error) { it.cause }.take(6).toList()
            if (chain.any { it is IdentityReview || it is SecurityException ||
                    it.message.orEmpty().contains("auth fail", true) || it is java.util.concurrent.CancellationException }) return null
            if (chain.none { it is UnknownHostException || it is NoRouteToHostException ||
                    it is SocketTimeoutException || it is ConnectException || it is SocketException }) return null
        } else if (!ready) return null // Do not retry a rejected or incomplete handshake.
        return longArrayOf(1500L, 4000L, 9000L)[retries++]
    }
}
