package cn.pocket.assistant.integrations.feishu

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationDeliveryState
import cn.pocket.assistant.integrations.IntegrationSendReceipt
import cn.pocket.assistant.integrations.IntegrationVerification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fake link and in-memory credentials only: no platform, user credentials, model, or phone tools. */
@RunWith(AndroidJUnit4::class)
class FeishuGatewayRuntimeInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val originalHandler = FeishuGatewayController.messageHandler
    private val runtimes = mutableListOf<FeishuGatewayRuntime>()
    private val environment = FakeDependencies()
    private val tasks = CopyOnWriteArrayList<FeishuGatewayTask>()

    @After fun cleanup(): Unit = runBlocking {
        environment.saveRelease?.countDown()
        withContext(Dispatchers.Main) { runtimes.forEach { it.close(notifyService = false) }; FeishuGatewayController.messageHandler = originalHandler }
    }
    private suspend fun launchRuntime() {
        withContext(Dispatchers.Main) {
            val runtime = FeishuGatewayRuntime(context, environment.connection.id, {}, environment)
            runtimes += runtime
            FeishuGatewayController.attach(runtime)
            runtime.start()
        }
    }
    private suspend fun start(): FakeLink {
        launchRuntime()
        return awaitConnection()
    }
    private suspend fun awaitConnection(): FakeLink {
        eventually { environment.links.size == runtimes.size && FeishuGatewayController.state.value.phase == FeishuGatewayPhase.ONLINE }
        return environment.links.last()
    }
    private suspend fun bind(link: FakeLink) {
        withContext(Dispatchers.Main) { FeishuGatewayController.beginBinding(environment.connection.id) }
        eventually { FeishuGatewayController.state.value.bindingCode == "ABCD2345" }
        assertTrue(link.deliver(event("om_bind", "绑定 ABCD2345")))
        eventually { FeishuGatewayController.state.value.boundSenderOpenId == "ou_owner" && link.replies.any { it.first == "om_bind" } }
        assertFalse(FeishuGatewayController.state.value.phoneControlAllowed)
    }
    private fun event(id: String, text: String = "测试文字", sender: String = "ou_owner") =
        FeishuInboundMessage("event-$id", id, "oc_private", "p2p", "text", text, sender, "user", environment.now())
    private suspend fun eventually(condition: () -> Boolean) = withTimeout(6000) { while (!condition()) delay(20) }

    @Test fun bindingInboundHandlerAndOriginalMessageReplyRunWithoutTouchingRealServices(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "合成模型回复" }
        val link = start()
        assertTrue(link.deliver(event("om_unbound")))
        assertTrue(tasks.isEmpty())
        assertTrue(link.replies.isEmpty())
        bind(link)
        assertTrue(link.deliver(event("om_request", "帮我解释概念")))
        eventually { link.replies.any { it.first == "om_request" } }
        assertEquals("合成模型回复", link.replies.single { it.first == "om_request" }.second)
        assertEquals(1, tasks.size)
        assertEquals("帮我解释概念", tasks.single().text)
        assertFalse(tasks.single().allowPhoneControl)
        assertTrue(environment.records.getValue(environment.connection.id).seenMessageIds.containsKey("om_request"))
    }

    @Test fun ackWaitsForDurableDedupAndRestartNeverExecutesSameMessageTwice(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "ok" }
        val link = start(); bind(link)
        environment.saveEntered = CountDownLatch(1); environment.saveRelease = CountDownLatch(1)
        val delivery = async { link.deliver(event("om_durable")) }
        assertTrue(withContext(Dispatchers.IO) { environment.saveEntered!!.await(3, TimeUnit.SECONDS) })
        assertFalse(delivery.isCompleted)
        assertTrue(tasks.isEmpty())
        environment.saveRelease!!.countDown()
        assertTrue(delivery.await())
        eventually { tasks.size == 1 && link.replies.any { it.first == "om_durable" } }
        withContext(Dispatchers.Main) { runtimes.last().close(notifyService = false) }
        environment.saveEntered = null; environment.saveRelease = null
        val restarted = start()
        assertTrue(restarted.deliver(event("om_durable")))
        delay(100)
        assertEquals(1, tasks.size)
        assertTrue(restarted.replies.isEmpty())
    }

    @Test fun revokedPermissionDuringDiskWriteCannotStartPreviouslyAdmittedTask(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "must not run" }
        val link = start(); bind(link)
        withContext(Dispatchers.Main) { FeishuGatewayController.setPhoneControlAllowed(environment.connection.id, true) }
        eventually { FeishuGatewayController.state.value.phoneControlAllowed }
        environment.saveEntered = CountDownLatch(1); environment.saveRelease = CountDownLatch(1)
        val delivery = async { link.deliver(event("om_revoke_during_save")) }
        assertTrue(withContext(Dispatchers.IO) { environment.saveEntered!!.await(3, TimeUnit.SECONDS) })
        withContext(Dispatchers.Main) { FeishuGatewayController.setPhoneControlAllowed(environment.connection.id, false) }
        environment.saveRelease!!.countDown()
        assertFalse(delivery.await())
        eventually { !FeishuGatewayController.state.value.phoneControlAllowed }
        assertTrue(tasks.isEmpty())
    }

    @Test fun disabledPhoneGrantSurvivesCloseAndReconnectDuringBlockedAdmission(): Unit = runBlocking {
        revokeAndReconnect(unbind = false)
    }

    @Test fun unbindSurvivesCloseAndReconnectDuringBlockedAdmission(): Unit = runBlocking {
        revokeAndReconnect(unbind = true)
    }

    private suspend fun revokeAndReconnect(unbind: Boolean) = coroutineScope {
        FeishuGatewayController.messageHandler = { tasks += it; "synthetic reply" }
        val old = start(); bind(old)
        val id = environment.connection.id
        withContext(Dispatchers.Main) { FeishuGatewayController.setPhoneControlAllowed(id, true) }
        eventually { FeishuGatewayController.state.value.phoneControlAllowed }
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        environment.saveEntered = entered; environment.saveRelease = release
        val original = event("om_pending_revoke")
        val delivery = async { old.deliver(original) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            withContext(Dispatchers.Main) {
                if (unbind) FeishuGatewayController.clearBinding(id)
                else FeishuGatewayController.setPhoneControlAllowed(id, false)
                runtimes.last().close(notifyService = false)
            }
            launchRuntime()
            assertEquals(1, environment.links.size)
            assertEquals(FeishuGatewayPhase.CONNECTING, FeishuGatewayController.state.value.phase)
        } finally { release.countDown() }
        val fresh = awaitConnection()
        assertFalse(withTimeout(3000) { delivery.await() })
        val saved = environment.records.getValue(id)
        assertFalse(saved.access.allowPhoneControl)
        assertFalse(FeishuGatewayController.state.value.phoneControlAllowed)
        assertEquals(if (unbind) null else "ou_owner", saved.access.senderOpenId)
        assertEquals(if (unbind) null else "oc_private", saved.access.boundChatId)
        assertTrue(saved.seenMessageIds.containsKey(original.messageId))
        assertTrue(saved.seenEventIds.containsKey(original.eventId))
        assertTrue(fresh.deliver(original))
        assertTrue(fresh.deliver(event("om_after_reconnect")))
        if (unbind) {
            assertNull(FeishuGatewayController.state.value.boundSenderOpenId)
            assertTrue(tasks.isEmpty())
            assertTrue(fresh.replies.isEmpty())
        } else {
            eventually { fresh.replies.any { it.first == "om_after_reconnect" } }
            assertEquals("om_after_reconnect", tasks.single().messageId)
            assertFalse(tasks.single().allowPhoneControl)
        }
    }

    @Test fun failedRevocationMustBeSavedBeforeTheSameConnectionCanResume(): Unit = runBlocking {
        val old = start(); bind(old)
        val id = environment.connection.id
        withContext(Dispatchers.Main) { FeishuGatewayController.setPhoneControlAllowed(id, true) }
        eventually { FeishuGatewayController.state.value.phoneControlAllowed }
        environment.failWrites = true
        withContext(Dispatchers.Main) { FeishuGatewayController.clearBinding(id) }
        eventually { old.closed && FeishuGatewayController.state.value.phase == FeishuGatewayPhase.ERROR }
        assertTrue(environment.records.getValue(id).access.allowPhoneControl)
        environment.failWrites = false
        start()
        assertNull(environment.records.getValue(id).access.senderOpenId)
        assertFalse(environment.records.getValue(id).access.allowPhoneControl)
        assertNull(FeishuGatewayController.state.value.boundSenderOpenId)
        assertFalse(FeishuGatewayController.state.value.phoneControlAllowed)
    }

    @Test fun aQueuedGrantCannotWritePhonePermissionAfterRevocation(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "must not run" }
        val link = start(); bind(link)
        val id = environment.connection.id
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        environment.saveEntered = entered; environment.saveRelease = release
        val admission = async { link.deliver(event("om_before_revoke")) }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
            withContext(Dispatchers.Main) {
                FeishuGatewayController.setPhoneControlAllowed(id, true)
                FeishuGatewayController.setPhoneControlAllowed(id, false)
            }
        } finally { release.countDown() }
        assertFalse(withTimeout(3000) { admission.await() })
        assertTrue(link.deliver(event("om_after_revoke_barrier", sender = "ou_other")))
        assertFalse(environment.everWroteGrant)
        assertFalse(environment.records.getValue(id).access.allowPhoneControl)
        assertTrue(tasks.isEmpty())
    }

    @Test fun cancelledAckCallbackCannotLaunchModelAfterSlowSaveCompletes(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "only after redelivery" }
        val link = start(); bind(link)
        environment.saveEntered = CountDownLatch(1); environment.saveRelease = CountDownLatch(1)
        val delivery = async { link.deliver(event("om_ack_timeout")) }
        assertTrue(withContext(Dispatchers.IO) { environment.saveEntered!!.await(3, TimeUnit.SECONDS) })
        delivery.cancelAndJoin()
        environment.saveRelease!!.countDown()
        // An ignored event is a barrier through the serialized admission queue.
        assertTrue(link.deliver(event("om_barrier", sender = "ou_other")))
        val record = environment.records.getValue(environment.connection.id)
        assertFalse(record.seenMessageIds.containsKey("om_ack_timeout"))
        assertFalse(record.seenEventIds.containsKey("event-om_ack_timeout"))
        assertTrue(tasks.isEmpty())
        assertFalse(link.replies.any { it.first == "om_ack_timeout" })
        assertTrue(link.deliver(event("om_ack_timeout")))
        eventually { link.replies.any { it.first == "om_ack_timeout" } }
        assertTrue(link.deliver(event("om_ack_timeout")))
        assertEquals(1, tasks.size)
    }

    @Test fun cancelledBindingCanBeRedeliveredWithSameCodeBeforeItExpires(): Unit = runBlocking {
        val link = start()
        withContext(Dispatchers.Main) { FeishuGatewayController.beginBinding(environment.connection.id) }
        eventually { FeishuGatewayController.state.value.bindingCode == "ABCD2345" }
        environment.saveEntered = CountDownLatch(1); environment.saveRelease = CountDownLatch(1)
        val challenge = event("om_bind_retry", "绑定 ABCD2345")
        val delivery = async { link.deliver(challenge) }
        assertTrue(withContext(Dispatchers.IO) { environment.saveEntered!!.await(3, TimeUnit.SECONDS) })
        delivery.cancelAndJoin()
        environment.saveRelease!!.countDown()
        assertTrue(link.deliver(event("om_barrier").copy(chatType = "group")))
        assertNull(environment.records.getValue(environment.connection.id).access.senderOpenId)
        assertTrue(link.replies.isEmpty())
        assertTrue(link.deliver(challenge))
        eventually { link.replies.any { it.first == "om_bind_retry" } }
        assertEquals("oc_private", environment.records.getValue(environment.connection.id).access.boundChatId)
    }

    @Test fun wrongChatAndReplayedEventIdNeverReachHandlerAfterRestart(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "synthetic" }
        val link = start(); bind(link)
        val original = event("om_original")
        assertTrue(link.deliver(original.copy(chatId = "oc_other")))
        assertTrue(link.deliver(original))
        eventually { link.replies.any { it.first == "om_original" } }
        withContext(Dispatchers.Main) { runtimes.last().close(notifyService = false) }
        val again = start()
        assertTrue(again.deliver(original.copy(messageId = "om_renamed")))
        assertTrue(again.deliver(original.copy(eventId = "event-renamed")))
        assertTrue(again.deliver(event("om_fresh")))
        eventually { again.replies.any { it.first == "om_fresh" } }
        assertEquals(listOf("om_original", "om_fresh"), tasks.map { it.messageId })
        assertEquals(listOf("om_fresh"), again.replies.map { it.first })
    }

    @Test fun ownerStopCommandCancelsOnlyThisHandlerAndRepliesBeforeAnyNewTask(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>(); val cancelled = CompletableDeferred<Unit>()
        FeishuGatewayController.messageHandler = { tasks += it; started.complete(Unit); try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        val link = start(); bind(link)
        assertTrue(link.deliver(event("om_long_task")))
        withTimeout(3000) { started.await() }
        assertTrue(link.deliver(event("om_intruder_stop", "/stop", "ou_intruder")))
        assertFalse(cancelled.isCompleted)
        assertTrue(link.deliver(event("om_owner_stop", "停止")))
        withTimeout(3000) { cancelled.await() }
        eventually { link.replies.any { it.first == "om_owner_stop" } }
        assertEquals(1, tasks.size)
        assertFalse(link.replies.any { it.first == "om_long_task" })
        assertTrue(link.replies.single { it.first == "om_owner_stop" }.second.contains("可能已生效"))
        assertFalse(FeishuGatewayController.state.value.busy)
    }

    @Test fun clearBindingAndGatewayStopCancelPendingHandlerWithoutSendingItsResult(): Unit = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        FeishuGatewayController.messageHandler = { tasks += it; try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        val link = start(); bind(link)
        assertTrue(link.deliver(event("om_waiting")))
        eventually { tasks.size == 1 }
        withContext(Dispatchers.Main) { FeishuGatewayController.clearBinding(environment.connection.id) }
        withTimeout(3000) { cancelled.await() }
        eventually { FeishuGatewayController.state.value.boundSenderOpenId == null }
        assertTrue(link.deliver(event("om_after_unbind")))
        assertEquals(1, tasks.size)
        assertFalse(link.replies.any { it.first == "om_waiting" })
        withContext(Dispatchers.Main) { runtimes.last().close(notifyService = false) }
        assertTrue(link.closed)
        assertEquals(FeishuGatewayPhase.STOPPED, FeishuGatewayController.state.value.phase)
    }

    @Test fun failedDedupSaveStopsBeforeHandlerAndDoesNotAcknowledgeExecution(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "must not run" }
        val link = start(); bind(link)
        environment.failWrites = true
        assertFalse(link.deliver(event("om_disk_failed")))
        eventually { FeishuGatewayController.state.value.phase == FeishuGatewayPhase.ERROR }
        assertTrue(tasks.isEmpty())
        assertTrue(link.closed)
    }

    @Test fun unknownDeliveryRemainsVisibleInsteadOfReportingSuccessfulReply(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "model completed" }
        val link = start(); bind(link)
        link.deliveryState = IntegrationDeliveryState.UNKNOWN
        assertTrue(link.deliver(event("om_unknown_reply")))
        eventually { link.replies.any { it.first == "om_unknown_reply" } && !FeishuGatewayController.state.value.busy }
        assertTrue(FeishuGatewayController.state.value.status.contains("未确认送达"))
        assertEquals(1, tasks.size)
        assertTrue(link.deliver(event("om_unknown_reply")))
        assertEquals(1, tasks.size)
    }

    @Test fun explicitRejectionAndAcceptanceAreReportedSeparatelyAndOnlyOnce(): Unit = runBlocking {
        FeishuGatewayController.messageHandler = { tasks += it; "model completed" }
        val link = start(); bind(link)
        link.deliveryState = IntegrationDeliveryState.FAILED
        assertTrue(link.deliver(event("om_rejected_reply")))
        eventually { !FeishuGatewayController.state.value.busy && FeishuGatewayController.state.value.status.contains("拒绝") }
        assertEquals(1, link.replies.count { it.first == "om_rejected_reply" })
        link.deliveryState = IntegrationDeliveryState.ACCEPTED_BY_PLATFORM
        assertTrue(link.deliver(event("om_accepted_reply")))
        eventually { !FeishuGatewayController.state.value.busy && FeishuGatewayController.state.value.status.contains("平台已接受") }
        assertTrue(FeishuGatewayController.state.value.status.contains("无法确认"))
        assertEquals(1, link.replies.count { it.first == "om_accepted_reply" })
    }

    private class FakeDependencies : FeishuGatewayDependencies {
        val connection = IntegrationConnection(id = "synthetic-feishu", platformId = "feishu", label = "合成测试连接", fields = mapOf("app_id" to "cli_fake", "app_secret" to "synthetic-only"))
            .let { it.verified(IntegrationVerification("feishu", it.fingerprint(), "synthetic test"), 1) }
        val links = CopyOnWriteArrayList<FakeLink>()
        @Volatile var records = emptyMap<String, FeishuGatewayRecord>()
        @Volatile var failWrites = false
        @Volatile var everWroteGrant = false
        @Volatile var saveEntered: CountDownLatch? = null
        @Volatile var saveRelease: CountDownLatch? = null
        private val time = System.currentTimeMillis()
        override fun now() = time
        override fun readConnection(connectionId: String) = connection.takeIf { it.id == connectionId }
        override fun readRecords() = records
        override fun writeRecords(records: Map<String, FeishuGatewayRecord>) {
            saveEntered?.countDown()
            saveRelease?.let { check(it.await(5, TimeUnit.SECONDS)) }
            check(!failWrites) { "synthetic save failure" }
            if (records[connection.id]?.access?.allowPhoneControl == true) everWroteGrant = true
            this.records = records.toMap()
        }
        override fun createLink(connection: IntegrationConnection): FeishuGatewayLink = FakeLink().also(links::add)
        override fun createSession(record: FeishuGatewayRecord) = FeishuGatewaySession(record) { "ABCD2345" }
    }
    private class FakeLink : FeishuGatewayLink {
        private lateinit var inbound: suspend (FeishuInboundMessage) -> Boolean
        val replies = CopyOnWriteArrayList<Pair<String, String>>()
        @Volatile var closed = false
        @Volatile var deliveryState = IntegrationDeliveryState.ACCEPTED_BY_PLATFORM
        override suspend fun run(onMessage: suspend (FeishuInboundMessage) -> Boolean, onState: (FeishuTransportState) -> Unit) {
            inbound = onMessage
            onState(FeishuTransportState(FeishuTransportPhase.ONLINE, "合成通道在线"))
            awaitCancellation()
        }
        suspend fun deliver(message: FeishuInboundMessage) = inbound(message)
        override suspend fun reply(messageId: String, text: String): IntegrationSendReceipt {
            check(!closed)
            replies += messageId to text
            return IntegrationSendReceipt(deliveryState, "synthetic-reply")
        }
        override fun close() { closed = true }
    }
}
