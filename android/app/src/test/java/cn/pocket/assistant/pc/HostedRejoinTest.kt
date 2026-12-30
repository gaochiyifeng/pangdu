package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostedRejoinTest {
    private val disk = mutableMapOf<String, String>()
    private fun store() = AgentHistory({ disk[it] }) { id, data ->
        if (data == null) disk.remove(id) else disk[id] = data
    }
    private val instance = "a1".repeat(16)
    private val dir = "D:\\私有文件夹\\临时任务"
    private fun saved() = store().record("pc", AgentSpec.CODEX_CLI, true, dir, instance).first()
    private fun message() = JSONObject().put("pangdu","resumeProject").put("agent","CODEX_CLI")
        .put("instance",instance).put("cwd",dir)

    @Test fun shortcutIsNotAPasswordOrSessionAndHasNoContentOrPath() {
        val old = saved()
        val item = store().recent("pc").single()
        assertTrue(item.directory.isEmpty())
        assertEquals(old.id,item.id)
        assertFalse(disk.getValue("pc").contains(instance))
        assertFalse(disk.getValue("pc").contains("临时任务"))
        val req = JSONObject(HostedRejoin.request(item))
        assertEquals(setOf("pangdu","agent","tag"), req.keys().asSequence().toSet())
        assertEquals("resumeProject",req.get("pangdu"))
        assertEquals(HostedRejoin.tag(instance),req.get("tag"))
        assertEquals(HostedRejoin.Match(HostedWorkspace(item.agent,dir),instance),
            HostedRejoin.match(item,message().toString()))
    }

    @Test fun wrongProjectResponseNeverBecomesANewConnection() {
        val prev = saved()
        for (bad in listOf(message().put("instance","a0".repeat(16)),message().put("cwd","relative/path"),
            message().put("agent","CLAUDE_CLI"),message().put("pangdu","workspace"),
            message().put("extra",true),message().put("cwd","D:\\x\u202etxt"))) {
            assertTrue(runCatching { HostedRejoin.match(prev,bad.toString()) }.isFailure)
        }
        assertThrows(HostedRejoin.Stale::class.java) {
            HostedRejoin.match(prev,"""{"pangdu":"error","code":"STALE_GRANT"}""")
        }
        assertThrows(HostedRejoin.Unsupported::class.java) {
            HostedRejoin.match(prev,"""{"pangdu":"error","code":"MISMATCH"}""")
        }
    }

    @Test fun rejoiningIsOneVisitAndEndingRetiresOnlyTheShortcut() {
        val old = saved()
        assertEquals(old.id,saved().id)
        val visit = store().recent("pc").single()
        assertTrue(store().recent("other").isEmpty())
        val retired = store().retire("pc",visit.id).single()
        assertEquals(old.id,retired.id)
        assertEquals("",retired.resumeTag)
        assertFalse(disk.getValue("pc").contains(old.resumeTag))
        assertThrows(IllegalArgumentException::class.java) { HostedRejoin.request(retired) }
    }

    @Test fun onlyConfirmedRevocationOrAStaleGrantRetiresTheShortcut() {
        val visit = saved()
        for (reason in PairingRejected.Reason.entries) {
            val error = PairingRejected(reason)
            assertEquals(reason.name, reason == PairingRejected.Reason.DENIED, invalidatesHostedGrant(error))
        }
        for (failure in listOf(HostedRejoin.Unsupported(), HostedAgentUnavailable(),
            IdentityReview("changed", true), java.io.EOFException(), Exception("DENIED"), PairingRejected())) {
            assertFalse(invalidatesHostedGrant(failure))
        }
        for (reason in listOf(PairingRejected.Reason.NO_RESPONSE, PairingRejected.Reason.INCOMPATIBLE,
            PairingRejected.Reason.INCOMPLETE_RECEIPT, PairingRejected.Reason.WRONG_PHONE)) {
            if (invalidatesHostedGrant(PairingRejected(reason))) store().retire("pc", visit.id)
        }
        assertEquals(visit.resumeTag, store().recent("pc").single().resumeTag)
        assertTrue(invalidatesHostedGrant(HostedRejoin.Stale()))
    }

    @Test fun onlyLastHostedInstanceHasAShortcut() {
        val old = saved()
        val newer = store().record("pc",AgentSpec.ANTIGRAVITY,true,"D:\\New","b2".repeat(16)).first()
        val all = store().record("pc",AgentSpec.CLAUDE,false,"D:\\Direct",instance)
        assertTrue(all.first().resumeTag.isEmpty())
        assertTrue(all.single {it.id == old.id}.resumeTag.isEmpty())
        assertEquals(newer.id,all.single {it.resumeTag.isNotEmpty()}.id)
        assertTrue(store().remove("pc",newer.id).none {it.resumeTag.isNotEmpty()})
    }

    @Test fun oldOrCorruptMetadataNeverRequestsAResume() {
        val original = saved()
        disk["pc"] = disk.getValue("pc").replace(original.resumeTag,"../broken")
        assertEquals("",store().recent("pc").single().resumeTag)
        val old = store().record("pc",AgentSpec.CODEX,true,dir).first()
        assertEquals("",old.resumeTag)
        assertThrows(IllegalArgumentException::class.java) { HostedRejoin.request(old) }
    }

    @Test fun workspaceAndResumeRequireTheSelectedSlotWithoutChangingRequestFields() {
        val one = saved()
        val two = store().record("pc", one.agent, true, dir, instance, 2).first()
        assertEquals(setOf("pangdu", "agent", "tag"), JSONObject(HostedRejoin.request(two)).keys().asSequence().toSet())
        fun payload(slot: String?, workspace: Boolean): String {
            val result = message()
            if (workspace) { result.remove("instance"); result.put("pangdu", "workspace") }
            val raw = result.toString()
            return if (slot == null) raw else raw.dropLast(1) + ",\"slot\":$slot}"
        }
        for (expected in listOf(one, two)) {
            for (actual in listOf(null, "1", "2", "0", "3", "2.0", "\"1\"", "\"2\"", "null", "true")) {
                val correct = actual == expected.slot.toString() || (actual == null && expected.slot == 1)
                val response = runCatching { HostedRejoin.match(expected, payload(actual, false)) }
                val project = runCatching { HostedWorkspace.parse(payload(actual, true), expected.slot) }
                assertEquals("resume ${expected.slot} <- $actual", correct, response.isSuccess)
                assertEquals("workspace ${expected.slot} <- $actual", correct, project.isSuccess)
                if (correct) {
                    assertEquals(expected.slot, response.getOrThrow().project.slot)
                    assertEquals(expected.slot, project.getOrThrow().slot)
                }
            }
        }
        assertThrows(HostedRejoin.Unsupported::class.java) {
            HostedRejoin.match(two, """{"pangdu":"error","code":"STALE_GRANT","slot":1}""")
        }
        assertThrows(IllegalArgumentException::class.java) { HostedWorkspace.parse(payload(null, true), 3) }
    }
}
