/* Adapted from Mika WechatRuntime/WechatChannel, Apache-2.0. See licenses/WEIXIN_SOURCES.md.
 * Changed to existing Pangdu model handler, owner-only recent text, persist-before-dispatch and no resend. */
package cn.pocket.assistant.integrations.weixin

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.UUID

internal class WeixinGatewayRuntime(context: Context, val connectionId: String, private val onFinished: () -> Unit,
    private val dependencies: WeixinGatewayDependencies = AndroidWeixinGatewayDependencies(context, connectionId)) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var record: WeixinRecord? = null
    private var task: Job? = null
    private var epoch = 0L
    private var closed = false
    private var state = WeixinGatewayState(connectionId, status = "正在连接微信…")

    fun start() { scope.launch {
        try {
            record = dependencies.load() ?: error("请先扫码绑定微信。")
            state = state.copy(bound = true, listening = true, phoneControlAllowed = record!!.allowPhoneControl)
            publish("正在连接微信…")
            var failures = 0
            var timeoutMs = 35000L
            while (!closed) {
                try {
                    val account = record!!.account
                    val updates = dependencies.updates(account, record!!.cursor, timeoutMs)
                    ensureActive()
                    if (closed || record?.account != account) return@launch
                    failures = 0; timeoutMs = updates.timeoutMs
                    state = state.copy(online = true)
                    publish("微信已连接，仅接收已绑定账号的单聊文字")
                    for (message in updates.messages) receive(message)
                    if (updates.cursor.isNotEmpty() && !closed) save(record!!.copy(cursor = updates.cursor))
                    // Avoid spinning if a backend returns empty batches immediately.
                    delay(150)
                } catch (e: CancellationException) { throw e }
                catch (e: WeixinApiException) {
                    if (e.code in setOf(-14, 401, 403)) { close("微信会话失效或被拒绝，请重新扫码；已停止接收和远程任务。"); return@launch }
                    failures++; state = state.copy(online = false); publish(e.message.orEmpty()); delay(backoff(failures))
                } catch (_: java.io.IOException) {
                    failures++; state = state.copy(online = false); publish("微信网络暂时中断，正在等待重连；未重复发送任何任务结果。"); delay(backoff(failures))
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { close("微信接收或防重记录保存失败，已停止；请检查本机绑定后重试。") }
    } }

    private fun save(next: WeixinRecord) { dependencies.save(next); record = next }
    private fun receive(message: WeixinMessage) {
        val current = record ?: return
        val accepted = WeixinGate.accept(current, message, dependencies.now()) ?: return
        // Synchronous small atomic write prevents UI revoke racing between decision and persistence.
        save(accepted)
        if (message.text.trim().lowercase() in setOf("停止", "停止任务", "取消任务", "/stop", "//stop")) {
            epoch++; task?.cancel(); task = null; state = state.copy(busy = false)
            val stopEpoch = epoch
            publishTask("已停止当前微信任务；不会停止本地聊天或其他渠道任务。")
            scope.launch { replyOnce(accepted.account, message, "已停止本微信入口当前的任务。已经生效的操作不能撤回。", stopEpoch, stopAck = true) }
            return
        }
        if (task?.isActive == true) { publishTask("上一条任务仍在处理；新消息未排队，请完成后重新发送。"); return }
        val handler = WeixinGatewayController.messageHandler ?: run { publishTask("任务处理器尚未就绪，请打开胖嘟选择模型后重新发送。"); return }
        val acceptedEpoch = ++epoch
        state = state.copy(busy = true)
        publishTask("正在处理已绑定微信账号的任务…")
        task = scope.launch {
            try {
                val result = handler(WeixinGatewayTask(connectionId, message.senderId, message.text, accepted.allowPhoneControl))
                ensureActive()
                if (closed || epoch != acceptedEpoch || record?.account != accepted.account) return@launch
                val reply = result.ifBlank { "任务未返回文字结果，请在手机检查状态。" }.take(WeixinProtocol.MAX_TEXT)
                replyOnce(accepted.account, message, reply, acceptedEpoch)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (!closed && epoch == acceptedEpoch) publishTask("微信任务处理失败，未提交回复。请在手机检查任务状态。") }
            finally { if (!closed && epoch == acceptedEpoch) { state = state.copy(busy = false); publish() } }
        }
    }
    private suspend fun replyOnce(account: WeixinAccount, message: WeixinMessage, text: String, expectedEpoch: Long, stopAck: Boolean = false) {
        if (closed || epoch != expectedEpoch || record?.account != account) return
        val subject = if (stopAck) "停止回执" else "回复"
        val notice = try {
            dependencies.reply(account, message, text, "pangdu-${UUID.randomUUID()}")
            "微信平台已接受$subject，无法确认对方是否收到或已读。"
        } catch (e: CancellationException) { throw e }
        catch (e: WeixinApiException) {
            if (closed || epoch != expectedEpoch) return
            if (e.code in setOf(-14, 401, 403)) {
                state = state.copy(busy = false, lastDeliveryNotice = "微信拒绝了$subject，未自动重发。")
                close("微信会话失效或被拒绝，请重新扫码。")
                return
            }
            "微信拒绝了$subject（代码 ${e.code}），未自动重发。请检查绑定和会话状态。"
        }
        catch (_: Exception) { "微信${subject}结果未知，未自动重发。请先到微信核对。" }
        if (!closed && epoch == expectedEpoch) publishTask(notice)
    }
    fun setPhoneControlAllowed(allowed: Boolean) {
        if (closed) return
        epoch++; task?.cancel(); task = null; state = state.copy(busy = false,
            lastDeliveryNotice = if (state.busy) "手机工具授权已变更，当前微信任务已取消；已经生效的操作不能撤回。" else state.lastDeliveryNotice)
        try { save((record ?: return).copy(allowPhoneControl = allowed)); state = state.copy(phoneControlAllowed = allowed); publish(if (allowed) "已单独允许绑定账号发起手机工具任务，仍受本机各项授权限制。" else "已关闭微信手机控制并取消当前远程任务。") }
        catch (_: Exception) { close("授权保存失败，已停止微信接收。") }
    }
    fun close(message: String = "微信接收已停止", notifyService: Boolean = true) {
        if (closed) return
        closed = true; epoch++; task?.cancel(); task = null
        state = state.copy(listening = false, online = false, busy = false,
            lastDeliveryNotice = if (state.busy) "当前微信任务已停止；已经生效的操作不能撤回。" else state.lastDeliveryNotice)
        publish(message); WeixinGatewayController.detach(this); scope.cancel()
        if (notifyService) onFinished()
    }
    private fun publish(message: String? = null) { if (message != null) state = state.copy(status = message); WeixinGatewayController.publish(this, state) }
    private fun publishTask(message: String) { state = state.copy(lastDeliveryNotice = message); publish() }
    private fun backoff(failures: Int) = (1000L * (1L shl failures.coerceIn(0, 5))).coerceAtMost(30000)
}
