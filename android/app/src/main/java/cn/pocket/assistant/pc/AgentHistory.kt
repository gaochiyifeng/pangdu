package cn.pocket.assistant.pc

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A local entry identifies a successful attachment, never an ACP session ID or a grant. */
internal data class AgentVisit(
    val id: String,
    val agent: AgentSpec,
    val hosted: Boolean,
    val at: Long,
    val directory: String = "",
    val resumeTag: String = "",
    val slot: Int = 1
) {
    init {
        requireAgentSlot(slot)
        require(slot == 1 || hosted)
    }
}

/** Store only whitelisted metadata. Paths are hints for this screen's lifetime, never persisted. */
internal class AgentHistory(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit
) {
    // The two session owners share one preference per computer.
    private companion object {
        val diskLock = Any()
        const val LIMIT_PER_SLOT = 20
    }
    private val hints = mutableMapOf<Triple<String, Int, String>, String>()

    fun recent(pcId: String): List<AgentVisit> = synchronized(diskLock) {
        val data = read(pcId) ?: return@synchronized emptyList()
        if (data.length > 16_384) return@synchronized emptyList()
        val array = runCatching { JSONArray(data) }.getOrNull() ?: return@synchronized emptyList()
        val counts = IntArray(3)
        (0 until minOf(array.length(), 2 * LIMIT_PER_SLOT)).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val slot = row.agentSlot() ?: return@mapNotNull null
            runCatching {
                val id = UUID.fromString(row.getString("id")).toString()
                val agent = AgentSpec.valueOf(row.getString("agent"))
                val hosted = row.get("hosted") as Boolean
                val time = row.getLong("at")
                require(time > 0)
                val tag = (row.opt("resumeTag") as? String)?.takeIf { hosted && HostedRejoin.valid(it) }
                AgentVisit(id, agent, hosted, time, hints[Triple(pcId, slot, id)].orEmpty(), tag.orEmpty(), slot)
            }.getOrNull()
        }.distinctBy { it.slot to it.id }.filter { counts[it.slot]++ < LIMIT_PER_SLOT }
    }

    fun record(pcId: String, agent: AgentSpec, hosted: Boolean, directory: String, instance: String? = null,
               slot: Int = 1): List<AgentVisit> = synchronized(diskLock) {
        requireAgentSlot(slot)
        require(slot == 1 || hosted)
        val tag = instance?.takeIf { hosted && validInstance(it) }?.let(HostedRejoin::tag).orEmpty()
        val previous = recent(pcId)
        val original = previous.firstOrNull { slot == it.slot && tag.isNotEmpty() && agent == it.agent && tag == it.resumeTag }
        val entry = AgentVisit(original?.id ?: UUID.randomUUID().toString(), agent, hosted,
            System.currentTimeMillis(), directory, tag, slot)
        hints[Triple(pcId, slot, entry.id)] = directory
        var remaining = LIMIT_PER_SLOT - 1
        val others = previous.mapNotNull {
            when {
                it.slot != slot -> it
                it.id == entry.id || remaining-- <= 0 -> null
                hosted -> it.copy(resumeTag = "")
                else -> it
            }
        }
        save(pcId, listOf(entry) + others)
    }

    fun retire(pcId: String, id: String, slot: Int = 1): List<AgentVisit> = synchronized(diskLock) {
        requireAgentSlot(slot)
        save(pcId, recent(pcId).map {
            if (it.slot == slot && it.id == id) it.copy(resumeTag = "") else it
        })
    }

    fun remove(pcId: String, id: String, slot: Int = 1): List<AgentVisit> = synchronized(diskLock) {
        requireAgentSlot(slot)
        save(pcId, recent(pcId).filterNot { it.slot == slot && it.id == id })
    }

    fun clear(pcId: String) { synchronized(diskLock) { save(pcId, emptyList()) } }

    private fun save(pcId: String, entries: List<AgentVisit>): List<AgentVisit> {
        val remaining = entries.mapTo(mutableSetOf()) { Triple(pcId, it.slot, it.id) }
        hints.keys.removeAll { it.first == pcId && it !in remaining }
        val data = JSONArray()
        entries.forEach {
            data.put(JSONObject().put("id", it.id).put("agent", it.agent.name)
                .put("hosted", it.hosted).put("at", it.at).put("slot", it.slot)
                .apply { if (it.hosted && HostedRejoin.valid(it.resumeTag)) put("resumeTag", it.resumeTag) })
        }
        write(pcId, if (entries.isEmpty()) null else data.toString())
        return entries
    }
}
