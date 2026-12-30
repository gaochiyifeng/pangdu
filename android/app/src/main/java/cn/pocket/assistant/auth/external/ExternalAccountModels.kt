package cn.pocket.assistant.auth.external

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ExternalProvider(
    val id: String,
    val displayName: String,
    val authEndpoint: String,
    val tokenEndpoint: String
) {
    CHATGPT(
        "chatgpt",
        "ChatGPT / OpenAI",
        "https://auth.openai.com/oauth/authorize",
        "https://auth.openai.com/oauth/token"
    ),
    OPENROUTER(
        "openrouter",
        "OpenRouter",
        "https://openrouter.ai/auth",
        "https://openrouter.ai/api/v1/auth/keys"
    ),
    XAI(
        "xai",
        "xAI Grok",
        "https://api.x.ai/oauth/authorize",
        "https://api.x.ai/oauth/token"
    );

    companion object {
        fun fromId(id: String): ExternalProvider? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class ExternalAccount(
    val id: String = "acc_" + UUID.randomUUID().toString().replace("-", "").take(12),
    val provider: ExternalProvider,
    val accountName: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Long = 0L, // Timestamp in ms; 0 means non-expiring API key
    val customBaseUrl: String? = null,
    val isActive: Boolean = true
) {
    fun isExpiredAt(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAt > 0 && nowMs >= expiresAt

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("provider", provider.id)
        put("account_name", accountName)
        put("access_token", accessToken)
        put("refresh_token", refreshToken ?: JSONObject.NULL)
        put("expires_at", expiresAt)
        put("custom_base_url", customBaseUrl ?: JSONObject.NULL)
        put("is_active", isActive)
    }

    companion object {
        fun fromJson(obj: JSONObject): ExternalAccount {
            val providerId = obj.getString("provider")
            val provider = ExternalProvider.fromId(providerId) ?: error("Unknown provider: $providerId")
            return ExternalAccount(
                id = obj.getString("id"),
                provider = provider,
                accountName = obj.getString("account_name"),
                accessToken = obj.getString("access_token"),
                refreshToken = obj.optString("refresh_token").takeIf { it.isNotBlank() && it != "null" },
                expiresAt = obj.optLong("expires_at", 0L),
                customBaseUrl = obj.optString("custom_base_url").takeIf { it.isNotBlank() && it != "null" },
                isActive = obj.optBoolean("is_active", true)
            )
        }
    }
}

/** Compatibility store for legacy accounts. New API connections live in SecureStore only. */
class ExternalAccountStore internal constructor(
    private val file: File, private val key: (allowCreate: Boolean) -> SecretKey
) {
    constructor(context: android.content.Context) : this(File(context.noBackupFilesDir, "external-accounts.bin"), { secretKey(it) })

    fun readAccounts(): Result<List<ExternalAccount>> = guarded("历史账号无法读取，已保留原文件。") { read() }

    /** Call only after the user has confirmed removal of this exact local record. */
    fun removeConfirmed(id: String): Result<Unit> = guarded("历史账号未清除，已保留原文件。") {
        require(id.isNotBlank())
        val current = read()
        if (current.any { it.id == id }) persist(current.filterNot { it.id == id }, allowCreate = false)
    }

    /** Retained for compatibility with legacy fixtures. A failed read must block every write. */
    fun save(account: ExternalAccount) {
        guarded("历史账号未保存，已保留原文件。") {
            require(account.id.isNotBlank())
            val current = read()
            persist(current.filterNot { it.id == account.id } + account, allowCreate = Files.notExists(file.toPath()))
        }.getOrThrow()
    }

    private fun <T> guarded(message: String, action: () -> T): Result<T> = synchronized(lock) {
        // Parsing errors may include account fields. Expose a fixed diagnostic only.
        try { Result.success(action()) }
        catch (_: Exception) { Result.failure(IllegalStateException(message)) }
    }

    private fun read(): List<ExternalAccount> {
        if (Files.notExists(file.toPath())) return emptyList()
        require(file.isFile && file.length() in 29L..MAX_BYTES)
        val raw = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        val clear = cipher.doFinal(raw, 12, raw.size - 12)
        return try {
            val arr = JSONArray(clear.decodeToString(throwOnInvalidSequence = true))
            val ids = mutableSetOf<String>()
            (0 until arr.length()).map { index ->
                ExternalAccount.fromJson(arr.getJSONObject(index)).also { require(it.id.isNotBlank() && ids.add(it.id)) }
            }
        } finally { clear.fill(0) }
    }

    private fun persist(list: List<ExternalAccount>, allowCreate: Boolean) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(allowCreate))
        require(cipher.iv.size == 12)
        val clear = JSONArray(list.map { it.toJson() }).toString().toByteArray(Charsets.UTF_8)
        val bytes = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        require(bytes.size.toLong() <= MAX_BYTES)
        val staging = Files.createTempFile(requireNotNull(file.parentFile).toPath(), file.name, ".tmp")
        try {
            FileOutputStream(staging.toFile()).use { stream -> stream.write(bytes); stream.fd.sync() }
            Files.move(staging, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(staging) }
    }

    private companion object {
        const val ALIAS = "pangdu_external_oauth_v1"
        const val MAX_BYTES = 16L * 1024 * 1024
        val lock = Any()

        fun secretKey(allowCreate: Boolean): SecretKey {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            check(allowCreate)
            val gen = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build()
            )
            return gen.generateKey()
        }
    }
}
