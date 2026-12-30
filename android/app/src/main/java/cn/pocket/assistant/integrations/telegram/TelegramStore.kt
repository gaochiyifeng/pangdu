package cn.pocket.assistant.integrations.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Telegram 机器人配置：token 只存本机加密文件，和 API Key 一样不进日志、不上传。 */
data class TelegramConfig(
    val token: String,
    val username: String = "",
    val chatId: Long = 0L,
    val userId: Long = 0L,
    val lastUpdateId: Long = -1L
) {
    val hasPersonalBinding: Boolean get() = TelegramApi.hasPersonalBinding(chatId, userId)

    companion object {
        /** Old encrypted payloads have chatId only; absence of a user binding must remain deny-all. */
        fun fromStoredJson(json: JSONObject): TelegramConfig? {
            val token = json.optString("token", "")
            if (token.isBlank()) return null
            return TelegramConfig(token, json.optString("username", ""), json.optLong("chatId", 0L),
                json.optLong("userId", 0L), json.optLong("lastUpdateId", -1L))
        }
    }
}

class TelegramStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "telegram-bot.bin"))
    private val alias = "pangdu-telegram-bot-v1"

    companion object {
        /** Every TelegramStore instance targets the same file; serialize all in-process access. */
        private val processLock = Any()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    fun load(): TelegramConfig? = synchronized(processLock) {
        if (!file.baseFile.exists()) return@synchronized null
        runCatching {
            val bytes = file.openRead().use { it.readBytes() }
            require(bytes.size > 29 && bytes[0] == 3.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
            TelegramConfig.fromStoredJson(json)
        }.getOrNull()
    }

    fun save(config: TelegramConfig?) = synchronized(processLock) {
        if (config == null) {
            file.delete()
            return@synchronized
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val payload = JSONObject().put("token", config.token).put("username", config.username)
            .put("chatId", config.chatId).put("userId", config.userId).put("lastUpdateId", config.lastUpdateId)
            .toString().toByteArray(Charsets.UTF_8)
        val bytes = byteArrayOf(3) + cipher.iv + cipher.doFinal(payload)
        val stream = file.startWrite()
        try {
            stream.write(bytes); file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream); throw e
        }
    }

    /** Keep the latest binding and cursor if the same bot token is revalidated. */
    fun saveVerifiedBot(token: String, username: String): TelegramConfig = synchronized(processLock) {
        val current = load()?.takeIf { it.token == token }
        val updated = current?.copy(username = username) ?: TelegramConfig(token, username)
        save(updated)
        updated
    }

    fun bindPersonalChat(token: String, chatId: Long, userId: Long): TelegramConfig? = synchronized(processLock) {
        val current = load() ?: return@synchronized null
        if (current.token != token || current.hasPersonalBinding || !TelegramApi.hasPersonalBinding(chatId, userId)) {
            return@synchronized null
        }
        current.copy(chatId = chatId, userId = userId).also(::save)
    }

    fun revokePersonalChat(): TelegramConfig? = synchronized(processLock) {
        val current = load() ?: return@synchronized null
        if (!current.hasPersonalBinding) return@synchronized null
        current.copy(chatId = 0L, userId = 0L).also(::save)
    }

    fun advanceUpdateId(token: String, updateId: Long): Boolean = synchronized(processLock) {
        val current = load() ?: return@synchronized false
        if (current.token != token || updateId < 0) return@synchronized false
        if (!TelegramApi.isNewUpdate(current.lastUpdateId, updateId)) return@synchronized false
        save(current.copy(lastUpdateId = updateId))
        true
    }
}
