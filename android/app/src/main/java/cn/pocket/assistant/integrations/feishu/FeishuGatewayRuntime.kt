package cn.pocket.assistant.integrations.feishu

import android.content.Context
import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationCredentialState
import cn.pocket.assistant.integrations.IntegrationDeliveryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** One transport, one bound sender, one cancellable model task. No Activity or draft access. */
internal class FeishuGatewayRuntime(
    context: Context,
    val connectionId: String,
    private val onFinished: () -> Unit,
    private val dependencies: FeishuGatewayDependencies = LocalFeishuGatewayDependencies(context.applicationContext)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Command>(32)
    private lateinit var connection: IntegrationConnection
    private lateinit var session: FeishuGatewaySession
    private var transport: FeishuGatewayLink? = null
    private var task: Job? = null
    private var permissionEpoch = 0L
    private var authorizationSuspended = false
    private var closed = false
    private var current = FeishuGatewayState(connectionId = connectionId, phase = FeishuGatewayPhase.CONNECTING, status = "正在读取已验证的飞书配置…")

    private sealed interface Command {
        data class Message(val value: FeishuInboundMessage, val delivery: Delivery) : Command
        data class Revoke(val epoch: Long, val unbind: Boolean, val rebind: Boolean, val saved: Deferred<Unit>) : Command
        data class AllowPhone(val epoch: Long) : Command
    }
    private class Delivery {
        val acknowledged = CompletableDeferred<Boolean>()
        private val resumed = CompletableDeferred<Boolean>()
        @Volatile var cancelled = false

        suspend fun awaitAdmission(): Boolean = try {
            acknowledged.await().also { resumed.complete(it) }
        } catch (e: CancellationException) {
            cancelled = true
            acknowledged.cancel(e)
            resumed.complete(false)
            throw e
        }

        // Completing a deferred can race cancellation before the waiting callback resumes.
        // This confirms local handoff only. A later transport failure cannot undo admission.
        suspend fun handOff(): Boolean = acknowledged.complete(true) && resumed.await()
    }

    fun start() { scope.launch {
        try {
            val loaded = recordMutex.withLock { withContext(Dispatchers.IO) {
                val config = dependencies.readConnection(connectionId)
                    ?: error("请先保存飞书连接。")
                require(config.platformId == "feishu" && config.credentialState() == IntegrationCredentialState.VERIFIED) { "请先验证这条飞书连接的应用凭据。" }
                config to readRestrictedRecords()
            } }
            ensureActive()
            connection = loaded.first
            val saved = loaded.second[connectionId]?.takeIf { it.access.credentialFingerprint == connection.fingerprint() }
                ?: FeishuGatewayRecord(FeishuGatewayAccess(connectionId, connection.fingerprint()))
            session = dependencies.createSession(saved)
            session.expire(dependencies.now())
            current = current.copy(label = connection.label)
            publish("正在连接飞书…")
            val activeTransport = dependencies.createLink(connection).also { transport = it }
            scope.launch { for (command in commands) process(command) }
            scope.launch {
                var ticks = 0
                while (true) {
                    delay(1000)
                    session.expire(dependencies.now())
                    publish()
                    if (++ticks % 15 == 0 && !credentialsStillMatch()) {
                        close("连接配置或验证状态已变化，已停止接收和当前远程任务。")
                        return@launch
                    }
                }
            }
            activeTransport.run(
                onMessage = { message ->
                    val delivery = Delivery()
                    if (closed || !commands.trySend(Command.Message(message, delivery)).isSuccess) false
                    else delivery.awaitAdmission()
                },
                onState = { state -> scope.launch {
                    if (!closed) {
                        current = current.copy(phase = when (state.phase) {
                            FeishuTransportPhase.CONNECTING -> FeishuGatewayPhase.CONNECTING
                            FeishuTransportPhase.ONLINE -> FeishuGatewayPhase.ONLINE
                            FeishuTransportPhase.RECONNECTING -> FeishuGatewayPhase.RECONNECTING
                            FeishuTransportPhase.STOPPED -> FeishuGatewayPhase.STOPPED
                            FeishuTransportPhase.ERROR -> FeishuGatewayPhase.ERROR
                        })
                        publish(state.message)
                    }
                } })
            if (!closed) {
                if (current.phase == FeishuGatewayPhase.ERROR) fail(current.status)
                else close("飞书连接已结束，请重新启动接收。")
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { fail("飞书接收启动或运行失败，请检查凭据、消息权限、机器人发布和网络后重试。") }
    } }

    fun beginBinding() = revoke(unbind = true, rebind = true)
    fun clearBinding() = revoke(unbind = true)
    fun setPhoneControlAllowed(enabled: Boolean) {
        if (!enabled) revoke(unbind = false)
        else if (!authorizationSuspended) enqueue(Command.AllowPhone(permissionEpoch))
    }

    private fun revoke(unbind: Boolean, rebind: Boolean = false) {
        if (closed) return
        authorizationSuspended = true
        cancelTask()
        // Join the shared FIFO before returning to the UI. Only the restrictive disk
        // update survives close(), never a grant, a model task or a network call.
        val saved = scope.async(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                recordMutex.withLock {
                    pendingRevocations[connectionId] = unbind || pendingRevocations[connectionId] == true
                    withContext(Dispatchers.IO) { readRestrictedRecords() }
                    Unit
                }
            }
        }
        enqueue(Command.Revoke(permissionEpoch, unbind, rebind, saved))
    }

    // Called on IO under recordMutex. Read after any earlier admission write so its
    // replay IDs survive. A failed write leaves the restriction pending for reconnect.
    private fun readRestrictedRecords(): Map<String, FeishuGatewayRecord> {
        val currentRecords = dependencies.readRecords()
        val unbind = pendingRevocations[connectionId] ?: return currentRecords
        val record = currentRecords[connectionId]
        val next = if (record == null) currentRecords else {
            val restricted = record.copy(access = record.access.restrict(unbind))
            (currentRecords + (connectionId to restricted)).also(dependencies::writeRecords)
        }
        pendingRevocations.remove(connectionId)
        return next
    }

    private fun FeishuGatewayAccess.restrict(unbind: Boolean) = if (unbind)
        copy(senderOpenId = null, allowPhoneControl = false, boundChatId = null)
        else copy(allowPhoneControl = false)

    private fun enqueue(command: Command) {
        if (!closed && !commands.trySend(command).isSuccess) fail("接收队列繁忙，已停止远程入口；请重新启动后设置权限。")
    }
    private fun cancelTask() { permissionEpoch++; task?.cancel(); task = null; current = current.copy(busy = false) }

    private suspend fun process(command: Command) {
        try {
            when (command) {
                is Command.Revoke -> {
                    command.saved.await()
                    session.commitAccess(session.access.restrict(command.unbind))
                    if (command.unbind) session.cancelBinding()
                    if (command.epoch != permissionEpoch) return
                    authorizationSuspended = false
                    if (command.rebind) {
                        session.beginBinding(dependencies.now())
                        publish("在飞书私聊机器人发送“绑定 ${session.challenge!!.code}”。绑定码 5 分钟内一次有效。")
                    } else publish(if (command.unbind) "已解除绑定；所有飞书发送者均无权调用模型或控制手机。" else "远程手机控制已关闭，当前远程任务已取消。")
                }
                is Command.AllowPhone -> {
                    if (!canAdmit(command.epoch)) return
                    if (session.access.senderOpenId == null) { publish("请先绑定允许发消息的飞书账号。 "); return }
                    commitAccess(session.access.copy(allowPhoneControl = true))
                    if (canAdmit(command.epoch)) publish("已单独允许已绑定账号发起手机后台工具任务。")
                }
                is Command.Message -> receive(command.value, command.delivery)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { fail("飞书授权或去重记录保存失败，已停止入口和远程任务；原记录保留。") }
        finally { if (command is Command.Message && !command.delivery.acknowledged.isCompleted) command.delivery.acknowledged.complete(false) }
    }

    private suspend fun receive(message: FeishuInboundMessage, delivery: Delivery) {
        if (delivery.cancelled) return
        val acknowledged = delivery.acknowledged
        if (authorizationSuspended) { acknowledged.complete(true); return }
        val admissionEpoch = permissionEpoch
        val candidate = session.candidate()
        when (val decision = candidate.receive(message, dependencies.now())) {
            FeishuGatewayDecision.Ignore -> { session = candidate; acknowledged.complete(true); publish() }
            is FeishuGatewayDecision.Bind -> {
                if (!credentialsStillMatch()) { close("飞书配置已变更，请重新验证后启动。 "); return }
                if (!canAdmit(admissionEpoch) || delivery.cancelled) return
                cancelTask()
                val bindingEpoch = permissionEpoch
                candidate.commitAccess(session.access.copy(senderOpenId = decision.senderOpenId,
                    allowPhoneControl = false, boundChatId = message.chatId))
                if (!commitAdmission(candidate, delivery, bindingEpoch)) return
                publish("飞书账号已绑定；仅可对话，手机控制保持关闭。")
                scope.launch { safeReply(message.messageId, "已绑定这台手机上的胖嘟。现在可以给我发送文字任务。手机控制默认关闭，需在手机里单独开启。") }
            }
            is FeishuGatewayDecision.Execute -> {
                if (!credentialsStillMatch()) { close("飞书配置已变更，已停止当前远程任务。 "); return }
                if (!canAdmit(admissionEpoch) || delivery.cancelled) return
                if (!commitAdmission(candidate, delivery, admissionEpoch)) return
                if (decision.task.isStopCommand) {
                    val wasBusy = task?.isActive == true
                    cancelTask()
                    publish("已停止当前飞书远程任务，继续等待消息。")
                    scope.launch { safeReply(message.messageId, if (wasBusy) "已取消当前飞书任务。已经提交的动作可能已生效，请先核验状态。" else "当前没有正在执行的飞书任务。") }
                    return
                }
                if (task?.isActive == true) {
                    scope.launch { safeReply(message.messageId, "正在处理上一条远程任务，这条消息没有排队。请稍后重新发送。") }
                    return
                }
                val handler = FeishuGatewayController.messageHandler
                if (handler == null) {
                    scope.launch { safeReply(message.messageId, "胖嘟任务处理器尚未就绪，请在手机打开胖嘟并选择已验证的模型后重试。") }
                    return
                }
                val acceptedEpoch = permissionEpoch
                current = current.copy(busy = true)
                publish("正在处理已绑定账号的远程任务…")
                task = scope.launch {
                    var finalStatus = "远程任务已结束，正在等待消息。"
                    try {
                        // Let the transport finish/cancel its bounded ACK callback first.
                        yield()
                        if (delivery.cancelled || !canAdmit(acceptedEpoch)) return@launch
                        val response = try { handler(decision.task) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { "本次任务未完成，请在手机检查模型连接或任务状态。" }
                        ensureActive()
                        finalStatus = if (credentialsStillMatch() && canAdmit(acceptedEpoch) &&
                            session.access.senderOpenId == decision.task.senderOpenId) {
                            safeReply(message.messageId, response.ifBlank { "任务未返回文字结果，请在手机检查任务状态。" })
                        } else "飞书配置或授权已变更，未提交回复。"
                    } finally {
                        if (permissionEpoch == acceptedEpoch) { current = current.copy(busy = false); publish(finalStatus) }
                    }
                }
            }
        }
    }

    private suspend fun commitAdmission(candidate: FeishuGatewaySession, delivery: Delivery, epoch: Long): Boolean {
        // Serialized with permissions and the next inbound event. Persist first. If the caller
        // timed out *before* local handoff, no handler could have run, so allow redelivery.
        saveRecord(candidate.snapshot())
        val accepted = canAdmit(epoch) && delivery.handOff()
        if (!accepted && canAdmit(epoch)) {
            saveRecord(session.snapshot())
            return false
        }
        // Permission revocation must never turn an old action into a fresh command.
        session = candidate
        return accepted && canAdmit(epoch)
    }

    private suspend fun commitAccess(access: FeishuGatewayAccess) {
        val next = session.snapshot().copy(access = access)
        saveRecord(next)
        session.commitAccess(access)
    }
    private fun canAdmit(epoch: Long): Boolean = !closed && !authorizationSuspended && permissionEpoch == epoch
    private suspend fun saveRecord(record: FeishuGatewayRecord) {
        // Merge only this connection with the latest file under the shared lock.
        // An older instance must not restore another connection's revoked permission.
        recordMutex.withLock {
            withContext(Dispatchers.IO) {
                dependencies.writeRecords(dependencies.readRecords() + (connectionId to record))
            }
        }
    }
    private suspend fun credentialsStillMatch(): Boolean = withContext(Dispatchers.IO) {
        runCatching { dependencies.readConnection(connectionId)?.let {
            it.platformId == "feishu" && it.credentialState() == IntegrationCredentialState.VERIFIED && it.fingerprint() == connection.fingerprint()
        } == true }.getOrDefault(false)
    }
    private suspend fun safeReply(messageId: String, text: String): String {
        if (closed) return "飞书连接已停止，未提交回复。"
        val replyEpoch = permissionEpoch
        val outgoing = if (text.length <= 6000) text else text.take(6000) + "\n（回复较长，已截断）"
        val notice = try {
            when (transport?.reply(messageId, outgoing)?.state) {
                IntegrationDeliveryState.ACCEPTED_BY_PLATFORM -> DELIVERY_ACCEPTED
                IntegrationDeliveryState.FAILED -> "飞书拒绝了本次回复，请检查机器人权限。未自动重发。"
                IntegrationDeliveryState.UNKNOWN -> DELIVERY_UNCONFIRMED
                null -> "飞书连接未就绪，未提交回复。"
            }
        }
        catch (e: CancellationException) { throw e }
        catch (e: FeishuTransportException) {
            if (e.outcomeUnknown) DELIVERY_UNCONFIRMED else "飞书回复未提交，请检查应用凭据和原会话。"
        }
        catch (_: Exception) { DELIVERY_UNCONFIRMED }
        if (permissionEpoch == replyEpoch && notice != DELIVERY_ACCEPTED) publish(notice)
        return notice
    }
    private fun publish(status: String? = null) {
        if (closed) return
        val nextStatus = status ?: if (::session.isInitialized && current.bindingCode != null && session.challenge == null) "绑定码已失效或尝试次数已用完，请在手机重新生成。" else null
        if (nextStatus != null) current = current.copy(status = nextStatus)
        if (::session.isInitialized) current = current.copy(boundSenderOpenId = session.access.senderOpenId,
            phoneControlAllowed = session.access.allowPhoneControl, bindingCode = session.challenge?.code, bindingExpiresAt = session.challenge?.expiresAt ?: 0)
        FeishuGatewayController.publish(this, current)
    }
    fun close(status: String = "飞书接收已停止", notifyService: Boolean = true) {
        if (closed) return
        closed = true
        cancelTask()
        transport?.close()
        commands.close()
        scope.cancel()
        current = current.copy(phase = FeishuGatewayPhase.STOPPED, status = status, busy = false, bindingCode = null, bindingExpiresAt = 0)
        FeishuGatewayController.publish(this, current)
        FeishuGatewayController.detach(this)
        if (notifyService) onFinished()
    }
    private fun fail(status: String) {
        if (closed) return
        close(status, notifyService = false)
        FeishuGatewayController.failStart(connectionId, status)
        onFinished()
    }
    companion object {
        // All gateway instances share one records file, including while a service is restarting.
        private val recordMutex = Mutex()
        private val pendingRevocations = mutableMapOf<String, Boolean>()
        private const val DELIVERY_ACCEPTED = "飞书平台已接受回复，无法确认对方是否收到或已读。"
        private const val DELIVERY_UNCONFIRMED = "飞书回复结果未知，未确认送达。请先到飞书核对，不会自动重发或重跑任务。"
    }
}
