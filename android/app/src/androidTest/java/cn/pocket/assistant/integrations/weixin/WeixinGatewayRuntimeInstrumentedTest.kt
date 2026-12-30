package cn.pocket.assistant.integrations.weixin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** In-memory synthetic binding and transport only. Never opens a socket or touches user credentials. */
@RunWith(AndroidJUnit4::class)
class WeixinGatewayRuntimeInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val originalHandler = WeixinGatewayController.messageHandler
    private val environment = FakeDependencies()
    private val runtimes = mutableListOf<WeixinGatewayRuntime>()
    private val tasks = CopyOnWriteArrayList<WeixinGatewayTask>()

    @After fun cleanup() = runBlocking {
        withContext(Dispatchers.Main) {
            runtimes.forEach { it.close(notifyService = false) }
            WeixinGatewayController.messageHandler = originalHandler
        }
    }
    private suspend fun start() {
        withContext(Dispatchers.Main) {
            val runtime = WeixinGatewayRuntime(context, "synthetic-weixin", {}, environment)
            runtimes += runtime
            WeixinGatewayController.attach(runtime)
            runtime.start()
        }
        eventually { WeixinGatewayController.state.value.listening && environment.polls >= runtimes.size }
    }
    private fun message(id: String, text: String = "合成问题", sender: String = "owner") =
        WeixinMessage(id, sender, text, "original-context-$id", environment.now())
    private suspend fun deliver(vararg messages: WeixinMessage) = environment.inbound.send(WeixinUpdates(messages.toList(), "cursor-${messages.lastOrNull()?.id.orEmpty()}", 35000))
    private suspend fun eventually(condition: () -> Boolean) = withTimeout(6000) { while (!condition()) delay(20) }

    @Test fun syntheticBindingOwnerTextHandlerAndOriginalContextReplyCompleteLocally() = runBlocking {
        WeixinGatewayController.messageHandler = {
            assertTrue(environment.record!!.seen.containsKey("request"))
            tasks += it
            "合成模型回答"
        }
        start()
        assertFalse(WeixinGatewayController.state.value.phoneControlAllowed)
        deliver(message("stranger", sender = "other"), message("request", "解释一个概念"))
        eventually { environment.replies.size == 1 && environment.record!!.cursor == "cursor-request" }
        assertEquals(1, tasks.size)
        assertEquals("解释一个概念", tasks.single().text)
        assertFalse(tasks.single().allowPhoneControl)
        val reply = environment.replies.single()
        assertEquals("owner", reply.account.ownerId)
        assertEquals("original-context-request", reply.message.contextToken)
        assertEquals("合成模型回答", reply.text)
        assertFalse(environment.record!!.seen.containsKey("stranger"))
        assertEquals("cursor-request", environment.record!!.cursor)
    }

    @Test fun durableReplayRecordSurvivesRestartAndOldOrDuplicateMessagesNeverExecute() = runBlocking {
        WeixinGatewayController.messageHandler = { tasks += it; "ok" }
        start()
        deliver(message("once"))
        eventually { environment.replies.size == 1 }
        withContext(Dispatchers.Main) { runtimes.last().close(notifyService = false) }
        start()
        deliver(message("once"), message("old").copy(createdAt = environment.now() - 120001))
        eventually { environment.record!!.cursor == "cursor-old" }
        assertEquals(1, tasks.size)
        assertEquals(1, environment.replies.size)
        assertTrue(environment.record!!.seen.containsKey("once"))
    }

    @Test fun revokedPhoneScopeCancelsOnlyCurrentRemoteHandlerAndNewTasksReceiveFalse() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        WeixinGatewayController.messageHandler = {
            tasks += it
            if (it.text == "long") try { awaitCancellation() } finally { cancelled.complete(Unit) }
            "after-revoke"
        }
        start()
        withContext(Dispatchers.Main) { runtimes.last().setPhoneControlAllowed(true) }
        deliver(message("long-task", "long"))
        eventually { tasks.size == 1 }
        assertTrue(tasks.single().allowPhoneControl)
        withContext(Dispatchers.Main) { runtimes.last().setPhoneControlAllowed(false) }
        withTimeout(3000) { cancelled.await() }
        assertFalse(environment.record!!.allowPhoneControl)
        deliver(message("next"))
        eventually { environment.replies.size == 1 }
        assertFalse(tasks.last().allowPhoneControl)
        assertEquals("next", environment.replies.single().message.id)
        assertFalse(WeixinGatewayController.state.value.busy)
    }

    @Test fun ownerExactStopCancelsPendingTaskAndRepliesToItsOwnContextOnce() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        WeixinGatewayController.messageHandler = {
            tasks += it
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        start()
        deliver(message("long-task"))
        eventually { tasks.size == 1 }
        deliver(message("stranger-stop", "/stop", "other"))
        eventually { environment.record!!.cursor == "cursor-stranger-stop" }
        assertFalse(cancelled.isCompleted)
        deliver(message("owner-stop", "/stop"))
        withTimeout(3000) { cancelled.await() }
        eventually { environment.replies.size == 1 }
        assertEquals("owner-stop", environment.replies.single().message.id)
        assertEquals("original-context-owner-stop", environment.replies.single().message.contextToken)
        assertFalse(WeixinGatewayController.state.value.busy)
        deliver(message("owner-stop", "/stop"))
        eventually { environment.polls >= 5 }
        assertEquals(1, environment.replies.size)
        assertEquals(1, tasks.size)
    }

    @Test fun stoppingRuntimeCancelsPollingAndPendingHandlerWithoutLateReply() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        WeixinGatewayController.messageHandler = { tasks += it; try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        start()
        deliver(message("pending"))
        eventually { tasks.size == 1 && environment.polls >= 2 }
        withContext(Dispatchers.Main) { runtimes.last().close(notifyService = false) }
        withTimeout(3000) { cancelled.await() }
        eventually { environment.cancelledPolls > 0 }
        assertTrue(environment.replies.isEmpty())
        assertFalse(WeixinGatewayController.state.value.listening)
    }

    @Test fun failedDurableWriteStopsBeforeAnyHandlerOrReply() = runBlocking {
        WeixinGatewayController.messageHandler = { tasks += it; "must not execute" }
        start()
        environment.failSave = true
        deliver(message("disk-failure"))
        eventually { !WeixinGatewayController.state.value.listening }
        assertTrue(tasks.isEmpty())
        assertTrue(environment.replies.isEmpty())
        assertFalse(environment.record!!.seen.containsKey("disk-failure"))
    }

    @Test fun unknownSendResultIsNotRetriedOrReportedAsDelivered() = runBlocking {
        WeixinGatewayController.messageHandler = { tasks += it; "result" }
        environment.failReply = true
        start()
        deliver(message("unknown"))
        eventually { environment.replies.size == 1 && !WeixinGatewayController.state.value.busy }
        assertTrue(WeixinGatewayController.state.value.lastDeliveryNotice.contains("未知"))
        deliver(message("unknown"))
        eventually { environment.polls >= 3 }
        assertTrue(WeixinGatewayController.state.value.online)
        assertTrue(WeixinGatewayController.state.value.lastDeliveryNotice.contains("未知"))
        assertEquals(1, tasks.size)
        assertEquals(1, environment.replies.size)
    }

    @Test fun localFailureDoesNotClaimAnAttemptAndExplicitRejectionDoesNotClaimDelivery() = runBlocking {
        WeixinGatewayController.messageHandler = { error("synthetic handler failure") }
        start()
        deliver(message("local-failure"))
        eventually { WeixinGatewayController.state.value.lastDeliveryNotice.contains("未提交") }
        assertTrue(environment.replies.isEmpty())
        WeixinGatewayController.messageHandler = { "synthetic reply" }
        environment.rejectReply = true
        deliver(message("rejected"))
        eventually { WeixinGatewayController.state.value.lastDeliveryNotice.contains("拒绝") }
        assertEquals(1, environment.replies.size)
        assertFalse(WeixinGatewayController.state.value.lastDeliveryNotice.contains("private-diagnostic"))
        environment.rejectReply = false
        deliver(message("accepted"))
        eventually { WeixinGatewayController.state.value.lastDeliveryNotice.contains("平台已接受") }
        assertTrue(WeixinGatewayController.state.value.lastDeliveryNotice.contains("无法确认"))
        assertEquals(2, environment.replies.size)
    }

    private data class Reply(val account: WeixinAccount, val message: WeixinMessage, val text: String)
    private class FakeDependencies : WeixinGatewayDependencies {
        @Volatile var record: WeixinRecord? = WeixinStoreCodec.decode(WeixinStoreCodec.encode(WeixinRecord(
            WeixinAccount("synthetic-not-a-real-token", WeixinProtocol.BASE_URL, "synthetic-bot", "owner"))))
        val inbound = Channel<WeixinUpdates>(Channel.UNLIMITED)
        val replies = CopyOnWriteArrayList<Reply>()
        @Volatile var polls = 0
        @Volatile var cancelledPolls = 0
        @Volatile var failSave = false
        @Volatile var failReply = false
        @Volatile var rejectReply = false
        private val time = System.currentTimeMillis()
        override fun now() = time
        override fun load() = record
        override fun save(record: WeixinRecord) {
            check(!failSave) { "synthetic storage failure" }
            this.record = WeixinStoreCodec.decode(WeixinStoreCodec.encode(record))
        }
        override suspend fun updates(account: WeixinAccount, cursor: String, timeoutMs: Long): WeixinUpdates {
            polls++
            try { return inbound.receive() }
            catch (e: kotlinx.coroutines.CancellationException) { cancelledPolls++; throw e }
        }
        override suspend fun reply(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String) {
            WeixinProtocol.send(account, message, text, clientId)
            replies += Reply(account, message, text)
            if (rejectReply) throw WeixinApiException(123456, "private-diagnostic")
            if (failReply) throw IOException("synthetic unknown delivery")
        }
    }
}
