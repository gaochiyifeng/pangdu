package cn.pocket.assistant.integrations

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

/** Platform credentials never share the model credential store or enter model prompts. */
internal class IntegrationStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "message-integrations.bin"))
    private val alias = "pangdu-message-integrations-v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    @Synchronized fun load(): List<IntegrationConnection> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        try {
            val bytes = file.openRead().use { it.readNBytesCompat(MAX_BYTES + 1) }
            require(bytes.size in 30..MAX_BYTES && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            return IntegrationCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        } catch (_: Exception) {
            throw IntegrationException("接入配置暂时无法解密或读取。原文件已保留，请重试；本页不会覆盖它。")
        }
    }

    @Synchronized fun save(connections: List<IntegrationConnection>) {
        try {
            val plain = IntegrationCodec.encode(connections).toByteArray(Charsets.UTF_8)
            require(plain.size <= MAX_BYTES - 32)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) }
            catch (e: Exception) { file.failWrite(stream); throw e }
        } catch (_: Exception) {
            throw IntegrationException("接入配置未能保存。请检查存储空间后重试。")
        }
    }

    private companion object { const val MAX_BYTES = 256 * 1024 }
}
