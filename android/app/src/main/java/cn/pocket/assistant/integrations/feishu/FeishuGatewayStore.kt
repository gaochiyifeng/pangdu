package cn.pocket.assistant.integrations.feishu

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import cn.pocket.assistant.storage.readNBytesCompat
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Binding and replay IDs are separate from credentials; both stores use Android Keystore. */
internal class FeishuGatewayStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "feishu-gateway-access.bin"))
    private val alias = "pangdu-feishu-gateway-access-v1"
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized fun load(): Map<String, FeishuGatewayRecord> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyMap()
        try {
            val bytes = file.openRead().use { it.readNBytesCompat(MAX_BYTES + 1) }
            require(bytes.size in 30..MAX_BYTES && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            return FeishuGatewayCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        } catch (_: Exception) { throw IllegalStateException("飞书绑定记录无法读取，原文件已保留；未启用远程控制。") }
    }
    @Synchronized fun save(records: Map<String, FeishuGatewayRecord>) {
        try {
            val plain = FeishuGatewayCodec.encode(records).toByteArray(Charsets.UTF_8)
            require(plain.size <= MAX_BYTES - 32)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) }
            catch (e: Exception) { file.failWrite(stream); throw e }
        } catch (_: Exception) { throw IllegalStateException("飞书绑定或去重记录未能保存，已停止处理消息。") }
    }
    companion object { private const val MAX_BYTES = 4 * 1024 * 1024 }
}

internal object FeishuGatewayCodec {
    fun encode(records: Map<String, FeishuGatewayRecord>): String {
        require(records.size <= 32)
        val values = JSONArray()
        records.forEach { (id, record) ->
            validate(record)
            require(id == record.access.connectionId)
            val access = record.access
            values.put(JSONObject().put("connection_id", id).put("fingerprint", access.credentialFingerprint)
                .put("sender_open_id", access.senderOpenId).put("phone_control", access.allowPhoneControl)
                .put("bound_chat_id", access.boundChatId)
                .put("seen", JSONObject(record.seenMessageIds)).put("events", JSONObject(record.seenEventIds)))
        }
        return JSONObject().put("version", 1).put("records", values).toString()
    }
    fun decode(value: String): Map<String, FeishuGatewayRecord> {
        val root = JSONObject(value)
        require(root.getInt("version") == 1)
        val values = root.getJSONArray("records")
        require(values.length() <= 32)
        val records = (0 until values.length()).map { index ->
            val item = values.getJSONObject(index)
            val seen = item.getJSONObject("seen")
            // Records saved before the chat/event fields existed still contain valid message IDs.
            val events = if (item.has("events")) item.getJSONObject("events") else JSONObject()
            val access = FeishuGatewayAccess(item.getString("connection_id"), item.getString("fingerprint"),
                if (item.has("sender_open_id") && !item.isNull("sender_open_id")) item.getString("sender_open_id") else null,
                item.getBoolean("phone_control"),
                if (item.has("bound_chat_id")) requireNotNull(item.opt("bound_chat_id") as? String) else null)
            FeishuGatewayRecord(access, seen.keys().asSequence().associateWith { seen.getLong(it) },
                events.keys().asSequence().associateWith { events.getLong(it) }).also(::validate)
        }
        require(records.map { it.access.connectionId }.distinct().size == records.size)
        return records.associateBy { it.access.connectionId }
    }
    private fun validate(record: FeishuGatewayRecord) {
        val access = record.access
        require(access.connectionId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        require(access.credentialFingerprint.matches(Regex("[a-f0-9]{64}")))
        require(access.senderOpenId == null || access.senderOpenId.matches(Regex("ou_[A-Za-z0-9_-]{1,160}")))
        require(access.senderOpenId != null || !access.allowPhoneControl)
        require(access.boundChatId == null || (access.senderOpenId != null && FeishuGatewaySession.ID.matches(access.boundChatId)))
        require(record.seenMessageIds.size <= FeishuGatewaySession.MAX_SEEN)
        require(record.seenMessageIds.all { (id, at) -> id.matches(Regex("[A-Za-z0-9_-]{1,180}")) && at > 0 })
        require(record.seenEventIds.size <= FeishuGatewaySession.MAX_SEEN)
        require(record.seenEventIds.all { (id, at) -> FeishuGatewaySession.ID.matches(id) && at > 0 })
    }
}
