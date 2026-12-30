package cn.pocket.assistant.integrations

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.integrations.feishu.*
import cn.pocket.assistant.integrations.weixin.*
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
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android FGS/notifications, but only in-memory bindings, fake transport, and a suspended fake model. */
@RunWith(AndroidJUnit4::class)
class GatewayServiceLifecycleInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val oldFeishuFactory = FeishuGatewayService.runtimeFactoryForTests
    private val oldWeixinFactory = WeixinGatewayService.runtimeFactoryForTests
    private val oldFeishuHandler = FeishuGatewayController.messageHandler
    private val oldWeixinHandler = WeixinGatewayController.messageHandler
    private var feishuInjected = false
    private var weixinInjected = false

    @After fun cleanup() = runBlocking {
        if (!feishuInjected && !weixinInjected) return@runBlocking
        try {
            withContext(Dispatchers.Main) {
                if (feishuInjected) FeishuGatewayController.stop(context)
                if (weixinInjected) WeixinGatewayController.stop(context)
            }
            eventually { (!feishuInjected || notification(FEISHU_CHANNEL) == null) && (!weixinInjected || notification(WEIXIN_CHANNEL) == null) }
        } finally {
            withContext(Dispatchers.Main) {
                if (feishuInjected) {
                    FeishuGatewayService.runtimeFactoryForTests = oldFeishuFactory
                    FeishuGatewayController.messageHandler = oldFeishuHandler
                }
                if (weixinInjected) {
                    WeixinGatewayService.runtimeFactoryForTests = oldWeixinFactory
                    WeixinGatewayController.messageHandler = oldWeixinHandler
                }
            }
        }
    }
    private fun requireEmulator() {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk") || Build.MODEL.contains("Emulator")))
        assertTrue("The emulator harness must grant notification permission before this test.", notifications.areNotificationsEnabled())
    }
    private fun notification(channel: String) = notifications.activeNotifications.firstOrNull { it.notification.channelId == channel }?.notification
    private suspend fun eventually(condition: () -> Boolean) = withTimeout(8000) { while (!condition()) delay(25) }

    @Test fun feishuNotificationStopCancelsBusyHandlerAndRemovesForegroundNotification() = runBlocking {
        requireEmulator()
        val env = FakeFeishuDependencies()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) {
            feishuInjected = true
            FeishuGatewayService.runtimeFactoryForTests = { ctx, id, finished -> FeishuGatewayRuntime(ctx, id, finished, env) }
            FeishuGatewayController.messageHandler = { started.complete(Unit); try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { assertTrue(FeishuGatewayController.start(it, env.connection.id)) }
            eventually { FeishuGatewayController.state.value.phase == FeishuGatewayPhase.ONLINE && notification(FEISHU_CHANNEL) != null }
            assertTrue(notification(FEISHU_CHANNEL)!!.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
            assertTrue(env.link.deliver(FeishuInboundMessage("synthetic-event", "synthetic-message", "synthetic-private", "p2p", "text", "synthetic task", "ou_owner", "user", env.now())))
            withTimeout(3000) { started.await() }
            eventually { notification(FEISHU_CHANNEL)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.contains("正在处理") == true }
            val stop = notification(FEISHU_CHANNEL)!!.actions.single { it.title.toString() == "停止接收" }
            stop.actionIntent.send()
            withTimeout(3000) { cancelled.await() }
            eventually { env.link.closed && FeishuGatewayController.state.value.phase == FeishuGatewayPhase.STOPPED && notification(FEISHU_CHANNEL) == null }
            assertFalse(FeishuGatewayController.state.value.busy)
            assertEquals(0, env.link.replies)
            // Allow a late StateFlow collection to run; the removed notification must not be recreated.
            delay(200)
            assertNull(notification(FEISHU_CHANNEL))
        }
    }

    @Test fun weixinSystemServiceStopCancelsBusyHandlerWithoutRecreatingNotification() = runBlocking {
        requireEmulator()
        val env = FakeWeixinDependencies()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) {
            weixinInjected = true
            WeixinGatewayService.runtimeFactoryForTests = { ctx, id, finished -> WeixinGatewayRuntime(ctx, id, finished, env) }
            WeixinGatewayController.messageHandler = { started.complete(Unit); try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { WeixinGatewayController.start(it, "synthetic-weixin-service") }
            eventually { WeixinGatewayController.state.value.listening && notification(WEIXIN_CHANNEL) != null }
            assertTrue(notification(WEIXIN_CHANNEL)!!.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
            env.inbound.send(WeixinUpdates(listOf(WeixinMessage("synthetic-message", "owner", "synthetic task", "synthetic-context", env.now())), "synthetic-cursor", 35000))
            withTimeout(3000) { started.await() }
            eventually { notification(WEIXIN_CHANNEL)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.contains("正在处理") == true }
            // Exercise onDestroy directly, without calling Controller.stop before it.
            activity.onActivity { assertTrue(it.stopService(Intent(it, WeixinGatewayService::class.java))) }
            withTimeout(3000) { cancelled.await() }
            eventually { !WeixinGatewayController.state.value.listening && notification(WEIXIN_CHANNEL) == null }
            assertFalse(WeixinGatewayController.state.value.busy)
            assertEquals(0, env.replies)
            delay(200)
            assertNull(notification(WEIXIN_CHANNEL))
        }
    }

    private class FakeFeishuDependencies : FeishuGatewayDependencies {
        val connection = IntegrationConnection(id = "synthetic-feishu-service", platformId = "feishu", label = "synthetic",
            fields = mapOf("app_id" to "cli_synthetic", "app_secret" to "synthetic-only"))
            .let { it.verified(IntegrationVerification("feishu", it.fingerprint(), "synthetic"), 1) }
        private var records = mapOf(connection.id to FeishuGatewayRecord(FeishuGatewayAccess(connection.id, connection.fingerprint(), "ou_owner")))
        val link = FakeFeishuLink()
        override fun readConnection(connectionId: String) = connection.takeIf { it.id == connectionId }
        override fun readRecords() = records
        override fun writeRecords(records: Map<String, FeishuGatewayRecord>) { this.records = records.toMap() }
        override fun createLink(connection: IntegrationConnection) = link
    }
    private class FakeFeishuLink : FeishuGatewayLink {
        @Volatile private var inbound: (suspend (FeishuInboundMessage) -> Boolean)? = null
        @Volatile var closed = false
        @Volatile var replies = 0
        override suspend fun run(onMessage: suspend (FeishuInboundMessage) -> Boolean, onState: (FeishuTransportState) -> Unit) {
            inbound = onMessage
            onState(FeishuTransportState(FeishuTransportPhase.ONLINE, "synthetic online"))
            awaitCancellation()
        }
        suspend fun deliver(message: FeishuInboundMessage) = requireNotNull(inbound).invoke(message)
        override suspend fun reply(messageId: String, text: String): IntegrationSendReceipt {
            replies++
            return IntegrationSendReceipt(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM, "synthetic-reply")
        }
        override fun close() { closed = true }
    }
    private class FakeWeixinDependencies : WeixinGatewayDependencies {
        private var record = WeixinRecord(WeixinAccount("synthetic-only", WeixinProtocol.BASE_URL, "bot", "owner"))
        val inbound = Channel<WeixinUpdates>(Channel.UNLIMITED)
        @Volatile var replies = 0
        override fun load() = record
        override fun save(record: WeixinRecord) { this.record = record.copy(seen = record.seen.toMap()) }
        override fun now() = System.currentTimeMillis()
        override suspend fun updates(account: WeixinAccount, cursor: String, timeoutMs: Long) = inbound.receive()
        override suspend fun reply(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String) { replies++ }
    }
    companion object {
        private const val FEISHU_CHANNEL = "pangdu_feishu_gateway"
        private const val WEIXIN_CHANNEL = "pangdu_weixin_gateway"
    }
}
