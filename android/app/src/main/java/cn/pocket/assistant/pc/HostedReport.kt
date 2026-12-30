package cn.pocket.assistant.pc

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Only information from the paired, user-started host can populate the project picker. */
internal data class HostedWorkspace(val agent: AgentSpec, val directory: String, val slot: Int = 1) {
    init { requireAgentSlot(slot) }
    companion object {
        const val REQUEST = "{\"pangdu\":\"workspace\"}\n"
        fun parse(line: String, slot: Int = 1): HostedWorkspace {
            require(line.length <= 4096)
            return parse(JSONObject(line), slot)
        }
        internal fun parse(msg: JSONObject, slot: Int): HostedWorkspace {
            requireAgentSlot(slot)
            require(msg.agentSlot() == slot) { "电脑返回的托管项目槽位不匹配" }
            require(msg.length() == (if (msg.has("slot")) 4 else 3) && msg.opt("pangdu") == "workspace")
            val agent = AgentSpec.valueOf(msg.get("agent") as String)
            val path = msg.get("cwd") as String
            require(path.length in 3..500 && Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(path))
            require(path.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
            return HostedWorkspace(agent, path, slot)
        }
    }
}

/** One immutable, verified answer. Never a file path, a terminal command, or a model attachment. */
internal data class HostedReport(
    val instance: String, val promptId: Int, val bytes: Int, val sha256: String
) {
    init {
        require(validInstance(instance) && promptId in 3..1_000_000_000)
        require(bytes in 1..MAX_BYTES && sha256.matches(Regex("[a-f0-9]{64}")))
    }

    fun request(): String = JSONObject().put("pangdu", "fetchResult")
        .put("instance", instance).put("promptId", promptId).put("sha256", sha256).toString() + "\n"

    fun matches(data: ByteArray): Boolean {
        if (data.size != bytes) return false
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) } == sha256
    }

    fun decode(message: JSONObject): ByteArray? {
        if (message.opt("pangdu") != "resultData" || message.opt("instance") != instance ||
            message.opt("promptId") != promptId || message.opt("sha256") != sha256) return null
        val raw = message.opt("data") as? String ?: return null
        if (raw.length != 4 * ((bytes + 2) / 3)) return null
        val decoded = try { Base64.getDecoder().decode(raw) } catch (_: IllegalArgumentException) { return null }
        return decoded.takeIf { matches(it) }
    }

    companion object {
        const val MAX_BYTES = 256 * 1024

        fun from(message: JSONObject, grant: String?, expected: Int): HostedReport? {
            if (grant == null || message.opt("pangdu") != "result" || message.opt("instance") != grant ||
                message.opt("promptId") != expected) return null
            val size = message.opt("bytes") as? Int ?: return null
            val hash = message.opt("sha256") as? String ?: return null
            return runCatching { HostedReport(grant, expected, size, hash) }.getOrNull()
        }
    }
}
