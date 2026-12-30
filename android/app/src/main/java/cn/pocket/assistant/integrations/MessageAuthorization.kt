package cn.pocket.assistant.integrations

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cn.pocket.assistant.storage.readNBytesCompat
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class MessageTarget(
    val id: String = UUID.randomUUID().toString(), val connectionId: String, val fingerprint: String,
    val label: String, val receiveIdType: String, val receiveId: String, val enabled: Boolean = false
) {
    fun validate(): MessageTarget {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && connectionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "接收对象标识无效。" }
        require(fingerprint.matches(Regex("[a-f0-9]{64}"))) { "请重新验证应用凭据。" }
        require(label.isNotBlank() && label.length <= 60 && label.none(Char::isISOControl)) { "请填写 1–60 字的对象名称。" }
        val prefix = when (receiveIdType) { "open_id" -> "ou_"; "chat_id" -> "oc_"; else -> error("仅支持飞书用户 Open ID 或群 Chat ID。") }
        require(receiveId.startsWith(prefix) && receiveId.matches(Regex("[A-Za-z0-9_-]{4,180}"))) { "请填写对应应用下的 ${if (receiveIdType == "open_id") "ou_ 用户 ID" else "oc_ 群 ID"}。" }
        return this
    }
}

internal data class MessageLedger(val requestId: String, val contentHash: String, val state: String, val messageId: String? = null,
    val targetId: String? = null, val connectionId: String? = null, val targetLabel: String? = null, val createdAt: Long = 0, val appId: String? = null)
internal data class MessageAuthorization(val targets: List<MessageTarget> = emptyList(), val ledger: List<MessageLedger> = emptyList())

internal object MessageAuthorizationPolicy {
    fun access(targets: List<MessageTarget>, connections: List<IntegrationConnection>, id: String): Pair<MessageTarget, IntegrationConnection> {
        val target = targets.firstOrNull { it.id == id && it.enabled }?.validate() ?: error("这个接收对象尚未授权或授权已关闭。")
        val connection = connections.firstOrNull { it.id == target.connectionId && it.platformId == "feishu" } ?: error("对应飞书连接已移除。")
        require(connection.credentialState() == IntegrationCredentialState.VERIFIED && connection.fingerprint() == target.fingerprint) { "飞书凭据发生变化，请重新验证并重新授权对象。" }
        return target to connection
    }
    fun contentHash(target: MessageTarget, connection: IntegrationConnection, text: String): String = MessageDigest.getInstance("SHA-256")
        .digest("feishu_bot\n${connection.fields.getValue("app_id")}\n${target.receiveIdType}\n${target.receiveId}\n$text".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    fun replay(ledger: List<MessageLedger>, requestId: String, hash: String): MessageLedger? {
        ledger.firstOrNull { it.requestId == requestId }?.let {
            require(it.contentHash == hash) { "该发送标识已用于另一条消息，已拒绝重复使用。" }
            return it
        }
        // A new model-generated UUID must not bypass an uncertain submission.
        return ledger.firstOrNull { it.contentHash == hash && it.state in setOf("PENDING", "UNKNOWN") }
    }
}

/** Recipient grants and send reservations survive process death. No credentials or message bodies are stored here. */
internal class MessageAuthorizationStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "message-authorizations.bin"))
    private fun key(): SecretKey {
        val alias = "pangdu-message-authorization-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun load(): MessageAuthorization = synchronized(lock) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized MessageAuthorization()
        try {
            val bytes = file.openRead().use { it.readNBytesCompat(2 * 1024 * 1024 + 1) }
            require(bytes.size in 30..2 * 1024 * 1024 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            MessageAuthorizationCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        } catch (_: Exception) { throw IntegrationException("消息授权记录无法读取；已停止发送，原文件保留。") }
    }
    fun update(change: (MessageAuthorization) -> MessageAuthorization): MessageAuthorization = synchronized(lock) {
        val next = change(load())
        try {
            val plain = MessageAuthorizationCodec.encode(next).toByteArray(Charsets.UTF_8)
            require(plain.size <= 2000 * 1024)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
            next
        } catch (e: IntegrationException) { throw e }
        catch (_: Exception) { throw IntegrationException("消息授权或发送记录保存失败，已停止发送。") }
    }
    companion object { private val lock = Any() }
}

internal object MessageAuthorizationCodec {
    fun encode(value: MessageAuthorization): String {
        require(value.targets.size <= 100 && value.targets.map { it.id }.distinct().size == value.targets.size)
        require(value.ledger.size <= 2000)
        return JSONObject().put("version", 1).put("targets", JSONArray(value.targets.map { t -> t.validate(); JSONObject()
            .put("id", t.id).put("connection", t.connectionId).put("fingerprint", t.fingerprint).put("label", t.label)
            .put("type", t.receiveIdType).put("recipient", t.receiveId).put("enabled", t.enabled) }))
            .put("ledger", JSONArray(value.ledger.map { JSONObject().put("request", it.requestId).put("hash", it.contentHash).put("state", it.state).put("message", it.messageId)
                .put("target", it.targetId).put("connection", it.connectionId).put("label", it.targetLabel).put("created", it.createdAt).put("app_id", it.appId) })).toString()
    }
    fun decode(text: String): MessageAuthorization {
        val root = JSONObject(text); require(root.getInt("version") == 1)
        val targets = root.getJSONArray("targets"); val ledger = root.getJSONArray("ledger")
        require(targets.length() <= 100 && ledger.length() <= 2000)
        val value = MessageAuthorization((0 until targets.length()).map { i -> val t = targets.getJSONObject(i)
            MessageTarget(t.getString("id"), t.getString("connection"), t.getString("fingerprint"), t.getString("label"), t.getString("type"), t.getString("recipient"), t.getBoolean("enabled")).validate()
        }, (0 until ledger.length()).map { i -> val t = ledger.getJSONObject(i)
            fun optional(key: String) = t.optString(key).takeIf { it.isNotBlank() && it != "null" }
            val id = (t.opt("message") as? String)?.takeIf(OutboundDelivery::validFeishuId)
            val savedState = t.getString("state")
            // Earlier versions could coerce a JSON null into the literal message ID "null".
            val state = if (savedState == "ACCEPTED_BY_PLATFORM" && id == null) "UNKNOWN" else savedState
            MessageLedger(t.getString("request"), t.getString("hash"), state, id, optional("target"), optional("connection"), optional("label"), t.optLong("created", 0), optional("app_id")) })
        require(value.targets.map { it.id }.distinct().size == value.targets.size)
        require(value.ledger.all { it.requestId.matches(Regex("[A-Za-z0-9_-]{8,50}")) && it.contentHash.matches(Regex("[a-f0-9]{64}")) && it.state in setOf("PENDING", "ACCEPTED_BY_PLATFORM", "UNKNOWN", "FAILED", "CHECKED") && it.createdAt >= 0 && (it.targetLabel?.length ?: 0) <= 60 })
        return value
    }
}
