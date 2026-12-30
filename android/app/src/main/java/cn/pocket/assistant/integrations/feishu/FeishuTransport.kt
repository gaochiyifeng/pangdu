package cn.pocket.assistant.integrations.feishu

import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationDeliveryState
import cn.pocket.assistant.integrations.IntegrationSendReceipt
import cn.pocket.assistant.integrations.OutboundDelivery
import cn.pocket.assistant.integrations.singleSubmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

enum class FeishuTransportPhase { CONNECTING, ONLINE, RECONNECTING, STOPPED, ERROR }
data class FeishuTransportState(val phase: FeishuTransportPhase, val message: String)

/** Protocol/network errors contain safe descriptions, never server payloads or ticket-bearing URLs. */
class FeishuTransportException(message: String, val retryable: Boolean = false, val outcomeUnknown: Boolean = false) : Exception(message)

/**
 * Phone-side Feishu bot connection. run() lasts until cancelled or close() is called.
 * onMessage persists admission/deduplication before returning; never wait for the model here.
 * true ACKs, false asks Feishu to retry later. Admission has a bounded 2.5-second wait.
 * Business allowlists, persistent deduplication and binding belong to the gateway session.
 * reply() can target only a direct text message received by THIS instance, once per message.
 */
class FeishuTransport private constructor(
    connection: IntegrationConnection,
    client: OkHttpClient,
    private val apiBase: HttpUrl,
    private val testLoopback: Boolean,
    private val clock: () -> Long
) {
    constructor(connection: IntegrationConnection) : this(connection, OkHttpClient(), "https://open.feishu.cn/".toHttpUrl(), false, System::currentTimeMillis)

    private val appId = connection.fields["app_id"].orEmpty()
    private val appSecret = connection.fields["app_secret"].orEmpty()
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    private val wsHttp = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()
    private val closed = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val activeCalls = mutableSetOf<Call>()
    private var socket: WebSocket? = null
    private var signals: Channel<Signal>? = null
    private val replies = linkedMapOf<String, ReplySlot>()
    private val replyMutex = Mutex()
    private var token = ""
    private var tokenExpires = 0L
    private var config = ClientConfig()

    init {
        require(connection.platformId == "feishu") { "该连接不是飞书应用。" }
        require(Regex("[A-Za-z0-9_-]{1,200}").matches(appId) && appSecret.length in 1..4096 && appSecret.none { it.isISOControl() }) {
            "请填写有效的飞书 App ID 和 App Secret。"
        }
    }

    suspend fun run(onMessage: suspend (FeishuInboundMessage) -> Boolean, onState: (FeishuTransportState) -> Unit = {}) {
        check(running.compareAndSet(false, true)) { "飞书连接已经运行。" }
        check(!closed.get()) { "飞书连接已关闭，请重新创建连接。" }
        var reconnecting = false
        var failures = 0
        var terminalError = false
        fun state(phase: FeishuTransportPhase, message: String) { runCatching { onState(FeishuTransportState(phase, message)) } }
        try {
            while (currentCoroutineContext().isActive && !closed.get()) {
                state(if (reconnecting) FeishuTransportPhase.RECONNECTING else FeishuTransportPhase.CONNECTING,
                    if (reconnecting) "正在重新连接飞书…" else "正在连接飞书消息通道…")
                try {
                    val endpoint = discover()
                    session(endpoint, onMessage) { failures = 0; state(FeishuTransportPhase.ONLINE, "飞书长连接已在线，等待单聊文字消息。") }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (closed.get()) break
                    val safe = e as? FeishuTransportException ?: FeishuTransportException("飞书连接中断，正在重新连接。", retryable = true)
                    if (!safe.retryable) { terminalError = true; state(FeishuTransportPhase.ERROR, safe.message.orEmpty()); return }
                    failures++
                    if (config.reconnectCount >= 0 && failures > config.reconnectCount) {
                        terminalError = true
                        state(FeishuTransportPhase.ERROR, "飞书重连次数已达到平台给出的上限，请稍后重新开启连接。")
                        return
                    }
                    state(FeishuTransportPhase.RECONNECTING, safe.message.orEmpty())
                    reconnecting = true
                    val jitter = if (failures == 1 && config.reconnectNonce > 0) Random.nextLong(config.reconnectNonce * 1000L) else 0L
                    delay(config.reconnectInterval * 1000L + jitter)
                }
            }
        } finally {
            close()
            running.set(false)
            if (!terminalError) state(FeishuTransportPhase.STOPPED, "飞书消息通道已停止。")
        }
    }

    fun close() {
        closed.set(true)
        synchronized(lock) {
            signals?.trySend(Signal.Stopped(null))
            socket?.cancel(); socket = null
            activeCalls.toList().forEach { it.cancel() }
            replies.clear(); token = ""; tokenExpires = 0
        }
    }

    suspend fun reply(replyMessageId: String, text: String): IntegrationSendReceipt = replyMutex.withLock {
        require(text.isNotBlank() && text.length <= 16_000 && text.toByteArray().size <= 64 * 1024) { "飞书回复需要 1–16000 字，且不超过 64 KB。" }
        val hash = sha256(text)
        val slot = synchronized(lock) {
            checkOpen(); pruneReplies()
            val item = replies[replyMessageId] ?: throw FeishuTransportException("只能回复当前连接实际接收、尚未过期的单聊消息。")
            if (item.textHash != null && item.textHash != hash) throw FeishuTransportException("该消息已经提交过回复，请等待下一条用户消息。")
            item.receipt?.let { return@withLock it }
            item
        }
        val accessToken = accessToken()
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            checkOpen()
            if (replies[replyMessageId] !== slot || clock() - slot.receivedAt > REPLY_TTL)
                throw FeishuTransportException("飞书回复上下文已失效。")
            slot.textHash = hash
            // Reserve before handing the request to the HTTP client. Cancellation or an
            // unexpected exception must never leave this slot available for another POST.
            slot.receipt = IntegrationSendReceipt(IntegrationDeliveryState.UNKNOWN)
        }
        val body = JSONObject().put("msg_type", "text").put("content", JSONObject().put("text", text).toString())
            .put("reply_in_thread", false).put("uuid", slot.uuid)
        val result = try {
            val response = post("open-apis/im/v1/messages/$replyMessageId/reply", body, accessToken, mutation = true)
            OutboundDelivery.feishu(response)
        } catch (e: FeishuTransportException) {
            IntegrationSendReceipt(if (e.outcomeUnknown) IntegrationDeliveryState.UNKNOWN else IntegrationDeliveryState.FAILED)
        }
        synchronized(lock) { slot.receipt = result }
        result
    }

    private suspend fun accessToken(): String {
        synchronized(lock) { checkOpen(); if (token.isNotBlank() && tokenExpires > clock() + 60_000) return token }
        val response = post("open-apis/auth/v3/tenant_access_token/internal", JSONObject().put("app_id", appId).put("app_secret", appSecret))
        if (OutboundDelivery.code(response, "code") != 0) throw FeishuTransportException("飞书应用授权未完成，请检查 App ID、Secret 和应用状态。")
        val value = response.opt("tenant_access_token") as? String
        val expires = response.optLong("expire")
        if (value == null || value.length !in 1..8192 || value.equals("null", true) || value.any { it.code !in 33..126 } || expires !in 60..86400)
            throw FeishuTransportException("飞书返回的访问令牌不完整。")
        synchronized(lock) { checkOpen(); token = value; tokenExpires = clock() + expires * 1000 }
        return value
    }

    private suspend fun discover(): Endpoint {
        val response = post("callback/ws/endpoint", JSONObject().put("AppID", appId).put("AppSecret", appSecret).put("ClientAssertion", ""))
        val code = response.optInt("code", -1)
        if (code != 0) throw FeishuTransportException(when (code) {
            1, 1000040343 -> "飞书长连接服务暂时繁忙。"
            1000040350 -> "飞书应用在线连接数已达到上限，请关闭其他重复实例。"
            else -> "飞书拒绝建立长连接（代码 $code），请检查应用凭据、机器人能力及事件订阅方式。"
        }, retryable = code in setOf(1, 1000040343))
        val data = response.optJSONObject("data") ?: throw FeishuTransportException("飞书没有返回消息连接信息。")
        config = ClientConfig.parse(data.optJSONObject("ClientConfig"), config)
        val raw = data.optString("URL")
        val url = validateSocketUrl(raw)
        val service = url.queryParameter("service_id")?.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw FeishuTransportException("飞书长连接缺少服务编号。")
        return Endpoint(raw, service)
    }

    private fun validateSocketUrl(value: String): HttpUrl {
        if (value.length !in 1..8192) throw FeishuTransportException("飞书长连接地址无效。")
        val secure = value.startsWith("wss://")
        val url = (if (secure) "https://" + value.removePrefix("wss://") else if (testLoopback && value.startsWith("ws://")) "http://" + value.removePrefix("ws://") else "").toHttpUrlOrNull()
            ?: throw FeishuTransportException("飞书长连接需要安全 WebSocket 地址。")
        val hostAllowed = if (testLoopback) url.host == apiBase.host && url.port == apiBase.port
            else secure && url.port == 443 && (url.host == "feishu.cn" || url.host.endsWith(".feishu.cn"))
        if (!hostAllowed || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null)
            throw FeishuTransportException("飞书返回了非预期的长连接地址，已停止连接。")
        return url
    }

    private suspend fun session(endpoint: Endpoint, onMessage: suspend (FeishuInboundMessage) -> Boolean, onOpen: () -> Unit) {
        val channel = Channel<Signal>(16)
        val assembler = FeishuFrameAssembler()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { channel.trySend(Signal.Opened) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > FeishuFrameCodec.MAX_FRAME_BYTES || !channel.trySend(Signal.Binary(bytes.toByteArray())).isSuccess) {
                    webSocket.cancel(); channel.close(FeishuTransportException("飞书事件处理队列已满，正在重连。", true))
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.cancel(); channel.trySend(Signal.Stopped(FeishuTransportException("飞书返回了未支持的文本数据帧。", true)))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { channel.trySend(Signal.Stopped(null)) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val handshake = response?.header("handshake-status")
                val limit = response?.header("handshake-autherrcode") == "1000040350"
                val failure = when {
                    handshake == "403" || response?.code in listOf(401, 403) -> FeishuTransportException("飞书长连接握手被拒绝，请检查应用和事件权限。")
                    limit -> FeishuTransportException("飞书应用在线连接数已达到上限。")
                    else -> FeishuTransportException("飞书连接中断，请检查网络；通道将自动重连。", true)
                }
                channel.trySend(Signal.Stopped(failure))
            }
        }
        val ws = synchronized(lock) {
            checkOpen(); signals = channel
            wsHttp.newWebSocket(Request.Builder().url(endpoint.url).header("User-Agent", USER_AGENT).build(), listener).also { socket = it }
        }
        var opened = false
        var nextPing = clock() + 2000
        var waitingPongSince: Long? = null
        try {
            while (!closed.get()) {
                val wait = if (!opened) 30_000L else (nextPing - clock()).coerceIn(1, 3_600_000)
                val signal = withTimeoutOrNull(wait) { channel.receive() }
                when (signal) {
                    null -> {
                        if (!opened) throw FeishuTransportException("飞书连接握手超时。", true)
                        if (waitingPongSince != null && clock() - waitingPongSince!! > maxOf(60_000, config.pingInterval * 2000L))
                            throw FeishuTransportException("飞书心跳未响应，正在重连。", true)
                        if (!ws.send(FeishuFrameCodec.encode(FeishuFrameCodec.ping(endpoint.service)).toByteString()))
                            throw FeishuTransportException("飞书心跳发送失败。", true)
                        if (waitingPongSince == null) waitingPongSince = clock()
                        nextPing = clock() + config.pingInterval * 1000L
                    }
                    Signal.Opened -> { opened = true; nextPing = clock() + 2000; onOpen() }
                    is Signal.Stopped -> {
                        if (closed.get()) return
                        throw signal.error ?: FeishuTransportException("飞书连接已断开，正在重连。", true)
                    }
                    is Signal.Binary -> {
                        val frame = try { FeishuFrameCodec.decode(signal.bytes) }
                            catch (_: Exception) { throw FeishuTransportException("飞书协议数据无法解析，正在重连。", true) }
                        if (frame.service != endpoint.service) throw FeishuTransportException("飞书数据帧服务编号不匹配。", true)
                        if (frame.method == 0) {
                            if (frame.header("type") == "pong") {
                                waitingPongSince = null
                                if (frame.payload.isNotEmpty()) config = ClientConfig.parse(JSONObject(FeishuFrameCodec.utf8(frame.payload)), config)
                            }
                        } else {
                            val complete = assembler.accept(frame, clock()) ?: continue
                            if (complete.header("type") != "event") continue
                            val started = clock()
                            val message = try { FeishuEventParser.parse(complete.payload, appId) } catch (_: Exception) { null }
                            var ack = 200
                            if (message != null) {
                                val inserted = synchronized(lock) {
                                    checkOpen(); pruneReplies()
                                    if (message.messageId !in replies) { replies[message.messageId] = ReplySlot(clock()); true } else false
                                }
                                val accepted = try { withTimeoutOrNull(2500) { onMessage(message) } ?: false }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { false }
                                if (!accepted) {
                                    ack = 500
                                    if (inserted) synchronized(lock) { replies.remove(message.messageId) }
                                }
                            }
                            if (!ws.send(FeishuFrameCodec.encode(complete.ack(ack, clock() - started)).toByteString()))
                                throw FeishuTransportException("飞书事件确认发送失败，正在重连。", true)
                        }
                    }
                }
            }
        } finally {
            ws.cancel(); channel.close()
            synchronized(lock) { if (socket === ws) socket = null; if (signals === channel) signals = null }
        }
    }

    private suspend fun post(path: String, body: JSONObject, bearer: String? = null, mutation: Boolean = false): JSONObject = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(apiBase.resolve(path)!!).header("User-Agent", USER_AGENT).header("locale", "zh")
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                .let { if (mutation) it.singleSubmission() else it }).build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                synchronized(lock) { activeCalls.remove(call) }
                if (continuation.isActive) continuation.resumeWithException(FeishuTransportException(
                    if (mutation) "飞书回复请求中断，是否发送成功未知。" else "无法连接飞书，请检查网络。", !mutation, mutation))
            }
            override fun onResponse(call: Call, response: Response) {
                synchronized(lock) { activeCalls.remove(call) }
                try {
                    val json = response.use {
                        if (!it.isSuccessful) throw FeishuTransportException(when (it.code) {
                            401, 403 -> "飞书拒绝授权，请检查应用凭据与消息权限。"
                            in 300..399 -> "飞书接口返回重定向，已拒绝转发凭据。"
                            429 -> "飞书暂时限流，请稍后重试。"
                            else -> "飞书接口请求失败（HTTP ${it.code}）。"
                        }, retryable = !mutation && (it.code == 429 || it.code >= 500),
                            outcomeUnknown = mutation && !OutboundDelivery.rejectedHttp(it.code))
                        val responseBody = it.body ?: throw FeishuTransportException("飞书接口返回空数据。", outcomeUnknown = mutation)
                        val limit = 128L * 1024
                        if (responseBody.contentLength() > limit || responseBody.source().request(limit + 1))
                            throw FeishuTransportException("飞书响应超过大小限制。", outcomeUnknown = mutation)
                        try { if (mutation) OutboundDelivery.envelope(responseBody.string()) else JSONObject(responseBody.string()) }
                        catch (_: Exception) { throw FeishuTransportException("飞书响应格式无法识别。", outcomeUnknown = mutation) }
                    }
                    if (continuation.isActive) continuation.resume(json)
                } catch (e: Exception) {
                    val safe = e as? FeishuTransportException ?: FeishuTransportException("飞书响应读取失败。", !mutation, mutation)
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        }
        synchronized(lock) {
            if (closed.get()) continuation.resumeWithException(FeishuTransportException("飞书连接已关闭。"))
            else if (continuation.isActive) { activeCalls.add(call); call.enqueue(callback) }
        }
    }

    private fun pruneReplies() {
        replies.entries.removeAll { clock() - it.value.receivedAt > REPLY_TTL }
        while (replies.size >= 512) replies.remove(replies.keys.first())
    }
    private fun checkOpen() { if (closed.get()) throw FeishuTransportException("飞书连接已关闭。") }
    private class ReplySlot(val receivedAt: Long, val uuid: String = UUID.randomUUID().toString(), var textHash: String? = null,
                            var receipt: IntegrationSendReceipt? = null)
    private class Endpoint(val url: String, val service: Int)
    private sealed interface Signal {
        data object Opened : Signal
        data class Binary(val bytes: ByteArray) : Signal
        data class Stopped(val error: FeishuTransportException?) : Signal
    }
    private data class ClientConfig(val reconnectCount: Int = -1, val reconnectInterval: Int = 120, val reconnectNonce: Int = 30, val pingInterval: Int = 120) {
        companion object {
            fun parse(value: JSONObject?, old: ClientConfig): ClientConfig = if (value == null) old else ClientConfig(
                value.optInt("ReconnectCount", old.reconnectCount).coerceIn(-1, 100),
                value.optInt("ReconnectInterval", old.reconnectInterval).coerceIn(1, 3600),
                value.optInt("ReconnectNonce", old.reconnectNonce).coerceIn(0, 300),
                value.optInt("PingInterval", old.pingInterval).coerceIn(1, 3600))
        }
    }
    companion object {
        private const val REPLY_TTL = 20 * 60 * 1000L
        private const val USER_AGENT = "pangdu-android/0.006"
        private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
        internal fun loopbackForTests(connection: IntegrationConnection, base: HttpUrl, client: OkHttpClient = OkHttpClient(),
                                      clock: () -> Long = System::currentTimeMillis): FeishuTransport {
            require(base.host in setOf("127.0.0.1", "localhost", "::1") && base.encodedPath == "/" && base.username.isEmpty() && base.password.isEmpty())
            return FeishuTransport(connection, client, base, true, clock)
        }
    }
}
