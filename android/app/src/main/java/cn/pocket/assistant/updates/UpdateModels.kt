package cn.pocket.assistant.updates

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File

data class UpdateManifest(
    val packageName: String, val versionCode: Long, val versionName: String, val minSdk: Int,
    val apkUrl: String, val sha256: String, val sizeBytes: Long, val notes: String = "",
    val proof: UpdateProof? = null
) {
    fun toJson(): JSONObject = JSONObject().put("packageName", packageName).put("versionCode", versionCode)
        .put("versionName", versionName).put("minSdk", minSdk).put("apkUrl", apkUrl)
        .put("sha256", sha256).put("sizeBytes", sizeBytes).put("notes", notes)
        .also { json -> proof?.writeTo(json) }
}
data class UpdateCheck(val manifest: UpdateManifest, val available: Boolean)
data class UpdateProgress(val receivedBytes: Long, val totalBytes: Long)
data class DownloadedUpdate internal constructor(val manifest: UpdateManifest, val file: File) {
    // A completed download belongs to the exact checked release, including its current proof.
    // This only controls the UI. The installer still verifies the file and live feed independently.
    internal fun matchesRelease(latest: UpdateManifest?, installedVersion: Long): Boolean =
        manifest.versionCode > installedVersion && latest == manifest
}
data class InstalledUpdateIdentity(val packageName: String, val versionCode: Long, val versionName: String,
    val sdk: Int, val signerSha256: Set<String>)
data class ApkUpdateIdentity(val packageName: String, val versionCode: Long, val versionName: String,
    val minSdk: Int, val signerSha256: Set<String>)
class UpdateException(val code: String, message: String) : Exception(message)

/** Test seam accepts only literal loopback HTTP; production always requires public-style HTTPS. */
internal class UpdateUrlPolicy(private val allowLoopbackHttp: Boolean = false) {
    fun parse(value: String): HttpUrl {
        if (value.length !in 1..4096 || value.any { it.isISOControl() }) invalid("版本地址格式无效。")
        val url = value.toHttpUrlOrNull() ?: invalid("请填写完整的 HTTPS 地址。")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null || url.query != null)
            invalid("更新地址必须是公开静态地址，不能包含账号、查询参数或片段。")
        if (!url.isHttps && !(allowLoopbackHttp && url.scheme == "http" && url.host in setOf("127.0.0.1", "::1")))
            invalid("更新地址必须使用 HTTPS。")
        return url
    }
    private fun invalid(message: String): Nothing = throw UpdateException("invalid_url", message)
}

internal object UpdateRules {
    const val MAX_METADATA_BYTES = 64 * 1024
    const val MAX_APK_BYTES = 400L * 1024 * 1024
    fun parse(text: String, urls: UpdateUrlPolicy): UpdateManifest {
        try {
            val json = JSONObject(text)
            fun string(key: String): String = (json.get(key) as? String)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(key)
            fun number(key: String): Long {
                val value = json.get(key)
                require(value is Int || value is Long) { key }
                return (value as Number).toLong()
            }
            val pkg = string("packageName").also { require(it.length <= 200 && it.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))) }
            val version = number("versionCode").also { require(it > 0) }
            val name = string("versionName").also { require(it.length <= 100) }
            val sdk = number("minSdk").also { require(it in 1..10_000) }.toInt()
            val url = urls.parse(string("apkUrl")).toString()
            val hash = string("sha256").lowercase().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            val size = number("sizeBytes").also { require(it in 1..MAX_APK_BYTES) }
            val notes = if (json.has("notes")) json.get("notes") as? String ?: throw IllegalArgumentException("notes") else ""
            require(notes.length <= 16_000)
            val proof = UpdateProof.parse(json)
            if (proof != null) {
                require(url == json.getString("apkUrl") && hash == json.getString("sha256"))
                require(version in 14L..2_100_000_000L && notes.isNotBlank())
            }
            return UpdateManifest(pkg, version, name, sdk, url, hash, size, notes, proof)
        } catch (error: UpdateException) { throw error }
        catch (_: Exception) { throw UpdateException("invalid_manifest", "版本文件字段不完整或格式不正确。") }
    }
    fun check(manifest: UpdateManifest, installed: InstalledUpdateIdentity, requireNewer: Boolean): Boolean {
        if (manifest.packageName != installed.packageName) throw UpdateException("package_mismatch", "版本文件不是当前胖嘟应用的安装包。")
        if (manifest.minSdk > installed.sdk) throw UpdateException("android_incompatible", "此版本需要 Android API ${manifest.minSdk} 或更高版本。")
        val newer = manifest.versionCode > installed.versionCode
        if (requireNewer && !newer) throw UpdateException("not_newer", "只允许安装比当前版本更新的安装包。")
        return newer
    }
    fun verifyArchive(archive: ApkUpdateIdentity, manifest: UpdateManifest, installed: InstalledUpdateIdentity) {
        check(manifest, installed, requireNewer = true)
        if (archive.packageName != installed.packageName || archive.packageName != manifest.packageName)
            throw UpdateException("package_mismatch", "安装包实际包名与当前应用不一致。")
        if (archive.versionCode != manifest.versionCode || archive.versionName != manifest.versionName)
            throw UpdateException("version_mismatch", "安装包实际版本与版本文件不一致。")
        if (archive.minSdk != manifest.minSdk || archive.minSdk > installed.sdk)
            throw UpdateException("android_incompatible", "安装包的 Android 要求与版本文件不一致或不兼容。")
        if (installed.signerSha256.isEmpty() || archive.signerSha256.isEmpty() || archive.signerSha256 != installed.signerSha256)
            throw UpdateException("signature_mismatch", "安装包签名与当前应用不同，不能作为覆盖更新安装。")
    }
}
