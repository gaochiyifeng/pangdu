package cn.pocket.assistant.pc

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentWireTest {
    private val wire = AgentWire("C:\\用户\\文档 项目")
    private val display = StringBuilder()

    private fun receive(line: String) = wire.receive(line) { display.append(it) }
    private fun message(frame: String): JSONObject {
        assertTrue(frame.endsWith("\n"))
        assertEquals(1, frame.count { it == '\n' })
        return JSONObject(frame).also { assertEquals("2.0", it.getString("jsonrpc")) }
    }
    private fun ready() {
        val init = message(wire.init())
        assertEquals("initialize", init.getString("method"))
        assertEquals(1, init.getInt("id"))
        val params = init.getJSONObject("params")
        assertEquals(1, params.getInt("protocolVersion"))
        assertEquals(0, params.getJSONObject("clientCapabilities").length())
        val session = message(receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}"""))
        assertEquals(2, session.getInt("id"))
        assertEquals("session/new", session.getString("method"))
        assertEquals("C:\\用户\\文档 项目", session.getJSONObject("params").getString("cwd"))
        assertEquals(0, session.getJSONObject("params").getJSONArray("mcpServers").length())
        assertFalse(wire.ready)
        receive("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}""")
        assertTrue(wire.ready)
        display.clear()
    }
    private fun permission(session: String = "s", id: String = "p1") =
        """{"jsonrpc":"2.0","id":"$id","method":"session/request_permission","params":{"sessionId":"$session",
        "toolCall":{"title":"读取文档"},"options":[
        {"kind":"allow_always","optionId":"save","name":"总是"},
        {"kind":"reject_always","optionId":"block","name":"永久拒绝"},
        {"kind":"allow_once","optionId":"yes","name":"仅此一次"},
        {"kind":"reject_once","optionId":"no","name":"拒绝"}]}}""".replace("\n", "")

    @Test fun lifecycleMaintainsOnePromptAndLinksItsResponse() {
        assertThrows(IllegalArgumentException::class.java) { wire.prompt("hello") }
        ready()
        val text = "第一行\n\"第二行\""
        val prompt = message(wire.prompt(text))
        assertEquals("session/prompt", prompt.getString("method"))
        assertEquals("s", prompt.getJSONObject("params").getString("sessionId"))
        assertEquals(text, prompt.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))
        assertThrows(IllegalArgumentException::class.java) { wire.prompt("重复请求") }
        receive("""{"jsonrpc":"2.0","id":99,"result":{}}""")
        assertTrue(wire.busy)
        receive("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"end_turn"}}""")
        assertFalse(wire.busy)
        assertEquals(4, message(wire.prompt("继续")).getInt("id"))
    }

    @Test fun onlyOwnTextAndToolUpdatesAppear() {
        ready()
        wire.prompt("说明")
        fun update(s: String, data: String) {
            receive("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$s","update":$data}}""")
        }
        val part = """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"你好"}}"""
        update("other", part)
        update("s", """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"internal"}}""")
        assertEquals("", display.toString())
        update("s", part)
        assertEquals("你好", display.toString())
        update("s", """{"sessionUpdate":"tool_call_update","title":"变更","content":[{"type":"diff","path":"a.md","oldText":"旧","newText":"新"}]}""")
        for (line in listOf("变更","a.md","− 旧","+ 新")) assertTrue(display.contains(line))
    }

    @Test fun permissionRequestsAreScopedAndLimitedToOnce() {
        ready()
        fun unavailable(request: String) = assertEquals(-32601, message(receive(request)).getJSONObject("error").getInt("code"))
        unavailable(permission())
        wire.prompt("查看")
        unavailable(permission("other"))
        unavailable("""{"jsonrpc":"2.0","method":"fs/read_text_file","id":42,"params":{"sessionId":"s"}}""")
        assertNull(wire.pending)
        assertEquals("", receive(permission()))
        val first = checkNotNull(wire.pending)
        assertEquals(listOf("yes","no"), first.choices.map { it.id })
        unavailable(permission(id = "p2"))
        assertSame(first, wire.pending)
        assertThrows(IllegalArgumentException::class.java) { wire.answer("save") }
        assertSame(first, wire.pending)
        val response = message(wire.answer("no"))
        assertEquals("p1", response.getString("id"))
        val outcome = response.getJSONObject("result").getJSONObject("outcome")
        assertEquals("selected", outcome.getString("outcome"))
        assertEquals("no", outcome.getString("optionId"))
        assertNull(wire.pending)
        assertThrows(IllegalStateException::class.java) { wire.answer("yes") }
    }

    @Test fun cancelDeclinesPendingPermissionBeforeSessionNotification() {
        ready()
        assertThrows(IllegalStateException::class.java) { wire.cancel() }
        wire.prompt("请求")
        receive(permission())
        val frames = wire.cancel().trimEnd().lines().map { JSONObject(it) }
        assertEquals(2, frames.size)
        assertEquals("p1", frames.first().getString("id"))
        assertEquals("cancelled", frames.first().getJSONObject("result").getJSONObject("outcome").getString("outcome"))
        assertNull(wire.pending)
        assertEquals("session/cancel", frames.last().getString("method"))
        assertFalse(frames.last().has("id"))
        assertEquals("s", frames.last().getJSONObject("params").getString("sessionId"))
        receive("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"cancelled"}}""")
        assertFalse(wire.busy)
        wire.prompt("下一条")
        assertEquals("session/cancel", message(wire.cancel()).getString("method"))
    }

    @Test fun serverErrorReleasesPendingPromptWithoutDisplayingServerContent() {
        ready()
        wire.prompt("任务")
        receive(permission())
        receive("""{"jsonrpc":"2.0","id":3,"error":{"code":-32603,"message":"private details"}}""")
        assertFalse(wire.busy)
        assertNull(wire.pending)
        assertFalse(display.contains("private details"))
        assertTrue(display.isNotEmpty())
    }

    @Test fun loginHintUsesOnlyKnownCodeWithoutServerDetails() {
        ready()
        wire.prompt("任务")
        receive("""{"jsonrpc":"2.0","id":3,"error":{"code":-32603,"message":"CLI_LOGIN_REQUIRED","data":"never-print"}}""")
        assertTrue(display.toString().contains("在电脑上登录"))
        assertFalse(display.toString().contains("never-print"))
        assertFalse(wire.busy)
        wire.prompt("重试")
        receive("""{"jsonrpc":"2.0","id":4,"error":{"code":-32603,"message":"CLI_UNAVAILABLE"}}""")
        assertTrue(display.toString().contains("程序版本"))
    }

    @Test fun hostedAcpRejectionsNeverStartOrResumeATaskOnEitherSlot() {
        val grant = "a".repeat(32)
        val reasons = mapOf("ACP_LOGIN_REQUIRED" to "agy login", "ACP_INIT_FAILED" to "初始化失败",
            "ACP_SESSION_FAILED" to "会话创建失败")
        for (slot in 1..2) for (resume in listOf(null, grant)) for ((code, hint) in reasons) {
            val host = AgentWire("D:/work", AgentSpec.ANTIGRAVITY, resume, slot)
            val screen = StringBuilder()
            fun accept(frame: String) = host.receive(frame) { screen.append(it) }
            host.init()
            val init = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}"""
            if (code != "ACP_INIT_FAILED") assertEquals("session/new", message(accept(init)).getString("method"))
            assertEquals("", accept("""{"pangdu":"error","code":"$code","message":"secret","data":"secret"}"""))
            val issue = host.connectionIssue
            assertTrue(issue.contains(hint) && issue.contains("重新开启槽 $slot 的托管"))
            assertTrue(issue.contains(if (resume == null) "未发起任务" else "未接回原会话，未重发任务"))
            assertFalse(issue.contains("secret"))
            assertEquals("", accept(init))
            assertEquals("", accept("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}"""))
            assertEquals("", accept("""{"pangdu":"attached","slot":$slot,"instance":"$grant","resumed":true,"busy":false,"promptId":7}"""))
            assertEquals(issue, screen.toString().trim())
            assertTrue(host.failed && !host.canRecover && !host.ready && !host.busy && !host.completed)
            assertNull(host.instance)
            assertNull(host.pending)
            assertNull(host.report)
            assertEquals("", host.reply)
            assertThrows(IllegalArgumentException::class.java) { host.prompt("不能发送") }
        }
    }

    @Test fun directAcpUsesOnlyExactLoginSignalsAndDistinguishesHandshakeStages() {
        for (id in 1..2) for (code in listOf(-32000, "-32000", -32603)) {
            val peer = AgentWire("/project")
            val screen = StringBuilder()
            peer.init()
            if (id == 2) peer.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""") {}
            val error = JSONObject().put("code", code).put("message", "ACP_LOGIN_REQUIRED secret").put("data", "secret")
            val frame = JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", error)
            assertEquals("", peer.receiveParsed(frame) { screen.append(it) })
            assertTrue(peer.failed && !peer.canRecover && !peer.ready)
            assertEquals(peer.connectionIssue, screen.toString().trim())
            assertFalse(screen.contains("secret") || screen.contains("托管"))
            assertTrue(screen.contains("重新连接"))
            val reason = if (code == -32000) "在电脑上登录" else if (id == 1) "初始化失败" else "会话创建失败"
            assertTrue(screen.contains(reason))
        }
    }

    @Test fun earlyAttachedDoesNotClaimAResumeIfSessionCreationFails() {
        val grant = "b".repeat(32)
        val host = AgentWire("C:/project", AgentSpec.GEMINI, grant)
        fun accept(frame: String) = host.receive(frame) { display.append(it) }
        host.init()
        accept("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""")
        accept("""{"pangdu":"attached","instance":"$grant","resumed":true,"busy":true,"promptId":7}""")
        assertTrue(display.isEmpty())
        accept("""{"jsonrpc":"2.0","id":2,"error":{"code":-32003,"message":"ACP_LOGIN_REQUIRED","data":"secret"}}""")
        assertTrue(host.failed && !host.canRecover && !host.ready && !host.busy)
        assertNull(host.instance)
        assertTrue(display.contains("未接回原会话") && display.contains("在电脑上登录"))
        assertFalse(display.contains("已恢复") || display.contains("secret") || display.contains("agy login"))
    }

    @Test fun acpPromptRejectionBlocksAutomaticRecoveryUntilANewManualPrompt() {
        val host = AgentWire("C:/project", AgentSpec.ANTIGRAVITY)
        fun accept(frame: String) = host.receive(frame) { display.append(it) }
        host.init()
        accept("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""")
        accept("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}""")
        accept("""{"pangdu":"attached","resumed":false,"busy":false,"promptId":2}""")
        for ((id, code, hint) in listOf(Triple(3, "ACP_LOGIN_REQUIRED", "agy login"), Triple(4, "ACP_UNAVAILABLE", "暂不可用"))) {
            display.clear()
            assertEquals(id, message(host.prompt("任务")).getInt("id"))
            assertTrue(host.canRecover && host.connectionIssue.isEmpty())
            accept(permission())
            assertNotNull(host.pending)
            assertEquals("", accept("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32003,"message":"$code","data":"secret"}}"""))
            assertTrue(host.ready && !host.canRecover && !host.busy && !host.completed)
            assertNull(host.pending)
            assertEquals(host.connectionIssue, display.toString().trim())
            assertTrue(display.contains(hint))
            assertFalse(display.contains("未发起任务") || display.contains("secret"))
        }
    }

    @Test fun staleErrorAndLatePermissionCannotChangeACancelledPrompt() {
        ready()
        wire.prompt("任务")
        receive(permission())
        receive("""{"jsonrpc":"2.0","id":99,"error":{"code":-1}}""")
        assertTrue(wire.busy)
        assertNotNull(wire.pending)
        wire.cancel()
        val late=message(receive(permission(id="late")))
        assertEquals("cancelled",late.getJSONObject("result").getJSONObject("outcome").getString("outcome"))
        assertNull(wire.pending)
        assertTrue(wire.busy)
        assertEquals("",wire.cancel())
        receive("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"cancelled"}}""")
        assertFalse(wire.busy)
    }
    @Test fun hostedSessionResumesWithoutDispatchingAnotherPrompt() {
        for(before in listOf(true,false)){
            val host=AgentWire("D:/work",AgentSpec.CODEX)
            val init=host.init().trim().lines()
            assertEquals("attach",JSONObject(init.first()).getString("pangdu"))
            assertEquals("initialize",JSONObject(init.last()).getString("method"))
            fun accept(text:String){host.receive(text){}}
            accept("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""")
            val info="""{"pangdu":"attached","resumed":true,"busy":true,"promptId":9}"""
            val session="""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}"""
            accept(if(before) info else session)
            assertFalse(host.ready)
            accept(if(before) session else info)
            assertTrue(host.ready && host.busy)
            accept("""{"jsonrpc":"2.0","id":9,"result":{"stopReason":"end_turn"}}""")
            assertEquals(10,message(host.prompt("下一条")).getInt("id"))
            assertEquals("stop",JSONObject(host.endHosted().trim().lines().last()).getString("pangdu"))
        }
    }
    @Test fun inventoryIsAnAllowListAndDoesNotRunRemoteText(){
        val row="""{"agents":[{"id":"CODEX","version":"1.2"},{"id":"OTHER","version":"exec"},{"id":"CLAUDE","version":"not a version"}]}"""
        assertEquals(mapOf(AgentSpec.CODEX to "1.2",AgentSpec.CLAUDE to ""),installedAgents(row))
    }
    @Test fun hostedLaunchAndWorkspaceShareFixedCommandsAndNeverFallBackToDirectMode() {
        assertEquals(".\\pangdu-link.exe --acp", hostedAgentProgram())
        assertEquals(".\\pangdu-link.exe --acp-2", hostedAgentProgram(2))
        for (agent in AgentSpec.entries) {
            assertEquals(hostedAgentProgram(1), agentProgram(agent, true))
            assertEquals(hostedAgentProgram(2), agentProgram(agent, true, 2))
            assertThrows(IllegalArgumentException::class.java) { agentProgram(agent, false, 2) }
            if (agent.hostedOnly) assertThrows(IllegalArgumentException::class.java) { agentProgram(agent) }
            else assertEquals(agent.command, agentProgram(agent))
        }
        assertThrows(IllegalArgumentException::class.java) { AgentWire("D:/work", slot = 2) }
        for (invalid in listOf(Int.MIN_VALUE, -1, 0, 3, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { hostedAgentProgram(invalid) }
            assertThrows(IllegalArgumentException::class.java) { agentProgram(AgentSpec.CODEX, false, invalid) }
            assertThrows(IllegalArgumentException::class.java) { AgentWire("D:/work", AgentSpec.CODEX, slot = invalid) }
        }
    }

    @Test fun hostedHandshakeRejectsWrongMissingAndCoercedSlotsBeforeBecomingReady() {
        val grant = "a".repeat(32)
        for (slot in 1..2) for (actual in listOf(null, "1", "2", "0", "3", "null", "2.0", "\"2\"", "true")) {
            val host = AgentWire("D:/work", AgentSpec.CODEX, grant, slot)
            val hello = JSONObject(host.init().lineSequence().first())
            assertFalse(hello.has("slot"))
            assertEquals(grant, hello.getString("resumeInstance"))
            host.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""") {}
            host.receive("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}""") {}
            val suffix = if (actual == null) "" else ",\"slot\":$actual"
            val response = """{"pangdu":"attached","instance":"$grant","resumed":true,"busy":false,"promptId":7$suffix}"""
            assertEquals("", host.receive(response) {})
            val correct = actual == slot.toString() || (actual == null && slot == 1)
            assertEquals("slot $slot <- $actual", correct, host.ready)
            assertEquals(!correct, host.failed)
            if (!correct) {
                assertNull(host.instance)
                assertNull(host.pending)
                assertTrue(host.connectionIssue.isNotBlank())
                assertThrows(IllegalArgumentException::class.java) { host.prompt("禁止换槽") }
                host.receive("""{"pangdu":"attached","slot":$slot,"instance":"$grant","resumed":true,"busy":false,"promptId":7}""") {}
                assertFalse(host.ready)
            }
        }
    }
    @Test fun badFramesAndInvalidDirectoriesFailClosed() {
        for (cwd in listOf("", "relative", "/ok\nline", "/" + "a".repeat(500))) {
            assertThrows(IllegalArgumentException::class.java) { AgentWire(cwd).init() }
        }
        assertThrows(JSONException::class.java) { receive("{") }
        assertThrows(IllegalArgumentException::class.java) { receive("x".repeat(1048577)) }
        val invalid = AgentWire("/Documents")
        invalid.init()
        assertThrows(IllegalArgumentException::class.java) {
            invalid.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":2}}""") {}
        }
        assertFalse(invalid.ready)
        ready()
        assertThrows(IllegalArgumentException::class.java) { wire.prompt(" ") }
        assertThrows(IllegalArgumentException::class.java) { wire.prompt("a".repeat(16001)) }
        assertFalse(wire.busy)
        wire.prompt("查看")
        assertThrows(JSONException::class.java) {
            receive("""{"jsonrpc":"2.0","method":"session/request_permission","id":7,"params":{"sessionId":"s","toolCall":{},"options":{}}}""")
        }
        assertNull(wire.pending)
    }
}
