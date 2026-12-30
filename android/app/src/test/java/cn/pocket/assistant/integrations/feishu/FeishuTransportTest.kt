package cn.pocket.assistant.integrations.feishu

import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationDeliveryState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FeishuTransportTest {
    private lateinit var server: MockWebServer
    private lateinit var transport: FeishuTransport
    private val connection = IntegrationConnection(id = "test_connection", platformId = "feishu", label = "Test",
        fields = mapOf("app_id" to "cli_test", "app_secret" to "test-secret-only"))
    @Before fun setup() { server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0); transport = FeishuTransport.loopbackForTests(connection, server.localUrl("/")) }
    @After fun teardown() { if (::transport.isInitialized) transport.close(); if (::server.isInitialized) server.shutdown() }
    private fun MockWebServer.localUrl(path: String) = url(path).newBuilder().host("127.0.0.1").build()
    private fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
    private fun endpoint() = json(JSONObject().put("code", 0).put("data", JSONObject()
        .put("URL", server.localUrl("/ws?service_id=7&device_id=device_test&ticket=test-ticket-only").toString().replace("http://", "ws://"))
        .put("ClientConfig", JSONObject().put("ReconnectCount", 2).put("ReconnectInterval", 1).put("ReconnectNonce", 0).put("PingInterval", 1))).toString())
    private fun eventSocket(ack: CompletableDeferred<FeishuFrame>? = null) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(FeishuFrameCodec.encode(FeishuProtocolTest.eventFrame()).toByteString())
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val frame = FeishuFrameCodec.decode(bytes.toByteArray())
            if (frame.method == 1) ack?.complete(frame)
        }
    })

    @Test fun realMockWebsocketReceivesEventAndAcksWithoutWaitingForModel() = runBlocking {
        server.enqueue(endpoint()); val ack = CompletableDeferred<FeishuFrame>(); server.enqueue(eventSocket(ack))
        val incoming = CompletableDeferred<FeishuInboundMessage>()
        val states = CopyOnWriteArrayList<FeishuTransportState>()
        val job = launch(Dispatchers.Default) { transport.run({ incoming.complete(it); true }, { states.add(it) }) }
        try {
            val event = withTimeout(5000) { incoming.await() }; val response = withTimeout(5000) { ack.await() }
            assertEquals("om_original", event.messageId)
            assertEquals(200, JSONObject(String(response.payload)).getInt("code"))
            assertTrue(states.any { it.phase == FeishuTransportPhase.ONLINE })
            val bootstrap = server.takeRequest(1, TimeUnit.SECONDS)!!; val handshake = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/callback/ws/endpoint", bootstrap.path)
            assertEquals("cli_test", JSONObject(bootstrap.body.readUtf8()).getString("AppID"))
            assertNull(handshake.getHeader("Authorization"))
            assertFalse(handshake.toString().contains("test-secret"))
            assertEquals(2, server.requestCount)
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun repliesOnlyToReceivedMessageWithBearerAndPlatformIdempotencyUuid() = runBlocking {
        server.enqueue(endpoint()); server.enqueue(eventSocket())
        server.enqueue(json("""{"code":0,"tenant_access_token":"test-tenant-token","expire":7200}"""))
        server.enqueue(json("""{"code":0,"data":{"message_id":"om_reply"}}"""))
        val incoming = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { transport.run({ incoming.complete(Unit); true }) }
        try {
            withTimeout(5000) { incoming.await() }
            val receipt = transport.reply("om_original", "收到\n已完成")
            assertEquals(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM, receipt.state)
            assertEquals("om_reply", receipt.platformMessageId)
            assertEquals(receipt, transport.reply("om_original", "收到\n已完成"))
            repeat(2) { server.takeRequest(1, TimeUnit.SECONDS) }
            val token = server.takeRequest(1, TimeUnit.SECONDS)!!; val reply = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/open-apis/auth/v3/tenant_access_token/internal", token.path)
            assertEquals("/open-apis/im/v1/messages/om_original/reply", reply.path)
            assertEquals("Bearer test-tenant-token", reply.getHeader("Authorization"))
            val body = JSONObject(reply.body.readUtf8())
            assertEquals("text", body.getString("msg_type"))
            assertEquals("收到\n已完成", JSONObject(body.getString("content")).getString("text"))
            assertTrue(body.getString("uuid").isNotBlank())
            assertFalse(body.has("receive_id")); assertEquals(4, server.requestCount)
            try { transport.reply("om_other", "no"); fail("arbitrary recipient must fail") } catch (_: FeishuTransportException) { }
            try { transport.reply("om_original", "different second reply"); fail("second content must fail") } catch (_: FeishuTransportException) { }
            assertEquals(4, server.requestCount)
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun unknownReplyDeliveryIsNotAutomaticallyRetried() = runBlocking {
        server.enqueue(endpoint()); server.enqueue(eventSocket())
        server.enqueue(json("""{"code":0,"tenant_access_token":"test-tenant-token","expire":7200}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val incoming = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { transport.run({ incoming.complete(Unit); true }) }
        try {
            withTimeout(5000) { incoming.await() }
            val receipt = withTimeout(5000) { transport.reply("om_original", "result") }
            assertEquals(IntegrationDeliveryState.UNKNOWN, receipt.state)
            assertEquals(receipt, transport.reply("om_original", "result"))
            assertEquals(4, server.requestCount)
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun retryAfterZeroDoesNotReplayTheReplyAndTheUnknownReceiptIsCached() = runBlocking {
        server.enqueue(endpoint()); server.enqueue(eventSocket())
        server.enqueue(json("""{"code":0,"tenant_access_token":"test-tenant-token","expire":7200}"""))
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(json("""{"code":0,"data":{"message_id":"unexpected"}}"""))
        val incoming = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { transport.run({ incoming.complete(Unit); true }) }
        try {
            withTimeout(5000) { incoming.await() }
            val receipt = withTimeout(5000) { transport.reply("om_original", "result") }
            assertEquals(IntegrationDeliveryState.UNKNOWN, receipt.state)
            assertEquals(receipt, transport.reply("om_original", "result"))
            assertEquals(4, server.requestCount)
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun fullBusinessQueueGets500AckAndCanReceiveTheRetry() = runBlocking {
        server.enqueue(endpoint())
        val firstAck = CompletableDeferred<FeishuFrame>(); val secondAck = CompletableDeferred<FeishuFrame>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(FeishuFrameCodec.encode(FeishuProtocolTest.eventFrame()).toByteString()) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = FeishuFrameCodec.decode(bytes.toByteArray())
                if (frame.method != 1) return
                if (!firstAck.isCompleted) {
                    firstAck.complete(frame); webSocket.send(FeishuFrameCodec.encode(FeishuProtocolTest.eventFrame()).toByteString())
                } else secondAck.complete(frame)
            }
        }))
        val attempts = AtomicInteger()
        val job = launch(Dispatchers.Default) { transport.run({ attempts.incrementAndGet() > 1 }) }
        try {
            assertEquals(500, JSONObject(String(withTimeout(5000) { firstAck.await() }.payload)).getInt("code"))
            assertEquals(200, JSONObject(String(withTimeout(5000) { secondAck.await() }.payload)).getInt("code"))
            assertEquals(2, attempts.get())
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun eventAckWaitsForLocalDurableAdmissionButNotForModelExecution() = runBlocking {
        server.enqueue(endpoint()); val ack = CompletableDeferred<FeishuFrame>(); server.enqueue(eventSocket(ack))
        val entered = CompletableDeferred<Unit>(); val persisted = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { transport.run({ entered.complete(Unit); persisted.await(); true }) }
        try {
            withTimeout(3000) { entered.await() }
            assertNull(withTimeoutOrNull(150) { ack.await() })
            persisted.complete(Unit)
            assertEquals(200, JSONObject(String(withTimeout(3000) { ack.await() }.payload)).getInt("code"))
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun heartbeatUsesOfficialApplicationFrameAndProcessesPong() = runBlocking {
        server.enqueue(endpoint()); val ping = CompletableDeferred<FeishuFrame>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = FeishuFrameCodec.decode(bytes.toByteArray())
                if (frame.header("type") == "ping") {
                    ping.complete(frame)
                    webSocket.send(FeishuFrameCodec.encode(frame.copy(headers = listOf("type" to "pong"), payload = "{\"PingInterval\":2}".toByteArray())).toByteString())
                }
            }
        }))
        val job = launch(Dispatchers.Default) { transport.run({ true }) }
        try {
            val frame = withTimeout(5000) { ping.await() }
            assertEquals(0, frame.method); assertEquals(7, frame.service); assertEquals(0L, frame.sequence)
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun disconnectedSocketRediscoversBeforeReconnecting() = runBlocking {
        server.enqueue(endpoint())
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.close(1001, "fixture disconnect") }
        }))
        server.enqueue(endpoint()); server.enqueue(eventSocket())
        val incoming = CompletableDeferred<Unit>(); val states = CopyOnWriteArrayList<FeishuTransportState>()
        val job = launch(Dispatchers.Default) { transport.run({ incoming.complete(Unit); true }, { states.add(it) }) }
        try {
            withTimeout(6000) { incoming.await() }
            assertEquals(4, server.requestCount)
            assertTrue(states.any { it.phase == FeishuTransportPhase.RECONNECTING })
        } finally { transport.close(); job.cancelAndJoin() }
    }

    @Test fun authenticationFailureIsTerminalAndDoesNotExposeServerDiagnostics() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("test-secret-only private diagnostics"))
        val states = mutableListOf<FeishuTransportState>()
        withTimeout(3000) { transport.run({ true }, { states.add(it) }) }
        assertEquals(FeishuTransportPhase.ERROR, states.last().phase)
        assertFalse(states.toString().contains("test-secret"))
        assertFalse(states.toString().contains("diagnostics"))
        assertEquals(1, server.requestCount)
    }

    @Test fun redirectsNeverForwardCredentialsAndNoUnreceivedMessageCanBeSent() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.localUrl("/stolen")))
        val states = mutableListOf<FeishuTransportState>()
        withTimeout(3000) { transport.run({ true }, { states.add(it) }) }
        assertEquals(FeishuTransportPhase.ERROR, states.last().phase)
        assertEquals(1, server.requestCount)
        try { transport.reply("om_any", "no"); fail("closed connection must reject") } catch (_: FeishuTransportException) { }
        assertEquals(1, server.requestCount)
    }
}
