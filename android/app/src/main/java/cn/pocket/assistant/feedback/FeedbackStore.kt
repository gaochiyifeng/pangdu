package cn.pocket.assistant.feedback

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

internal interface FeedbackPersistence {
    fun load(): FeedbackStored
    fun save(value: FeedbackStored)
}

/** Contact information and private receipt tokens never enter SharedPreferences, backups or logs. */
internal class FeedbackEncryptedStore(context: Context) : FeedbackPersistence {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "feedback-v1.bin"))
    private val alias = "pangdu-feedback-v1"

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    override fun load(): FeedbackStored {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return FeedbackStored()
        val bytes = file.openRead().use { it.readNBytesCompat(FeedbackCodec.MAX_STORE_BYTES + 1) }
        require(bytes.size in 30..FeedbackCodec.MAX_STORE_BYTES && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        return FeedbackCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
    }

    override fun save(value: FeedbackStored) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = byteArrayOf(1) + cipher.iv + cipher.doFinal(FeedbackCodec.encode(value).toByteArray(Charsets.UTF_8))
        require(encrypted.size <= FeedbackCodec.MAX_STORE_BYTES)
        val output = file.startWrite()
        try { output.write(encrypted); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
    }
}
