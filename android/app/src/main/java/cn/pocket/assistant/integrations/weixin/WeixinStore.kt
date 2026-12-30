/* Account/cursor/replay separation follows Mika WechatStore, Apache-2.0; source: licenses/WEIXIN_SOURCES.md. */
package cn.pocket.assistant.integrations.weixin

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
import org.json.JSONObject

internal class WeixinStore(context: Context, connectionId: String) {
    init { require(connectionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) }
    private val file = AtomicFile(File(context.noBackupFilesDir, "weixin-$connectionId.bin"))
    private val alias = "pangdu-weixin-account-v1"
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun load(): WeixinRecord? = synchronized(lock) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized null
        try {
            val bytes = file.openRead().use { it.readNBytesCompat(MAX_BYTES + 1) }
            require(bytes.size in 30..MAX_BYTES && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            WeixinStoreCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        } catch (_: Exception) { throw IllegalStateException("微信绑定记录无法读取，原文件已保留，未启用接收。") }
    }
    fun save(record: WeixinRecord) = synchronized(lock) {
        val plain = WeixinStoreCodec.encode(record).toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX_BYTES - 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (e: Exception) { file.failWrite(output); throw IllegalStateException("微信绑定或防重记录未保存，已停止接收。", e) }
    }
    fun clear() = synchronized(lock) { file.delete() }
    companion object { private val lock = Any(); private const val MAX_BYTES = 256 * 1024 }
}

internal object WeixinStoreCodec {
    fun encode(record: WeixinRecord): String {
        validate(record)
        return JSONObject().put("version", 1).put("token", record.account.token).put("base", record.account.baseUrl)
            .put("bot", record.account.botId).put("owner", record.account.ownerId).put("cursor", record.cursor)
            .put("phone", record.allowPhoneControl).put("seen", JSONObject(record.seen)).toString()
    }
    fun decode(value: String): WeixinRecord {
        val obj = JSONObject(value)
        require(obj.getInt("version") == 1)
        val seen = obj.getJSONObject("seen")
        return WeixinRecord(WeixinAccount(obj.getString("token"), obj.getString("base"), obj.getString("bot"), obj.getString("owner")),
            obj.getString("cursor"), obj.getBoolean("phone"), seen.keys().asSequence().associateWith { seen.getLong(it) }).also(::validate)
    }
    private fun validate(record: WeixinRecord) {
        require(record.account.token.length in 1..4096 && record.account.ownerId.length in 1..300 && record.account.botId.length in 1..300)
        WeixinProtocol.trustedBase(record.account.baseUrl)
        require(record.cursor.length <= 65536 && record.seen.size <= WeixinGate.MAX_SEEN)
        require(record.seen.all { (id, at) -> id.length in 1..180 && at > 0 })
    }
}
