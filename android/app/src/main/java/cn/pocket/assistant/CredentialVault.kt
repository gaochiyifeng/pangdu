package cn.pocket.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encryption backend for [CredentialVault]. Production uses AndroidKeyStore AES-256-GCM;
 * JVM unit tests can supply an in-process AES-256-GCM [SecretKey] without weakening the crypto format.
 */
interface VaultCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
}

class AndroidKeystoreVaultCipher(private val alias: String) : VaultCipher {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return byteArrayOf(FORMAT_V1) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > HEADER_LEN + 16 && blob[0] == FORMAT_V1) { "加密凭据格式不正确。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(1, HEADER_LEN)))
        return cipher.doFinal(blob.copyOfRange(HEADER_LEN, blob.size))
    }

    private companion object {
        const val FORMAT_V1: Byte = 1
        const val HEADER_LEN = 13 // 1 byte version + 12 byte GCM IV
    }
}

class AesGcmKeyVaultCipher(private val secretKey: SecretKey) : VaultCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > 29 && blob[0] == 1.toByte()) { "加密凭据格式不正确。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, blob.copyOfRange(1, 13)))
        return cipher.doFinal(blob.copyOfRange(13, blob.size))
    }

    companion object {
        fun random(): AesGcmKeyVaultCipher {
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            return AesGcmKeyVaultCipher(gen.generateKey())
        }
    }
}

interface VaultStorage {
    fun readBytes(): ByteArray?
    fun writeBytes(data: ByteArray)
    fun clear()
}

class AtomicFileVaultStorage(private val baseFile: File) : VaultStorage {
    private val backupFile = File(baseFile.path + ".bak")
    private val tempFile = File(baseFile.path + ".tmp")

    override fun readBytes(): ByteArray? {
        val src = when {
            baseFile.isFile -> baseFile
            backupFile.isFile -> backupFile
            else -> return null
        }
        return src.readBytes()
    }

    override fun writeBytes(data: ByteArray) {
        baseFile.parentFile?.mkdirs()
        FileOutputStream(tempFile).use { fos ->
            fos.write(data)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (baseFile.exists()) {
            backupFile.delete()
            if (!baseFile.renameTo(backupFile)) {
                baseFile.delete()
            }
        }
        if (!tempFile.renameTo(baseFile)) {
            tempFile.copyTo(baseFile, overwrite = true)
            tempFile.delete()
        }
        backupFile.delete()
    }

    override fun clear() {
        baseFile.delete()
        backupFile.delete()
        tempFile.delete()
    }
}

class InMemoryVaultStorage : VaultStorage {
    @Volatile
    private var bytes: ByteArray? = null

    override fun readBytes(): ByteArray? = bytes?.copyOf()
    override fun writeBytes(data: ByteArray) { bytes = data.copyOf() }
    override fun clear() { bytes = null }
}

/**
 * Hardware-backed (AndroidKeyStore AES-256-GCM) encrypted key-value vault stored in `noBackupFilesDir`.
 * Used for sensitive authentication tokens and local reverse-control access passwords.
 */
class CredentialVault(
    private val storage: VaultStorage,
    private val cipher: VaultCipher,
) {
    constructor(context: Context, fileName: String, keystoreAlias: String) : this(
        storage = AtomicFileVaultStorage(File(context.applicationContext.noBackupFilesDir, fileName)),
        cipher = AndroidKeystoreVaultCipher(keystoreAlias),
    )

    private val lock = Any()

    fun readMap(): Map<String, String> = synchronized(lock) {
        val blob = storage.readBytes() ?: return@synchronized emptyMap()
        val raw = cipher.decrypt(blob)
        val obj = JSONObject(String(raw, Charsets.UTF_8))
        val out = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optString(k, "")
        }
        out
    }

    fun writeMap(values: Map<String, String>) = synchronized(lock) {
        val obj = JSONObject()
        values.forEach { (k, v) -> obj.put(k, v) }
        val plain = obj.toString().toByteArray(Charsets.UTF_8)
        storage.writeBytes(cipher.encrypt(plain))
    }

    fun clear() = synchronized(lock) {
        storage.clear()
    }

    companion object {
        internal fun inMemoryForTests(): CredentialVault =
            CredentialVault(InMemoryVaultStorage(), AesGcmKeyVaultCipher.random())
    }
}
