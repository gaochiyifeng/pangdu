package cn.pocket.assistant.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentWireReplayTest {
    private val grant = "b".repeat(32)
    private val screen = StringBuilder()
    private val session = """{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}"""

    private fun AgentWire.accept(message: JSONObject) {
        assertEquals("", receiveParsed(message) { screen.append(it) })
    }

    private fun attached(outcome: String, total: Int = 0, earlier: Int = 0) = JSONObject()
        .put("pangdu", "attached").put("instance", grant).put("resultV1", true)
        .put("resumed", true).put("busy", outcome == "busy").put("promptId", if (outcome == "idle") 2 else 7)
        .put("replayCount", total).put("previousCount", earlier).put("outcome", outcome)

    private fun connect(frame: JSONObject, sessionFirst: Boolean = true): AgentWire {
        screen.clear()
        val wire = AgentWire("D:/work", AgentSpec.CODEX_CLI, grant)
        val hello = JSONObject(wire.init().lineSequence().first())
        assertEquals(grant, hello.getString("resumeInstance"))
        assertTrue(hello.getBoolean("resultV1"))
        assertFalse(hello.has("replayCount"))
        wire.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""") {}
        if (sessionFirst) wire.accept(JSONObject(session))
        wire.accept(frame)
        if (!sessionFirst) {
            assertFalse(wire.ready)
            wire.accept(JSONObject(session))
        }
        return wire
    }

    private fun AgentWire.chunk(text: String, sid: String = "s", type: String = "text") {
        val update = JSONObject().put("sessionUpdate", "agent_message_chunk")
            .put("content", JSONObject().put("type", type).put("text", text))
        accept(JSONObject().put("jsonrpc", "2.0").put("method", "session/update")
            .put("params", JSONObject().put("sessionId", sid).put("update", update)))
    }

    private fun AgentWire.finish(id: Int) = accept(JSONObject().put("jsonrpc", "2.0").put("id", id)
        .put("result", JSONObject().put("stopReason", "end_turn")))

    private fun AgentWire.metadata(id: Int = 7) = accept(JSONObject().put("pangdu", "result")
        .put("instance", grant).put("promptId", id).put("bytes", 9).put("sha256", "c".repeat(64)))

    @Test fun runningTurnUsesOnlyCurrentReplayAndSubsequentLiveText() {
        for (first in listOf(true, false)) {
            val wire = connect(attached("busy", 4, 2), first)
            assertTrue(wire.busy)
            assertFalse(wire.ready)
            wire.chunk("其他会话", "wrong")
            wire.chunk("旧".repeat(4200))
            wire.chunk("旧乙")
            assertEquals("", wire.reply)
            wire.chunk("不显示", type = "image")
            assertFalse(wire.ready)
            wire.chunk("当前")
            assertTrue(wire.ready && wire.busy)
            assertTrue(screen.contains("旧乙当前"))
            assertFalse(screen.contains("其他会话") || screen.contains("不显示"))
            wire.chunk("后续")
            wire.finish(7)
            assertTrue(wire.completed)
            assertEquals("当前后续", wire.reply)
            wire.metadata()
            assertNotNull(wire.report)
        }
    }

    @Test fun finishedHistoryStaysOutOfChatButCanStillBeDownloaded() {
        for (count in listOf(0, 1, 100)) {
            val wire = connect(attached("completed", count, count / 2))
            repeat(count) {
                assertFalse(wire.ready)
                assertThrows(IllegalArgumentException::class.java) { wire.prompt("提前发送") }
                wire.metadata()
                assertNull(wire.report)
                wire.chunk("已完成")
            }
            assertTrue(wire.ready && !wire.busy)
            assertFalse(wire.completed)
            assertEquals("", wire.reply)
            wire.metadata(6)
            assertNull(wire.report)
            wire.metadata()
            assertEquals(7, wire.report!!.promptId)
            assertEquals(8, JSONObject(wire.prompt("新任务")).getInt("id"))
            wire.metadata()
            assertNull(wire.report)
            wire.chunk("新内容")
            wire.finish(8)
            assertEquals("新内容", wire.reply)
        }
    }

    @Test fun restoredErrorsShowOnlyFixedHintAfterHistoryAndNeverRestorePreviousReport() {
        for ((outcome, hint) in listOf("cancelled" to "上次任务已取消", "CLI_LOGIN_REQUIRED" to "在电脑上登录",
            "CLI_SHELL_REQUIRED" to "Git for Windows", "CLI_UNAVAILABLE" to "程序版本", "failed" to "请求未完成", "private-diagnostic" to "请求未完成")) {
            for (total in listOf(0, 2)) {
                val wire = connect(attached(outcome, total, total))
                repeat(total) {
                    assertFalse(screen.contains(hint))
                    assertFalse(wire.ready)
                    wire.chunk("历史文字")
                }
                assertTrue(screen.indexOf(hint) > screen.lastIndexOf("历史文字"))
                assertFalse(screen.contains("private-diagnostic"))
                assertTrue(wire.ready && !wire.failed && !wire.busy && !wire.completed)
                wire.metadata(6)
                wire.metadata()
                assertNull(wire.report)
                assertEquals("", wire.reply)
                wire.prompt("重试")
                wire.chunk("已恢复")
                wire.finish(8)
                wire.metadata(8)
                assertEquals(8, wire.report!!.promptId)
            }
        }
    }

    @Test fun idleAndRunningWithOnlyOlderChunksAcceptTheCorrectNextTurn() {
        val idle = connect(attached("idle"))
        assertTrue(idle.ready && !idle.busy && !idle.completed)
        assertEquals(3, JSONObject(idle.prompt("第一条")).getInt("id"))
        val wire = connect(attached("busy", 1, 1))
        wire.chunk("上轮")
        assertEquals("", wire.reply)
        wire.chunk("本轮")
        assertEquals("本轮", wire.reply)
        wire.cancel()
        wire.finish(7)
        wire.metadata()
        assertFalse(wire.completed)
        assertNull(wire.report)
    }

    @Test fun invalidOrIncompleteMetadataCannotOpenTheInputOrRestoreAReport() {
        val invalid = listOf(
            attached("completed").put("replayCount", 101),
            attached("completed").put("replayCount", -1),
            attached("completed").put("replayCount", "0"),
            attached("completed").put("previousCount", 0.0),
            attached("completed").put("previousCount", 1),
            attached("completed").put("previousCount", -1),
            attached("completed").apply { remove("outcome") },
            attached("completed").apply { remove("previousCount") },
            attached("completed").apply { remove("replayCount") },
            attached("completed").put("outcome", JSONObject.NULL),
            attached("completed").put("busy", true),
            attached("busy").put("busy", false),
            attached("idle", 1),
            attached("failed").put("promptId", 2),
            attached("completed").put("resultV1", false)
        )
        for (frame in invalid) {
            val wire = connect(frame)
            assertTrue(wire.failed && !wire.ready && !wire.busy)
            wire.metadata()
            assertNull(wire.report)
            assertThrows(IllegalArgumentException::class.java) { wire.prompt("禁止发送") }
        }
        val short = connect(attached("busy", 2))
        short.chunk("未完整回放")
        short.finish(7)
        assertTrue(short.failed && !short.ready && !short.completed)
        assertEquals("", short.reply)
    }

    @Test fun legacyHostKeepsDisplayAndReportCompatibilityWithoutSharingMixedHistory() {
        fun legacy(outcome: String) = attached(outcome).apply {
            remove("replayCount")
            remove("previousCount")
            remove("outcome")
        }
        val previous = connect(legacy("completed"))
        previous.metadata()
        assertNotNull(previous.report)
        val wire = connect(legacy("busy"))
        assertTrue(wire.ready && wire.busy)
        wire.chunk("旧版历史")
        wire.finish(7)
        assertTrue(screen.contains("旧版历史"))
        assertEquals("", wire.reply)
        wire.prompt("新任务")
        wire.chunk("新答复")
        assertEquals("新答复", wire.reply)
    }
}
