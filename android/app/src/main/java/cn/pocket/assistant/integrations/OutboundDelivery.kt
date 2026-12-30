package cn.pocket.assistant.integrations

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject

/** A 503 with Retry-After: 0 can otherwise produce a follow-up POST even with connection retries off. */
internal fun RequestBody.singleSubmission(): RequestBody {
    val body = this
    return object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }
}

/** Missing or malformed evidence must not release the pending-send reservation. */
internal object OutboundDelivery {
    private val messageId = Regex("[A-Za-z0-9_-]{1,200}")
    fun validFeishuId(value: String?) = value != null && !value.equals("null", ignoreCase = true) && messageId.matches(value)

    // Timeouts, redirects and gateway/server errors do not prove non-submission.
    fun rejectedHttp(code: Int) = when (code) {
        400, 401, 403, 404, 405, 413, 415, 422, 429 -> true
        else -> false
    }

    fun envelope(raw: String): JSONObject = try {
        // Android's JSONObject accepts trailing garbage and other non-JSON input.
        require(Json.parseToJsonElement(raw) is JsonObject)
        JSONObject(raw)
    } catch (_: Exception) {
        throw IOException("平台回执格式无法识别，发送结果未知。")
    }

    fun code(json: JSONObject, key: String): Int? = when (val value = json.opt(key)) {
        is Int -> value
        is Long -> value.toInt().takeIf { it.toLong() == value }
        else -> null
    }

    fun feishu(json: JSONObject): IntegrationSendReceipt {
        val code = code(json, "code")
        val data = json.optJSONObject("data")
        val id = data?.opt("message_id") as? String
        return when {
            code == 0 && validFeishuId(id) -> IntegrationSendReceipt(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM, id)
            code != null && code != 0 && data?.has("message_id") != true -> IntegrationSendReceipt(IntegrationDeliveryState.FAILED)
            else -> IntegrationSendReceipt(IntegrationDeliveryState.UNKNOWN)
        }
    }
}
