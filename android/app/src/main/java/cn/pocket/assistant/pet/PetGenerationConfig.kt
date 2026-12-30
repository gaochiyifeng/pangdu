package cn.pocket.assistant.pet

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

data class PetGenerationConfig(val name: String = "我的 3D 服务", val url: String = "", val key: String = "", val model: String = "latest")

class PetConfigStore(context: Context) {
    private val file = AtomicFile(File(PetAssets.directory(context), "generation-config.bin"))
    private fun key(): SecretKey {
        val alias = "pangdu-pet-config-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized fun load(): PetGenerationConfig {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return PetGenerationConfig()
        val bytes = file.openRead().use { it.readBytes() }
        require(bytes.size > 29 && bytes[0] == 1.toByte()) { "3D 服务配置无法读取，请保留应用数据。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
        return PetGenerationConfig(json.optString("name"), json.optString("url"), json.optString("key"), json.optString("model", "latest"))
    }
    @Synchronized fun save(config: PetGenerationConfig) {
        val body = JSONObject().put("name", config.name).put("url", config.url).put("key", config.key).put("model", config.model).toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val output = byteArrayOf(1) + cipher.iv + cipher.doFinal(body)
        val stream = file.startWrite()
        try { stream.write(output); file.finishWrite(stream) } catch (e: Exception) { file.failWrite(stream); throw e }
    }
}
