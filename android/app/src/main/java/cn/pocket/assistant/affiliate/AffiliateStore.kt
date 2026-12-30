package cn.pocket.assistant.affiliate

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

/** Pure JSON codec for the affiliate credential map, so storage can be tested on the JVM. */
object AffiliateCredentials {
    fun encode(all: Map<String, Map<String, String>>): String {
        val root = JSONObject()
        all.forEach { (platform, fields) ->
            val o = JSONObject()
            fields.forEach { (k, v) -> o.put(k, v) }
            root.put(platform, o)
        }
        return root.toString()
    }

    fun decode(raw: String): Map<String, Map<String, String>> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val result = linkedMapOf<String, Map<String, String>>()
        root.keys().forEach { platform ->
            val o = root.optJSONObject(platform) ?: return@forEach
            val fields = linkedMapOf<String, String>()
            o.keys().forEach { k -> fields[k] = o.optString(k, "") }
            result[platform] = fields
        }
        return result
    }

    /** A platform is usable only when every non-optional field is filled. */
    fun isReady(platform: AffiliatePlatform, fields: Map<String, String>?): Boolean =
        fields != null && platform.fields.all { fields[it.key]?.isNotBlank() == true }

    fun missingFields(platform: AffiliatePlatform, fields: Map<String, String>?): List<AffiliateField> =
        platform.fields.filter { fields?.get(it.key)?.isNotBlank() != true }
}

/**
 * T09-02: affiliate keys live encrypted in noBackupFilesDir, encrypted with an AndroidKeyStore AES-GCM
 * key — same approach as SecureStore. Nothing is logged, and no key ever ships with the APK.
 */
class AffiliateStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "affiliate-keys.bin"))
    private val alias = "pocket-affiliate-keys-v1"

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

    @Synchronized
    fun load(): Map<String, Map<String, String>> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyMap()
        return runCatching {
            val bytes = file.openRead().use { it.readBytes() }
            require(bytes.size > 29 && bytes[0] == 2.toByte()) { "接口接入配置格式不正确" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            AffiliateCredentials.decode(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun save(all: Map<String, Map<String, String>>) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = byteArrayOf(2) + cipher.iv +
            cipher.doFinal(AffiliateCredentials.encode(all).toByteArray(Charsets.UTF_8))
        val stream = file.startWrite()
        try {
            stream.write(bytes); file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream); throw e
        }
    }
}

/** Process-wide cache so feature code can cheaply ask "is this platform connected?". */
class AffiliateRegistry(private val store: AffiliateStore) {
    @Volatile
    private var cache: Map<String, Map<String, String>> = store.load()

    fun credentials(platform: AffiliatePlatform): Map<String, String>? =
        cache[platform.id]?.takeIf { AffiliateCredentials.isReady(platform, it) }

    fun isReady(platform: AffiliatePlatform): Boolean = credentials(platform) != null

    fun save(platform: AffiliatePlatform, fields: Map<String, String>) {
        cache = cache + (platform.id to fields)
        store.save(cache)
    }

    fun clear(platform: AffiliatePlatform) {
        cache = cache - platform.id
        store.save(cache)
    }

    fun all(): Map<String, Map<String, String>> = cache

    companion object {
        @Volatile
        private var instance: AffiliateRegistry? = null
        fun get(context: Context): AffiliateRegistry =
            instance ?: synchronized(this) {
                instance ?: AffiliateRegistry(AffiliateStore(context.applicationContext)).also { instance = it }
            }
    }
}
