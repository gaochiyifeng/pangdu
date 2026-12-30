package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComputerHubTest {
    @Test fun installedNativeToolsDoNotImplyDirectAcpSupport() {
        val tools=installedAgents("""{"agents":[{"id":"CODEX_CLI"},{"id":"CLAUDE_CLI"},{"id":"ANTIGRAVITY"},{"id":"ZZ"}]}""")
        assertEquals(setOf(AgentSpec.CODEX_CLI,AgentSpec.CLAUDE_CLI,AgentSpec.ANTIGRAVITY),tools.keys)
        assertTrue(AgentSpec.CODEX_CLI.hostedOnly && AgentSpec.CLAUDE_CLI.hostedOnly)
        assertEquals("agy acp",AgentSpec.ANTIGRAVITY.command)
        for(tool in tools.keys.filter { it.hostedOnly }){
            val intro=AgentWire("D:\\项目",tool).init().lineSequence().first()
            assertEquals(tool.name,JSONObject(intro).getString("agent"))
            assertEquals("D:\\项目",JSONObject(intro).getString("cwd"))
            assertThrows(IllegalArgumentException::class.java){PcTerminal().launch(tool,false)}
        }
    }
    @Test fun wrongHostAndStoppedHostAreDistinct() {
        val errors=listOf("NOT_READY","MISMATCH").map { code ->
            val wire=AgentWire("D:\\项目",AgentSpec.CLAUDE_CLI)
            wire.init()
            wire.receive("""{"pangdu":"error","code":"$code"}"""){}
            assertTrue(wire.failed && !wire.ready)
            wire.connectionIssue
        }
        assertNotEquals(errors[0],errors[1])
    }
    @Test fun defaultToolTracksDiscoveryButNeverReplacesExplicitChoices() {
        val form=ComputerForm(null,null)
        assertEquals(AgentSpec.CODEX_CLI,form.agent)
        form.directory="C:\\demo"
        form.suggest(mapOf(AgentSpec.CLAUDE_CLI to ""))
        assertEquals(AgentSpec.CLAUDE_CLI,form.agent)
        form.choose(AgentSpec.CODEX)
        form.suggest(mapOf(AgentSpec.ANTIGRAVITY to ""))
        assertEquals(AgentSpec.CODEX,form.agent)
        assertEquals("C:\\demo",form.directory)
        val request=ComputerForm(null,AgentSpec.ANTIGRAVITY)
        request.suggest(mapOf(AgentSpec.CODEX_CLI to ""))
        assertEquals(AgentSpec.ANTIGRAVITY,request.agent)
    }
    @Test fun selectedToolKeepsWorkspaceAndResetsResume() {
        val form=ComputerForm(null,AgentSpec.CLAUDE_CLI)
        assertEquals(ComputerTool.AI,form.tool)
        form.resume=true
        form.directory="C:\\my project"
        form.choose(AgentSpec.CODEX_CLI)
        assertFalse(form.resume)
        assertEquals("C:\\my project",form.directory)
        assertEquals(4,ComputerTool.entries.map{it.tag}.toSet().size)
        assertEquals("\u001b[A",TerminalKey.UP.bytes)
    }
}
