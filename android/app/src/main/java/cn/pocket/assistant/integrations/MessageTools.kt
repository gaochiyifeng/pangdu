package cn.pocket.assistant.integrations

import android.content.Context
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.integrations.feishu.FeishuSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Local tasks only. Registering these tools for a remote bot would require a separate authorization policy. */
class MessageTools(context: Context) {
    private val connections = IntegrationStore(context.applicationContext)
    private val store = MessageAuthorizationStore(context.applicationContext)
    private val sender = FeishuSender()
    fun specs(): List<ToolSpec> = listOf(
        ToolSpec("message_list_targets", "列出用户在连接中心明确授权的飞书机器人收件人/群。只返回当前有效授权；不是个人账号或微信好友。", schema()),
        ToolSpec("message_send", "仅当用户在当前任务明确要求给该对象发送消息时调用。以飞书机器人身份发送文本；先用 message_list_targets 选择唯一对象，重名时询问。request_id 为本次发送唯一的 8–50 字母数字/下划线/横线标识；重试必须沿用。同一请求结果 UNKNOWN 或 PENDING 时禁止自动重新发送。ACCEPTED_BY_PLATFORM 只表示平台接受，不是对方收到/已读。", schema("target_id", "text", "request_id"))
    )
    suspend fun execute(call: ToolCall): String = try {
        require(call.arguments.length <= 18000) { "消息参数过长。" }
        val args = JSONObject(call.arguments.ifBlank { "{}" })
        when (call.name) {
            "message_list_targets" -> { require(args.length() == 0); listTargets() }
            "message_send" -> { require(args.keys().asSequence().toSet() == setOf("target_id", "text", "request_id")); send(args.getString("target_id"), args.getString("text"), args.getString("request_id")) }
            else -> error("未知消息工具。")
        }.toString()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "消息操作未完成。").put("execution", "background_api").toString() }

    private suspend fun listTargets(): JSONObject = withContext(Dispatchers.IO) {
        val available = connections.load().filter { it.platformId == "feishu" && it.credentialState() == IntegrationCredentialState.VERIFIED }.associateBy { it.id }
        val values = store.load().targets.filter { it.enabled && available[it.connectionId]?.fingerprint() == it.fingerprint }
        JSONObject().put("ok", true).put("targets", JSONArray(values.map { JSONObject().put("target_id", it.id).put("label", it.label)
            .put("connection", available.getValue(it.connectionId).label).put("kind", if (it.receiveIdType == "chat_id") "group" else "person").put("identity", "feishu_bot") }))
            .put("message", if (values.isEmpty()) "还没有可发送的对象，请在连接中心的飞书设置里添加并授权。" else "仅可向列表中的对象发送用户明确要求的消息。")
    }

    suspend fun send(targetId: String, text: String, requestId: String): JSONObject = sendMutex.withLock {
        require(requestId.matches(Regex("[A-Za-z0-9_-]{8,50}"))) { "发送请求标识应为 8–50 位字母数字、横线或下划线。" }
        require(text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= 12000 && text.none { it == '\u0000' }) { "文本不能为空，且 UTF-8 长度不能超过 12 KB。" }
        val granted = withContext(Dispatchers.IO) { access(targetId) }
        val hash = MessageAuthorizationPolicy.contentHash(granted.first, granted.second, text)
        val existing = withContext(Dispatchers.IO) { MessageAuthorizationPolicy.replay(store.load().ledger, requestId, hash) }
        if (existing != null) {
            return@withLock result(existing.state, existing.messageId, true).put("request_id", existing.requestId)
        }
        val token = sender.token(granted.second)
        withContext(Dispatchers.IO) {
            ensureActive()
            require(access(targetId) == granted) { "发送授权或凭据已改变，请重新选择对象。" }
            store.update { value ->
                require(value.targets.singleOrNull { it.id == targetId } == granted.first) { "接收对象授权已变更，本次没有提交消息。" }
                require(value.ledger.size < 2000) { "发送记录已达本机上限，请等待后续归档功能；本次未发送。" }
                value.copy(ledger = value.ledger + MessageLedger(requestId, hash, "PENDING", targetId = granted.first.id,
                    connectionId = granted.second.id, targetLabel = granted.first.label, createdAt = System.currentTimeMillis(), appId = granted.second.fields.getValue("app_id")))
            }
        }
        submitReserved(requestId, submit = { sender.send(token, granted.first, text, requestId) }) { receipt ->
            store.update { v ->
                val reservation = v.ledger.single { it.requestId == requestId && it.contentHash == hash && it.state == "PENDING" }
                v.copy(ledger = v.ledger.map {
                    if (it == reservation) it.copy(state = receipt.state.name, messageId = receipt.platformMessageId) else it
                })
            }
        }
    }
    private fun access(id: String): Pair<MessageTarget, IntegrationConnection> = MessageAuthorizationPolicy.access(store.load().targets, connections.load(), id)
    companion object {
        private val sendMutex = Mutex()
        /** Called only after a durable PENDING record. Never retry a submission or hide a failed receipt write. */
        internal suspend fun submitReserved(
            requestId: String,
            submit: suspend () -> IntegrationSendReceipt,
            persist: (IntegrationSendReceipt) -> Unit,
        ): JSONObject {
            val unknown = IntegrationSendReceipt(IntegrationDeliveryState.UNKNOWN)
            var receipt = unknown
            var rejection: String? = null
            var saved = false
            try {
                val value = submit()
                receipt = if (value.state == IntegrationDeliveryState.ACCEPTED_BY_PLATFORM &&
                    !OutboundDelivery.validFeishuId(value.platformMessageId)) unknown else value
            } catch (e: CancellationException) { throw e }
            catch (e: IntegrationException) {
                receipt = IntegrationSendReceipt(IntegrationDeliveryState.FAILED)
                rejection = e.message
            }
            catch (_: Exception) { receipt = unknown }
            finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { persist(receipt); saved = true }
                    catch (_: Exception) { /* Keep the durable PENDING record and the original cancellation. */ }
                }
            }
            if (!saved) return result("UNKNOWN", null, false)
                .put("request_id", requestId).put("receipt_saved", false)
                .put("message", "发送后的回执保存失败，结果待核实。请先到飞书核对，不要自动重发。")
            val result = result(receipt.state.name, receipt.platformMessageId, false)
                .put("request_id", requestId).put("receipt_saved", true)
            rejection?.let { result.put("message", it) }
            return result
        }
        internal fun result(state: String, messageId: String?, duplicate: Boolean): JSONObject = JSONObject().put("ok", state == "ACCEPTED_BY_PLATFORM")
            .put("state", state).put("identity", "feishu_bot").put("execution", "background_api").put("deduplicated", duplicate)
            .put("message_id", messageId ?: JSONObject.NULL).put("recipient_read", JSONObject.NULL).put("message", when (state) {
                "ACCEPTED_BY_PLATFORM" -> "飞书已接受机器人消息；不代表对方已经收到或阅读。"
                "FAILED" -> "平台未接受消息，请检查权限、对象范围或群成员关系。"
                "CHECKED" -> "该请求已由你人工核对并关闭，未重新发送；如明确需要再发，请发起新请求。"
                else -> "发送结果不明，同一对象和内容已阻断重复提交，换请求编号也不会重发。请先到飞书核对，再到连接设置解除未决阻断。"
            })
        private fun schema(vararg names: String): JSONObject = JSONObject().put("type", "object").put("additionalProperties", false)
            .put("required", JSONArray(names.toList())).put("properties", JSONObject().apply { names.forEach { put(it, JSONObject().put("type", "string")) } })
    }
}
