package cn.pocket.assistant.pc

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.StateJson
import cn.pocket.assistant.tasks.traceArgs
import cn.pocket.assistant.tasks.computerTraceOutcome
import cn.pocket.assistant.tasks.traceApproval
import cn.pocket.assistant.tasks.traceOutput
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PcRequestsTest {
    private var time = 10L
    private val inbox = PcRequestStore { time }
    private val pc = Computer(name = "书房电脑", host = "192.0.2.52", altHost = "spare.example",
        user = "fixture-user", fingerprint = Computer.fingerprint(byteArrayOf(1, 2, 3)))
    private fun args(prompt: String = "请汇总测试结果") = JSONObject()
        .put("pc", pc.id).put("dir", "D:\\项目文件夹").put("agent", "CODEX").put("prompt", prompt)
    private fun call(name: String, payload: JSONObject, key: String = "chat-a", local: Boolean = true,
        computers: List<Computer> = listOf(pc)) = JSONObject(
        inbox.execute(ToolCall("fixture", name, payload.toString()), key, local, computers))
    private fun propose(text: String = "请汇总测试结果", key: String = "chat-a") =
        call("pc_run_agent", args(text), key).getString("session")
    private fun status(session: String, key: String = "chat-a") =
        call("pc_agent_status", JSONObject().put("session", session), key)

    @Test fun chatReceiptsNeverAuthorizeEitherSlotOrCountAProposalAsCompletion() {
        val first = call("pc_run_agent", args())
        val second = call("pc_run_agent", args("独立检查").put("slot", 2))
        val id = second.getString("session")
        assertEquals("", traceApproval(first))
        assertEquals("waiting_user", computerTraceOutcome("pc_run_agent", first))
        assertEquals("waiting_user", computerTraceOutcome("pc_run_agent", second))
        assertEquals("waiting_user", computerTraceOutcome("pc_agent_status", status(id)))
        assertEquals("failed", computerTraceOutcome("pc_agent_status", status(id, "chat-b")))
        assertEquals(2, inbox.pending().size)
        assertTrue(inbox.reject(first.getString("session"), 1))
        assertEquals("failed", computerTraceOutcome("pc_agent_status", status(first.getString("session"))))
        assertNull(inbox.claim(id, 1))
        assertNotNull(inbox.claim(id, 2))
        assertEquals("pc_running", computerTraceOutcome("pc_agent_status", status(id)))
        assertTrue(inbox.finish(id, true, slot = 2))
        assertEquals("done", computerTraceOutcome("pc_agent_status", status(id)))
        val failed = propose("另一任务")
        assertNotNull(inbox.claim(failed))
        assertTrue(inbox.finish(failed, false))
        assertEquals("failed", computerTraceOutcome("pc_agent_status", status(failed)))
        assertEquals("waiting", traceApproval(JSONObject().put("code", "approval_required")))
        assertNull(computerTraceOutcome("pc_list", first))
    }

    @Test fun pendingArgumentsAndRawProviderCopiesAreNotRestoredFromHistory() {
        val call = ToolCall("fixture", "pc_run_agent", args("测试待办内容").toString())
        val turn = Turn("assistant", "", listOf(call), native = "测试待办原始副本")
        val state = StoredState(sessions = mapOf("chat-a" to listOf(turn)))
        val encoded = StateJson.encode(state)
        assertFalse(encoded.contains("测试待办"))
        val restored = StateJson.decode(encoded).sessions.getValue("chat-a").single()
        assertEquals("{}", restored.toolCalls.single().arguments)
        assertNull(restored.native)
    }

    @Test fun onlyPinnedDevicesAreListedAndTheyDoNotExposeConnectionDetails() {
        val hidden = listOf(pc.copy(user = ""), pc.copy(fingerprint = ""))
        val empty = call("pc_list", JSONObject(), computers = hidden)
        assertEquals(0, empty.getJSONArray("computers").length())
        assertFalse(call("pc_run_agent", args(), computers = hidden).getBoolean("ok"))
        inbox.installed(pc.id, setOf(AgentSpec.CODEX))
        val list = call("pc_list", JSONObject(), computers = listOf(pc) + hidden)
        assertEquals(1, list.getJSONArray("computers").length())
        val item = list.getJSONArray("computers").getJSONObject(0)
        assertEquals("CODEX", item.getJSONArray("agents").getString(0))
        for (secret in listOf(pc.host, pc.altHost, pc.user, pc.fingerprint))
            assertFalse(list.toString().contains(secret))
        assertFalse(call("pc_run_agent", args().put("agent", "QWEN")).getBoolean("ok"))
        time += 15 * 60_000
        assertFalse(call("pc_list", JSONObject()).getJSONArray("computers").getJSONObject(0).has("agents"))
    }

    @Test fun remoteSourcesAndInjectedFieldsCannotCreateOrReadTasks() {
        assertFalse(call("pc_run_agent", args(), local = false).getBoolean("ok"))
        assertFalse(call("pc_list", JSONObject(), key = "conversation::weixin-fixture").getBoolean("ok"))
        assertFalse(call("pc_run_agent", args(), key = "conversation::feishu-fixture").getBoolean("ok"))
        for (invalid in listOf(args().put("approve", true), args().put("agent", "not-an-agent"),
            args().put("shareResult", "true"), args().put("prompt", 123), args().put("dir", "..\\test"),
            args().put("dir", "C:\\tmp\\..\\here"), args().put("dir", "\\\\example\\share"),
            args("隐藏\u202e方向"), args("password: fixture"), args("a".repeat(16001))))
            assertFalse(call("pc_run_agent", invalid).getBoolean("ok"))
        assertTrue(inbox.pending().isEmpty())
        val id = propose()
        assertFalse(call("pc_agent_status", JSONObject().put("session", id), local = false).getBoolean("ok"))
        assertFalse(status(id, "chat-b").getBoolean("ok"))
    }

    @Test fun sameTaskDeduplicatesAndRequiresExactDeviceAndExplicitSingleClaim() {
        val id = propose()
        assertEquals(id, propose())
        assertEquals(1, inbox.pending(pc.id).size)
        val request = inbox.pending().single()
        assertTrue(request.matches(pc))
        for (changed in listOf(pc.copy(user = "other"), pc.copy(host = "another.example"), pc.copy(port = 123),
            pc.copy(fingerprint = ""), pc.copy(altHost = "new.example"), pc.copy(id = "new"), pc.copy(pairedPhone = "a".repeat(64))))
            assertFalse(request.matches(changed))
        assertFalse(inbox.finish(id, true))
        val start = CountDownLatch(1)
        val claimed = AtomicInteger()
        val workers = List(8) { thread { start.await(); if (inbox.claim(id) != null) claimed.incrementAndGet() } }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(1, claimed.get())
        assertTrue(inbox.pending().isEmpty())
        assertFalse(inbox.reject(id))
        assertTrue(inbox.finish(id, true, "不允许分享"))
        assertFalse(inbox.finish(id, true, "覆盖", true))
        assertFalse(status(id).has("reply"))
    }

    @Test fun onlyReviewedReplyReachesItsOriginatingConversation() {
        val id = propose()
        assertNotNull(inbox.claim(id))
        assertTrue(inbox.finish(id, true, "仅本次回复", shareResult = true))
        val response = status(id)
        assertEquals("仅本次回复", response.getString("reply"))
        assertFalse(traceOutput(response.toString()).contains("仅本次回复"))
        assertFalse(traceArgs("pc_run_agent", args().toString()).contains("项目文件夹"))
        assertFalse(status(id, "chat-b").has("reply"))
        val next = propose("只做汇总")
        assertNotNull(inbox.claim(next))
        assertTrue(inbox.finish(next, true, "API_KEY: fixture", shareResult = true))
        assertFalse(status(next).has("reply"))
        inbox.discardConversation("chat-a")
        assertFalse(status(id).getBoolean("ok"))
    }

    @Test fun limitsExpiryRejectAndForgettingCloseAllReplayPaths() {
        val id = propose()
        assertTrue(inbox.reject(id))
        assertNull(inbox.claim(id))
        assertEquals("rejected", status(id).getString("state"))
        val entries = List(4) { propose("任务 $it") }
        assertFalse(call("pc_run_agent", args("额外任务")).getBoolean("ok"))
        val other = propose("任务 0", "chat-b")
        assertNotEquals(entries.first(), other)
        time += 5 * 60_000
        assertNull(inbox.claim(other))
        assertTrue(inbox.pending().isEmpty())
        repeat(31) { propose("有界请求 $it", "group-$it") }
        assertFalse(call("pc_run_agent", args("超出总量"), key = "last").getBoolean("ok"))
        inbox.forget(pc.id)
        assertTrue(inbox.pending().isEmpty())
        assertFalse(status(id).getBoolean("ok"))
    }

    @Test fun twoSlotsRejectMismatchedApprovalsAndOnlyReturnReviewedResultsToTheirOrigin() {
        val first = propose("只读甲")
        val second = call("pc_run_agent", args("只读乙").put("agent", "CLAUDE_CLI")
            .put("dir", "D:\\其他项目").put("slot", 2), key = "chat-b").getString("session")
        assertEquals(listOf(1, 2), inbox.pending(pc.id).map { it.slot })
        assertNull(inbox.claim(second))
        assertNull(inbox.claim(first, 2))
        assertFalse(inbox.reject(first, 2))
        assertFalse(inbox.reject(second, 1))
        assertEquals("waiting", status(first).getString("state"))
        assertEquals(2, inbox.claim(second, 2)!!.slot)
        assertNotNull(inbox.claim(first))
        assertFalse(inbox.finish(first, true, "wrong", true, 2))
        assertFalse(inbox.finish(second, true, "wrong", true))
        assertTrue(inbox.finish(second, true, "PRIVATE-BETA", false, 2))
        assertEquals("running", status(first).getString("state"))
        assertTrue(inbox.finish(first, true, "已确认分享", true))
        assertEquals("已确认分享", status(first).getString("reply"))
        assertFalse(status(first,"chat-b").getBoolean("ok"))
        assertFalse(status(second).getBoolean("ok"))
        assertFalse(status(second,"chat-b").has("reply"))
        assertFalse(status(second,"chat-b").toString().contains("PRIVATE-BETA"))
        assertEquals(2, status(second,"chat-b").getInt("slot"))
    }

    @Test fun secondSlotIsStrictlyTypedAndCannotBypassDuplicateOrSecretGuards() {
        for (slot in listOf(0,3,-1,"2",true,JSONObject.NULL,2.5,4294967298L))
            assertFalse(call("pc_run_agent", args().put("slot",slot)).getBoolean("ok"))
        assertTrue(inbox.pending().isEmpty())
        val payload = args().put("slot", 2)
        val second = call("pc_run_agent", payload).getString("session")
        assertEquals(second,call("pc_run_agent", payload).getString("session"))
        assertFalse(call("pc_run_agent", args()).getBoolean("ok"))
        assertFalse(call("pc_run_agent", args("opaque").put("slot", 2).put("approve", true)).getBoolean("ok"))
        assertFalse(call("pc_run_agent", args("password=private").put("slot",2)).getBoolean("ok"))
        assertEquals(1, inbox.pending().size)
        assertTrue(inbox.reject(second, 2))
        assertNull(inbox.claim(second,2))
        val schema = PcChatTools.specs().single { it.name=="pc_run_agent" }.parameters
        assertFalse(schema.getJSONArray("required").toString().contains("slot"))
        assertEquals("[1,2]", schema.getJSONObject("properties").getJSONObject("slot").getJSONArray("enum").toString())
    }

    @Test fun simultaneousStopsAndForgetRemoveOnlyTheIntendedApprovals() {
        val a=propose("一")
        val b=call("pc_run_agent",args("二").put("slot",2),key="chat-b").getString("session")
        assertNotNull(inbox.claim(a))
        assertNotNull(inbox.claim(b,2))
        inbox.discardConversation("chat-a")
        assertFalse(inbox.finish(a,true,"旧回复",true))
        assertEquals("running",status(b,"chat-b").getString("state"))
        inbox.forget(pc.id)
        assertFalse(inbox.finish(b,true,"旧回复",true,2))
        assertFalse(status(b,"chat-b").getBoolean("ok"))
    }
}
