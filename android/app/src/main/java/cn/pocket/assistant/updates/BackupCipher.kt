package cn.pocket.assistant.updates

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password is supplied only for this operation. Never uses the installation's Keystore key. */
internal object BackupCipher {
    private val magic = "PDBK\u0001".toByteArray()
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    const val MAX_PAYLOAD = 8 * 1024 * 1024
    private val header = magic.size + SALT + IV
    private val random = SecureRandom()

    fun read(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val size = input.read(block)
            if (size < 0) break
            require(size > 0 && out.size() + size <= MAX_PAYLOAD + header + TAG)
            out.write(block, 0, size)
        }
        return out.toByteArray()
    }

    fun encrypt(data: ByteArray, password: CharArray): ByteArray {
        require(data.size in 1..MAX_PAYLOAD)
        val prefix = magic + ByteArray(SALT + IV).also(random::nextBytes)
        return prefix + cipher(Cipher.ENCRYPT_MODE, prefix, password).doFinal(data)
    }

    fun decrypt(data: ByteArray, password: CharArray): ByteArray {
        require(data.size in (header + TAG + 1)..(MAX_PAYLOAD + header + TAG))
        require(data.copyOf(magic.size).contentEquals(magic))
        return cipher(Cipher.DECRYPT_MODE, data.copyOf(header), password)
            .doFinal(data, header, data.size - header)
    }

    private fun cipher(mode: Int, prefix: ByteArray, password: CharArray): Cipher {
        require(password.size in 12..128 && password.any { !it.isWhitespace() })
        val salt = prefix.copyOfRange(magic.size, magic.size + SALT)
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, prefix, header - IV, IV))
                updateAAD(prefix)
            }
        } finally {
            key.fill(0)
        }
    }
}
