package cn.pocket.assistant.library

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Buffer
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.concurrent.TimeUnit

/** Small codec seam for tests; production storage writes only the encrypted envelope. */
internal object BraveSearchCredentialCodec {
    fun encode(apiKey: String): ByteArray = JSONObject().put("api_key", apiKey).toString().toByteArray(Charsets.UTF_8)
    fun decode(bytes: ByteArray): String = JSONObject(String(bytes, Charsets.UTF_8)).getString("api_key")
        .also { require(it.isNotBlank() && it.length <= 4096) { "Brave Search 密钥格式无效。" } }
}

/** Dedicated no-backup AES-GCM credential using the same Android Keystore pattern as SecureStore. */
class BraveSearchCredentialStore(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun load(): String? = synchronized(lock) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized null
        val bytes = file.openRead().use { it.readBytes() }
        require(bytes.size > HEADER_BYTES && bytes[0] == VERSION) { "Brave Search 凭据文件格式无效。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes.copyOfRange(1, IV_END)))
        BraveSearchCredentialCodec.decode(cipher.doFinal(bytes.copyOfRange(IV_END, bytes.size)))
    }

    fun save(apiKey: String) = synchronized(lock) {
        val normalized = apiKey.trim()
        require(normalized.isNotEmpty() && normalized.length <= 4096) { "请输入有效的 Brave Search API Key。" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = byteArrayOf(VERSION) + cipher.iv + cipher.doFinal(BraveSearchCredentialCodec.encode(normalized))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch (e: Exception) { file.failWrite(output); throw e }
    }

    fun clear() = synchronized(lock) {
        file.delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
    }

    private companion object {
        const val FILE_NAME = "brave-search-credential.bin"
        const val KEY_ALIAS = "pangdu-brave-search-v1"
        const val VERSION: Byte = 1
        const val IV_END = 13
        const val TAG_BITS = 128
        const val HEADER_BYTES = 29
        private val lock = Any()
    }
}

internal data class BraveSearchHit(val title: String, val url: String, val description: String)
internal data class BraveSearchResponse(
    val status: Int,
    val results: List<BraveSearchHit>,
    val successful: Boolean,
    val validJson: Boolean
)

private const val MAX_BRAVE_SEARCH_RESPONSE_BYTES = 2 * 1024 * 1024
private const val MAX_BRAVE_SEARCH_RESULTS = 8

/** Never buffers an unbounded upstream body. Error bodies are deliberately not read. */
internal fun parseBraveSearchResponse(status: Int, body: ResponseBody?): BraveSearchResponse {
    if (status !in 200..299) return BraveSearchResponse(status, emptyList(), false, false)
    val source = body?.source() ?: return BraveSearchResponse(status, emptyList(), true, false)
    val buffer = Buffer()
    val maxBytes = MAX_BRAVE_SEARCH_RESPONSE_BYTES.toLong()
    while (buffer.size <= maxBytes) {
        val remaining = maxBytes + 1L - buffer.size
        val read = source.read(buffer, minOf(8192L, remaining))
        if (read == -1L) break
    }
    require(buffer.size <= maxBytes) { "Brave Search 响应超过大小限制。" }
    val root = runCatching { JSONObject(buffer.readUtf8()) }.getOrNull()
        ?: return BraveSearchResponse(status, emptyList(), true, false)
    val rows = root.optJSONObject("web")?.optJSONArray("results")
    val hits = if (rows == null) emptyList() else (0 until minOf(rows.length(), MAX_BRAVE_SEARCH_RESULTS)).mapNotNull { index ->
        val item = rows.optJSONObject(index) ?: return@mapNotNull null
        val title = item.optString("title").take(160)
        val url = item.optString("url").take(2048)
        val description = item.optString("description").take(500)
        if (title.isBlank() && url.isBlank() && description.isBlank()) null
        else BraveSearchHit(title, url, description)
    }
    return BraveSearchResponse(status, hits, true, true)
}

internal fun newBraveSearchHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

internal object BraveSearchApi {
    const val TEST_QUERY = "胖嘟联网搜索密钥测试"
    private const val ENDPOINT = "https://api.search.brave.com/res/v1/web/search"
    private val client = newBraveSearchHttpClient()

    fun request(query: String, apiKey: String): Request {
        require(apiKey.isNotBlank()) { "Brave Search API Key 未配置。" }
        require(query.isNotBlank()) { "请输入搜索关键词。" }
        val url = ENDPOINT.toHttpUrl().newBuilder().addQueryParameter("q", query.take(500)).build()
        return Request.Builder().url(url)
            .header("X-Subscription-Token", apiKey.trim())
            .header("Accept", "application/json")
            .build()
    }

    fun execute(query: String, apiKey: String): BraveSearchResponse =
        client.newCall(request(query, apiKey)).execute().use { response ->
            parseBraveSearchResponse(response.code, response.body)
        }

    fun validationMessage(response: BraveSearchResponse): String = when {
        !response.successful && response.status in setOf(401, 403) -> "Brave Search 未接受此密钥，请检查 API Key。"
        !response.successful -> "Brave Search 返回 HTTP ${response.status}，请稍后重试。"
        !response.validJson -> "Brave Search 已响应，但返回内容格式无效。"
        else -> "密钥验证成功。"
    }
}
