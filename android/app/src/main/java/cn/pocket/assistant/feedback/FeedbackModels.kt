package cn.pocket.assistant.feedback

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val FEEDBACK_WEBSITE = "https://portal.example.com/"
internal const val FEEDBACK_ENDPOINT = "https://portal.example.com/api/v1/feedback"
internal val feedbackKinds = linkedMapOf("bug" to "问题反馈", "feature" to "功能建议", "other" to "其他")
internal val feedbackStatuses = mapOf("received" to "已收到", "planned" to "已列入计划", "in_progress" to "处理中", "done" to "已完成", "declined" to "暂不采纳")
internal const val MAX_FEEDBACK_RECEIPTS = 20

internal class FeedbackException(val code: String, message: String) : Exception(message)

/** The first attempt's metadata is frozen, including across app upgrades and uncertain network failures. */
internal data class FeedbackDraft(
    val kind: String = "feature",
    val message: String = "",
    val contact: String = "",
    val includeSystemInfo: Boolean = false,
    val clientRequestId: String = UUID.randomUUID().toString(),
    val attemptedVersion: String? = null,
    val attemptedOsVersion: String? = null
) {
    fun validate() {
        if (kind !in feedbackKinds) throw FeedbackException("invalid_kind", "请选择反馈类型。")
        if (message.trim().length !in 10..4000) throw FeedbackException("invalid_message", "请填写 10–4000 字的反馈内容。")
        if (contact.length > 200) throw FeedbackException("invalid_contact", "联系方式不能超过 200 字。")
        if (!isRequestId(clientRequestId)) throw FeedbackException("invalid_request_id", "草稿编号无效，请重新填写。")
    }

    fun payload(): JSONObject {
        validate()
        val version = attemptedVersion ?: throw FeedbackException("missing_version", "请重新提交反馈。")
        return JSONObject().put("kind", kind).put("message", message.trim()).put("contact", contact.trim())
            .put("platform", "android").put("appVersion", version).put("clientRequestId", clientRequestId)
            .apply { if (includeSystemInfo) attemptedOsVersion?.let { put("osVersion", it) } }
    }
}

internal data class FeedbackReceipt(
    val id: String,
    val lookupToken: String,
    val status: String,
    val createdAt: String,
    val updatedAt: String = createdAt,
    val reply: String = "",
    val summary: String = ""
) {
    override fun toString(): String = "FeedbackReceipt(id=$id, status=$status, lookupToken=<redacted>)"
}

internal data class FeedbackStored(val draft: FeedbackDraft = FeedbackDraft(), val receipts: List<FeedbackReceipt> = emptyList())
internal data class FeedbackUiState(
    val loading: Boolean = true,
    val writable: Boolean = false,
    val draft: FeedbackDraft = FeedbackDraft(),
    val receipts: List<FeedbackReceipt> = emptyList(),
    val submitting: Boolean = false,
    val refreshingId: String? = null,
    val notice: String = "",
    val error: String = ""
)

internal fun isRequestId(value: String): Boolean = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").matches(value)
internal fun validReceiptId(value: String): Boolean = Regex("[A-Za-z0-9_-]{1,128}").matches(value)
internal fun validLookupToken(value: String): Boolean = value.length in 16..512 && value.all { it.code in 33..126 }

internal object FeedbackCodec {
    const val MAX_STORE_BYTES = 512 * 1024
    private fun required(json: JSONObject, name: String, limit: Int): String {
        val value = json.opt(name) as? String ?: throw FeedbackException("invalid_response", "反馈服务返回的内容不完整，请稍后重试。")
        if (value.isBlank() || value.length > limit) throw FeedbackException("invalid_response", "反馈服务返回的内容不完整，请稍后重试。")
        return value
    }

    fun receipt(json: JSONObject, token: String? = null, expectedId: String? = null): FeedbackReceipt {
        val id = required(json, "id", 128)
        val status = required(json, "status", 32)
        val secret = token ?: required(json, "lookupToken", 512)
        if (!validReceiptId(id) || (expectedId != null && id != expectedId) || status !in feedbackStatuses || !validLookupToken(secret))
            throw FeedbackException("invalid_response", "反馈回执校验失败，请稍后重试。")
        val created = required(json, "createdAt", 80)
        val updated = if (json.has("updatedAt")) required(json, "updatedAt", 80) else created
        val reply = if (json.isNull("reply")) "" else (json.opt("reply") as? String
            ?: throw FeedbackException("invalid_response", "反馈回复格式不正确。"))
        if (reply.length > 8000) throw FeedbackException("invalid_response", "反馈回复过长，请稍后重试。")
        return FeedbackReceipt(id, secret, status, created, updated, reply)
    }

    fun encode(stored: FeedbackStored): String {
        val d = stored.draft
        val draft = JSONObject().put("kind", d.kind).put("message", d.message).put("contact", d.contact)
            .put("includeSystemInfo", d.includeSystemInfo).put("clientRequestId", d.clientRequestId)
            .put("attemptedVersion", d.attemptedVersion).put("attemptedOsVersion", d.attemptedOsVersion)
        val receipts = JSONArray()
        stored.receipts.take(MAX_FEEDBACK_RECEIPTS).forEach { item ->
            receipts.put(JSONObject().put("id", item.id).put("lookupToken", item.lookupToken).put("status", item.status)
                .put("createdAt", item.createdAt).put("updatedAt", item.updatedAt).put("reply", item.reply).put("summary", item.summary))
        }
        return JSONObject().put("version", 1).put("draft", draft).put("receipts", receipts).toString()
    }

    fun decode(text: String): FeedbackStored {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_STORE_BYTES)
        val json = JSONObject(text)
        require(json.getInt("version") == 1)
        val d = json.getJSONObject("draft")
        val draft = FeedbackDraft(d.getString("kind"), d.getString("message"), d.getString("contact"),
            d.getBoolean("includeSystemInfo"), d.getString("clientRequestId"),
            d.optString("attemptedVersion").takeIf { it.isNotBlank() }, d.optString("attemptedOsVersion").takeIf { it.isNotBlank() })
        require(draft.kind in feedbackKinds && draft.message.length <= 4000 && draft.contact.length <= 200 && isRequestId(draft.clientRequestId))
        require((draft.attemptedVersion?.length ?: 0) <= 80 && (draft.attemptedOsVersion?.length ?: 0) <= 80)
        require(draft.includeSystemInfo || draft.attemptedOsVersion == null)
        val array = json.getJSONArray("receipts")
        require(array.length() <= MAX_FEEDBACK_RECEIPTS)
        val receipts = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val summary = item.optString("summary")
            require(summary.length <= 200)
            receipt(item).copy(summary = summary)
        }
        require(receipts.map { it.id }.distinct().size == receipts.size)
        return FeedbackStored(draft, receipts)
    }
}
