package cn.pocket.assistant.integrations

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

enum class IntegrationCredentialState(val label: String) {
    UNCONFIGURED("未配置完整"), SAVED("已保存 · 未验证"), VERIFIED("凭据已验证")
}

data class IntegrationConnection(
    val id: String = UUID.randomUUID().toString(),
    val platformId: String,
    val label: String,
    val fields: Map<String, String> = emptyMap(),
    val verifiedAt: Long = 0,
    val verifiedFingerprint: String = "",
    val verifiedDetail: String = ""
) {
    override fun toString(): String = "IntegrationConnection(id=$id, platformId=$platformId, credentials=[redacted])"

    fun fingerprint(): String {
        val body = JSONObject().put("platform", platformId).put("label", label)
            .put("fields", JSONArray(fields.toSortedMap().map { JSONArray(listOf(it.key, it.value)) })).toString()
        return MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun credentialState(): IntegrationCredentialState {
        val platform = IntegrationCatalog.find(platformId) ?: return IntegrationCredentialState.UNCONFIGURED
        if (platform.fields.any { it.required && fields[it.key].isNullOrBlank() }) return IntegrationCredentialState.UNCONFIGURED
        return if (platform.credentialTestAvailable && verifiedAt > 0 && verifiedFingerprint == fingerprint()) IntegrationCredentialState.VERIFIED else IntegrationCredentialState.SAVED
    }

    fun withoutVerification(): IntegrationConnection = copy(verifiedAt = 0, verifiedFingerprint = "", verifiedDetail = "")

    fun edited(newLabel: String, newFields: Map<String, String>): IntegrationConnection =
        copy(label = newLabel, fields = newFields.toMap()).withoutVerification()

    fun verified(result: IntegrationVerification, now: Long = System.currentTimeMillis()): IntegrationConnection {
        require(IntegrationCatalog.find(platformId)?.credentialTestAvailable == true)
        require(result.platformId == platformId && result.configFingerprint == fingerprint())
        return copy(verifiedAt = now, verifiedFingerprint = fingerprint(), verifiedDetail = result.summary)
    }
}

data class IntegrationVerification(val platformId: String, val configFingerprint: String, val summary: String)

class IntegrationException(message: String) : Exception(message)

object IntegrationValidation {
    const val MAX_CONNECTIONS = 32
    const val MAX_FIELD_LENGTH = 4096

    fun normalize(connection: IntegrationConnection, requireComplete: Boolean = false): IntegrationConnection {
        val platform = IntegrationCatalog.find(connection.platformId) ?: throw IntegrationException("该平台模板暂不受支持。")
        if (!Regex("[a-zA-Z0-9_-]{1,80}").matches(connection.id)) throw IntegrationException("连接标识不正确。")
        val label = connection.label.trim()
        if (label.isBlank() || label.length > 60 || label.any { it.isISOControl() }) throw IntegrationException("请填写 1–60 字的接入名称。")
        if (connection.fields.keys.any { key -> platform.fields.none { it.key == key } }) throw IntegrationException("配置包含未支持的字段。")
        val fields = platform.fields.associate { field ->
            val value = connection.fields[field.key].orEmpty().trim()
            if (value.length > MAX_FIELD_LENGTH || value.any { it.isISOControl() }) throw IntegrationException("${field.label} 格式不正确或过长。")
            if (requireComplete && field.required && value.isBlank()) throw IntegrationException("请填写 ${field.label}。")
            if (value.isNotBlank() && field.kind == IntegrationFieldKind.HTTPS_URL) {
                val parsed = value.toHttpUrlOrNull()
                if (parsed == null || !parsed.isHttps || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
                    throw IntegrationException("${field.label} 需要 HTTPS 地址，不应包含凭据、查询参数或片段。")
                }
            }
            field.key to value
        }.filterValues { it.isNotEmpty() }
        val normalized = connection.copy(label = label, fields = fields)
        return if (normalized.verifiedFingerprint == normalized.fingerprint()) normalized else normalized.withoutVerification()
    }
}

/** JSON is used only inside the encrypted store; never export or log this representation. */
internal object IntegrationCodec {
    fun encode(connections: List<IntegrationConnection>): String {
        require(connections.size <= IntegrationValidation.MAX_CONNECTIONS)
        require(connections.map { it.id }.distinct().size == connections.size)
        val values = JSONArray()
        connections.forEach { original ->
            val c = IntegrationValidation.normalize(original)
            values.put(JSONObject().put("id", c.id).put("platform", c.platformId).put("label", c.label)
                .put("fields", JSONObject(c.fields)).put("verified_at", c.verifiedAt)
                .put("verified_fingerprint", c.verifiedFingerprint).put("verified_detail", c.verifiedDetail.take(240)))
        }
        return JSONObject().put("version", 1).put("connections", values).toString()
    }

    fun decode(value: String): List<IntegrationConnection> {
        val root = JSONObject(value)
        require(root.getInt("version") == 1)
        val values = root.getJSONArray("connections")
        require(values.length() <= IntegrationValidation.MAX_CONNECTIONS)
        val result = (0 until values.length()).map { index ->
            val item = values.getJSONObject(index)
            val fields = item.getJSONObject("fields")
            require(fields.length() <= 16)
            IntegrationValidation.normalize(IntegrationConnection(item.getString("id"), item.getString("platform"), item.getString("label"),
                fields.keys().asSequence().associateWith { fields.getString(it) }, item.optLong("verified_at", 0),
                item.optString("verified_fingerprint", ""), item.optString("verified_detail", "").take(240)))
        }
        require(result.map { it.id }.distinct().size == result.size)
        return result
    }
}

/** Shared outbound seam for additional platforms; phone-side gateways manage their own bound replies. */
interface IntegrationMessageTransport {
    val platformId: String
    suspend fun send(request: IntegrationOutboundRequest): IntegrationSendReceipt
}

data class IntegrationOutboundRequest(
    val connectionId: String,
    val targetId: String,
    val text: String,
    val idempotencyKey: String,
    val authorizationId: String
) {
    override fun toString(): String = "IntegrationOutboundRequest(connectionId=$connectionId, content=[redacted])"
}

enum class IntegrationDeliveryState { ACCEPTED_BY_PLATFORM, UNKNOWN, FAILED }
data class IntegrationSendReceipt(val state: IntegrationDeliveryState, val platformMessageId: String? = null)
