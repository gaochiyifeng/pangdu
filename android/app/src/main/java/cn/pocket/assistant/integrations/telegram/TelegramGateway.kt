package cn.pocket.assistant.integrations.telegram

import android.content.Context
import cn.pocket.assistant.PangduApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * T70-15a：Telegram 消息通道。用官方 Bot API 长轮询收消息，回复走 sendMessage。
 * 收到的消息交给胖嘟现有的任务引擎（handleChannelMessage），回复原路发回。
 */
object TelegramGateway {
    enum class Phase { STOPPED, CONNECTING, ONLINE, ERROR }

    data class BindingRequest(val chatId: Long, val userId: Long, val name: String, internal val tokenFingerprint: String)

    data class State(
        val phase: Phase = Phase.STOPPED,
        val status: String = "未启动",
        val bot: String? = null,
        val lastChat: String? = null,
        val boundChatId: Long = 0L,
        val boundUserId: Long = 0L,
        val pendingBinding: BindingRequest? = null
    )

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var job: Job? = null

    fun start(context: Context): Boolean {
        val config = TelegramStore(context.applicationContext).load() ?: return false
        stop()
        mutable.value = State(Phase.CONNECTING, "正在连接 Telegram…", config.username.ifBlank { null },
            boundChatId = config.chatId, boundUserId = config.userId)
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        job = newScope.launch { poll(context.applicationContext, config) }
        return true
    }

    fun configSaved(context: Context) {
        val config = TelegramStore(context.applicationContext).load() ?: return
        if (job?.isActive == true) {
            start(context.applicationContext)
        } else {
            mutable.value = State(Phase.STOPPED, "配置已保存；尚未开始接收", config.username.ifBlank { null },
                boundChatId = config.chatId, boundUserId = config.userId)
        }
    }

    /** Bind only the private chat explicitly shown in the app. The bind message itself is discarded. */
    fun bindPendingPersonalChat(context: Context, expectedChatId: Long, expectedUserId: Long): Boolean {
        val request = mutable.value.pendingBinding ?: return false
        if (request.chatId != expectedChatId || request.userId != expectedUserId ||
            request.chatId <= 0 || request.chatId != request.userId) return false
        val store = TelegramStore(context.applicationContext)
        val token = store.load()?.token ?: return false
        if (request.tokenFingerprint != tokenFingerprint(token)) return false
        val updated = store.bindPersonalChat(token, request.chatId, request.userId) ?: return false
        mutable.value = mutable.value.copy(lastChat = null, boundChatId = updated.chatId, boundUserId = updated.userId, pendingBinding = null,
            status = "已绑定个人私聊；请再发一条新消息测试回复")
        if (job?.isActive == true) start(context.applicationContext)
        return true
    }

    /** Revocation is persisted before the poller is restarted, so queued updates remain denied. */
    fun revokePersonalChat(context: Context): Boolean {
        val store = TelegramStore(context.applicationContext)
        store.revokePersonalChat() ?: return false
        mutable.value = mutable.value.copy(lastChat = null, boundChatId = 0L, boundUserId = 0L, pendingBinding = null,
            status = "个人私聊授权已撤销")
        if (job?.isActive == true) start(context.applicationContext)
        return true
    }

    fun stop(status: String = "已停止") {
        job = null
        scope?.cancel(); scope = null
        mutable.value = mutable.value.copy(phase = Phase.STOPPED, status = status)
    }

    private suspend fun poll(context: Context, config: TelegramConfig) {
        val store = TelegramStore(context)
        var offset = TelegramApi.pollingOffset(config.lastUpdateId)
        var failures = 0
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            try {
                val body = get(TelegramApi.getUpdatesUrl(config.token, offset))
                val updates = TelegramApi.parseUpdateBatch(body)
                updates.forEach { update ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (update.updateId < offset) return@forEach
                    offset = maxOf(offset, update.updateId + 1)
                    if (!store.advanceUpdateId(config.token, update.updateId)) {
                        if (store.load()?.token != config.token) return
                        return@forEach // Already claimed by this or another poller; never process it twice.
                    }
                    val latest = store.load() ?: return
                    if (latest.token != config.token) return
                    val message = update.message ?: return@forEach
                    if (!latest.hasPersonalBinding) {
                        if (TelegramApi.isPersonalChat(message) && !message.text.startsWith("/")) {
                            mutable.value = mutable.value.copy(lastChat = message.fromName,
                                pendingBinding = BindingRequest(message.chatId, message.fromId, message.fromName,
                                    tokenFingerprint(config.token)))
                        }
                        return@forEach
                    }
                    if (!TelegramApi.shouldHandle(message, latest.chatId, latest.userId)) return@forEach
                    mutable.value = mutable.value.copy(lastChat = message.fromName)
                    val reply = try {
                        val assistant = (context as? PangduApplication)?.assistant
                        assistant?.handleChannelMessage(
                            platformId = "telegram",
                            connectionId = config.username.ifBlank { "telegram-bot" },
                            senderOpenId = "${message.chatId}:${message.fromId}",
                            text = message.text,
                            allowPhoneControl = false
                        ) ?: "胖嘟还没准备好，请先在手机上打开胖嘟、选好模型。"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "这条没能处理：${e.message ?: "未知错误"}"
                    }
                    val beforeSend = store.load() ?: return
                    if (beforeSend.token != config.token || !beforeSend.hasPersonalBinding ||
                        !TelegramApi.shouldHandle(message, beforeSend.chatId, beforeSend.userId)) return@forEach
                    try { send(config.token, message.chatId, reply) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        mutable.value = mutable.value.copy(status = "消息已处理，但回复发送失败；为避免重复不会自动重发")
                    }
                }
                failures = 0
                val latest = store.load()
                if (latest == null || latest.token != config.token) return
                mutable.value = mutable.value.copy(phase = Phase.ONLINE, status = "已连接，等待已绑定的个人私聊消息",
                    bot = config.username.ifBlank { null }, boundChatId = latest.chatId, boundUserId = latest.userId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                mutable.value = mutable.value.copy(phase = Phase.ERROR, status = "连接中断（第 $failures 次）：${e.message ?: e.javaClass.simpleName}")
                delay(minOf(30_000L, 2_000L * failures))
            }
        }
    }

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("HTTP ${response.code}")
            body
        }

    private fun send(token: String, chatId: Long, text: String) {
        val request = Request.Builder()
            .url(TelegramApi.sendMessageUrl(token))
            .post(TelegramApi.sendBody(chatId, text).toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("发送失败 HTTP ${response.code}")
            if (!TelegramApi.parseSent(body)) error("Telegram 未确认发送成功")
        }
    }

    private fun tokenFingerprint(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** 设置页“测试连接”用：校验 token 并返回机器人用户名。 */
    fun probe(token: String): String? = runCatching {
        get("${TelegramApi.BASE}/bot$token/getMe").let(TelegramApi::parseBotUsername)
    }.getOrNull()
}
