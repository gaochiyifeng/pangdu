package cn.pocket.assistant.pc

import org.json.JSONObject
import java.security.MessageDigest

/** A non-authorizing reference to a Windows grant. SSH and fresh phone proof must precede the lookup. */
internal object HostedRejoin {
    private val format = Regex("[a-f0-9]{64}")
    fun valid(tag: String) = format.matches(tag)

    fun tag(instance: String): String {
        require(validInstance(instance))
        return MessageDigest.getInstance("SHA-256").digest(instance.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
    }

    fun request(visit: AgentVisit): String {
        require(visit.hosted && valid(visit.resumeTag))
        return JSONObject().put("pangdu", "resumeProject").put("agent", visit.agent.name)
            .put("tag", visit.resumeTag).toString() + "\n"
    }

    data class Match(val project: HostedWorkspace, val instance: String)
    class Stale : Exception()
    class Unsupported : Exception()

    fun match(visit: AgentVisit, line: String): Match {
        require(visit.hosted && valid(visit.resumeTag) && line.length <= 4096)
        val msg = JSONObject(line)
        if (msg.opt("pangdu") == "error") {
            if (msg.has("slot") && msg.agentSlot() != visit.slot) throw Unsupported()
            if (msg.opt("code") == "STALE_GRANT") throw Stale()
            throw Unsupported()
        }
        require(msg.opt("pangdu") == "resumeProject" && msg.agentSlot() == visit.slot)
        val instance = msg.remove("instance") as String
        require(tag(instance) == visit.resumeTag)
        val project = HostedWorkspace.parse(msg.put("pangdu","workspace"), visit.slot)
        require(project.agent == visit.agent)
        return Match(project, instance)
    }
}
