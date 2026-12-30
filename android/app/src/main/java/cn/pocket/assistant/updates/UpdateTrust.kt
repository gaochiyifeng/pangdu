package cn.pocket.assistant.updates

import cn.pocket.assistant.BuildConfig
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64

/** A detached Ed25519 signature covers all installable fields plus the release window. */
data class UpdateProof(
    val channel: String, val keyId: String, val issuedAt: Long, val expiresAt: Long, val signature: String
) {
    internal fun writeTo(json: JSONObject) {
        json.put("schemaVersion", 2).put("channel", channel).put("keyId", keyId)
            .put("issuedAt", issuedAt).put("expiresAt", expiresAt).put("signature", signature)
    }

    internal fun payload(m: UpdateManifest): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            listOf(2, channel, keyId, issuedAt, expiresAt, m.packageName, m.versionCode, m.versionName,
                m.minSdk, m.apkUrl, m.sha256, m.sizeBytes, m.notes).forEach { field ->
                val part = field.toString().toByteArray(Charsets.UTF_8)
                out.writeInt(part.size)
                out.write(part)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        internal fun parse(json: JSONObject): UpdateProof? {
            if (!json.has("schemaVersion")) return null // Legacy metadata; stable clients require proof.
            require(json.get("schemaVersion") == 2 && json.length() == 14 && json.has("notes"))
            fun text(name: String) = json.get(name) as String
            fun timestamp(name: String): Long {
                val value = json.get(name)
                require(value is Int || value is Long)
                return (value as Number).toLong().also { require(it > 0) }
            }
            return UpdateProof(text("channel"), text("keyId"), timestamp("issuedAt"), timestamp("expiresAt"), text("signature"))
        }
    }
}

internal class UpdateTrust(
    val feed: String, private val keyId: String, private val publicKey: String,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    fun checkFeed(url: String) {
        if (keyId.isBlank() || publicKey.isBlank())
            throw UpdateException("update_unconfigured", "此构建未启用正式更新。")
        if (url != feed) throw UpdateException("wrong_feed", "请使用应用内的正式更新通道。")
    }

    fun verify(m: UpdateManifest) {
        checkFeed(feed)
        val proof = m.proof ?: throw UpdateException("unsigned_manifest", "缺少版本签名，已停止更新。")
        if (proof.channel != "stable" || proof.keyId != keyId)
            throw UpdateException("wrong_channel", "版本通道或签名标识不匹配。")
        val current = now()
        if (proof.issuedAt <= 0 || proof.issuedAt > current + 300 || proof.expiresAt <= current ||
            proof.expiresAt - proof.issuedAt !in 1L..31L * 86_400)
            throw UpdateException("manifest_expired", "版本签发时间无效或已过期，请检查系统时间并重试。")
        val path = feed.removeSuffix("latest.json") + "apks/"
        if (!m.apkUrl.startsWith(path) || !m.apkUrl.removePrefix(path).matches(Regex("pangdu-[A-Za-z0-9._-]+[.]apk")))
            throw UpdateException("wrong_origin", "安装包地址不属于当前更新通道。")
        if (!verifyEd25519(publicKey, proof.payload(m), proof.signature))
            throw UpdateException("invalid_signature", "版本签名无效，已停止更新。")
    }

    companion object {
        fun production() = UpdateTrust(BuildConfig.UPDATE_FEED, BuildConfig.UPDATE_KEY_ID, BuildConfig.UPDATE_PUBLIC_KEY)
        internal fun verifyEd25519(key: String, payload: ByteArray, signature: String): Boolean = runCatching {
            fun decode(data: String, size: Int) = Base64.getDecoder().decode(data).also {
                require(it.size == size && Base64.getEncoder().encodeToString(it) == data)
            }
            Ed25519Signer().apply {
                init(false, Ed25519PublicKeyParameters(decode(key, 32), 0))
                update(payload, 0, payload.size)
            }.verifySignature(decode(signature, 64))
        }.getOrDefault(false)
    }
}
