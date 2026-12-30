package cn.pocket.assistant.extensions.mcp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import cn.pocket.assistant.storage.readNBytesCompat
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface McpPersistence {
    fun load(): McpStored
    fun save(value: McpStored)
}

/** Only this module owns this file; the application-wide repository serializes updates. */
internal class McpEncryptedStore(context: Context) : McpPersistence {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "mcp-connections.bin"))
    private val alias = "pangdu-mcp-v1"
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    override fun load(): McpStored {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return McpStored()
        val bytes = file.openRead().use { it.readNBytesCompat(McpLimits.MAX_STORE_BYTES + 1) }
        require(bytes.size in 30..McpLimits.MAX_STORE_BYTES && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        return McpStoreCodec.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
    }
    override fun save(value: McpStored) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(McpStoreCodec.encode(value).toByteArray(Charsets.UTF_8))
        require(bytes.size <= McpLimits.MAX_STORE_BYTES)
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
    }
}
