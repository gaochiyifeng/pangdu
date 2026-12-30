package cn.pocket.assistant.updates

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal interface UpdateRuntime {
    fun installed(): InstalledUpdateIdentity
    fun archive(file: File): ApkUpdateIdentity
}

/** Own credential-free HTTP client; redirects never inherit authority or silently select another URL. */
class UpdateClient internal constructor(
    private val directory: File, private val runtime: UpdateRuntime,
    private val urls: UpdateUrlPolicy = UpdateUrlPolicy(),
    // The internal constructor is also used by existing legacy loopback tests.
    private val trust: UpdateTrust? = null,
    private val readBucket: (() -> Int?)? = null
) {
    constructor(context: Context) : this(File(context.applicationContext.cacheDir, "updates"),
        AndroidUpdateRuntime(context.applicationContext), trust = UpdateTrust.production(),
        readBucket = UpdateBucket.reader(context.applicationContext))
    private val bucket: Int? by lazy { readBucket?.invoke()?.takeIf { it in 0..99 } }

    // Trusted feed and signed APK origin are checked before requesting a bucket.
    private suspend fun Request.Builder.forUpdate(): Request = withContext(Dispatchers.IO) {
        bucket?.let { header("X-Pangdu-Bucket", it.toString()) }
        build()
    }
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(10, TimeUnit.MINUTES).build()

    suspend fun check(feedUrl: String): UpdateCheck {
        trust?.checkFeed(feedUrl)
        cleanupExpiredDownloads()
        val request = Request.Builder().url(urls.parse(feedUrl)).header("Accept", "application/json").header("Cache-Control", "no-cache").forUpdate()
        return fetch(request, metadata = true) { response, active ->
            val body = response.body ?: throw UpdateException("empty_response", "更新服务器返回了空内容。")
            if (body.contentLength() > UpdateRules.MAX_METADATA_BYTES) throw UpdateException("manifest_too_large", "版本文件超过 64 KB。")
            val bytes = ByteArrayOutputStream().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        active()
                        val count = input.read(buffer); if (count < 0) break
                        if (output.size() + count > UpdateRules.MAX_METADATA_BYTES) throw UpdateException("manifest_too_large", "版本文件超过 64 KB。")
                        output.write(buffer, 0, count)
                    }
                }; output.toByteArray()
            }
            val manifest = UpdateRules.parse(bytes.toString(Charsets.UTF_8), urls)
            trust?.verify(manifest)
            UpdateCheck(manifest, UpdateRules.check(manifest, runtime.installed(), requireNewer = false))
        }
    }

    suspend fun download(manifest: UpdateManifest, progress: (UpdateProgress) -> Unit = {}): DownloadedUpdate {
        cleanupExpiredDownloads()
        val checked = UpdateRules.parse(manifest.toJson().toString(), urls)
        trust?.verify(checked)
        confirmPublished(checked)
        UpdateRules.check(checked, runtime.installed(), requireNewer = true)
        val request = Request.Builder().url(urls.parse(checked.apkUrl)).header("Accept", "application/vnd.android.package-archive")
            .header("Accept-Encoding", "identity").forUpdate()
        return fetch(request, metadata = false, onDiscard = { it.file.delete() }) { response, active ->
            val body = response.body ?: throw UpdateException("empty_response", "下载服务器返回了空内容。")
            val length = body.contentLength()
            if (length > UpdateRules.MAX_APK_BYTES || (length >= 0 && length != checked.sizeBytes))
                throw UpdateException("size_mismatch", "下载文件大小与版本文件不一致。")
            if (!directory.isDirectory && !directory.mkdirs()) throw UpdateException("storage_error", "无法创建更新缓存目录。")
            val stem = "update-${checked.versionCode}-${UUID.randomUUID()}"
            val partial = File(directory, "$stem.part")
            val complete = File(directory, "$stem.apk")
            var kept = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var lastReport = 0L
                partial.outputStream().use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            active()
                            val count = input.read(buffer); if (count < 0) break
                            received += count
                            if (received > checked.sizeBytes || received > UpdateRules.MAX_APK_BYTES)
                                throw UpdateException("size_mismatch", "下载内容超过版本文件声明的大小。")
                            output.write(buffer, 0, count); digest.update(buffer, 0, count)
                            if (received - lastReport >= 256 * 1024 || received == checked.sizeBytes) {
                                progress(UpdateProgress(received, checked.sizeBytes)); lastReport = received
                            }
                        }
                    }
                    output.fd.sync()
                }
                active()
                if (received != checked.sizeBytes) throw UpdateException("size_mismatch", "下载未完整结束，已清理临时文件。")
                if (digest.digest().hex() != checked.sha256) throw UpdateException("hash_mismatch", "安装包 SHA-256 校验不一致，已丢弃。")
                if (!partial.renameTo(complete)) throw UpdateException("storage_error", "无法保存已校验的安装包。")
                // PackageManager receives an actual .apk path; the file is not exposed to an
                // installer until archive identity and signing checks below have succeeded.
                UpdateRules.verifyArchive(runtime.archive(complete), checked, runtime.installed())
                val result = DownloadedUpdate(checked, complete)
                active(); kept = true; result
            } finally {
                partial.delete()
                if (!kept) complete.delete()
            }
        }
    }

    /** Only our generated, regular, direct-child cache files older than a day are eligible. */
    suspend fun cleanupExpiredDownloads(nowMillis: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        val root = directory.canonicalFile
        var removed = 0
        val pattern = Regex("update-[0-9]+-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:part|apk)")
        root.listFiles().orEmpty().forEach { file ->
            coroutineContext.ensureActive()
            if (file.isFile && pattern.matches(file.name) && file.canonicalFile.parentFile == root &&
                file.lastModified() > 0 && file.lastModified() < nowMillis - TimeUnit.HOURS.toMillis(24) && file.delete()) removed++
        }
        removed
    }

    /** Recheck bytes, current installed version and signer immediately before granting the installer access. */
    suspend fun installerIntent(context: Context, update: DownloadedUpdate): Intent = withContext(Dispatchers.IO) {
        verifyDownloaded(update)
        coroutineContext.ensureActive()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", update.file)
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    internal suspend fun verifyDownloaded(update: DownloadedUpdate) = withContext(Dispatchers.IO) {
        cleanupExpiredDownloads()
        if (update.file.canonicalFile.parentFile != directory.canonicalFile || !update.file.isFile || update.file.extension != "apk")
            throw UpdateException("invalid_file", "安装包已失效，请重新下载。")
        trust?.verify(update.manifest)
        UpdateRules.check(update.manifest, runtime.installed(), requireNewer = true)
        if (update.file.length() != update.manifest.sizeBytes) throw UpdateException("size_mismatch", "缓存安装包大小已变化，请重新下载。")
        val digest = MessageDigest.getInstance("SHA-256")
        update.file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { coroutineContext.ensureActive(); val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        if (digest.digest().hex() != update.manifest.sha256) throw UpdateException("hash_mismatch", "缓存安装包内容已变化，请重新下载。")
        UpdateRules.verifyArchive(runtime.archive(update.file), update.manifest, runtime.installed())
        confirmPublished(update.manifest)
        // A feed check also cleans expired files. Do not hand a vanished cache entry to Android.
        if (!update.file.isFile || update.file.length() != update.manifest.sizeBytes)
            throw UpdateException("invalid_file", "安装包已失效，请重新下载。")
    }

    // A withdrawal, unavailable feed or replaced release invalidates a cached download.
    private suspend fun confirmPublished(manifest: UpdateManifest) {
        val source = trust ?: return
        val live = check(source.feed)
        if (!live.available || live.manifest != manifest)
            throw UpdateException("update_changed", "更新已暂停或版本已变更，请重新检查。")
    }

    private suspend fun <T> fetch(request: Request, metadata: Boolean, onDiscard: (T) -> Unit = {}, block: (Response, () -> Unit) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            if (metadata) call.timeout().timeout(30, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(UpdateException("network_error", "无法连接更新服务器，请检查地址和网络。"))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        try {
                            if (!continuation.isActive) return
                            if (response.code in 300..399) throw UpdateException("redirect_refused", "更新地址发生重定向，请配置最终公开 HTTPS 地址。")
                            if (!response.isSuccessful) throw UpdateException("http_error", "更新服务器返回 HTTP ${response.code}。")
                            val result = block(response) { if (!continuation.isActive) throw CancellationException("Update cancelled") }
                            continuation.resume(result) { _, value, _ -> onDiscard(value) }
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(if (error is UpdateException) error else UpdateException("download_error", "更新文件读取或校验失败，请重新检查。"))
                        }
                    }
                }
            })
        }

    companion object {
        fun canRequestInstalls(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()
        fun unknownSourcesIntent(context: Context): Intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        fun validateFeedUrl(value: String): String = UpdateUrlPolicy().parse(value.trim()).toString()
    }
}

internal class AndroidUpdateRuntime(private val context: Context) : UpdateRuntime {
    private fun getPackageInfoCompat(packageName: String): PackageInfo {
        return if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }
    private fun getPackageArchiveInfoCompat(path: String): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }
    override fun installed(): InstalledUpdateIdentity {
        val info = getPackageInfoCompat(context.packageName)
        return InstalledUpdateIdentity(info.packageName, info.longVersionCode, info.versionName.orEmpty(), Build.VERSION.SDK_INT, signers(info))
    }
    override fun archive(file: File): ApkUpdateIdentity {
        val info = getPackageArchiveInfoCompat(file.absolutePath)
            ?: throw UpdateException("invalid_apk", "下载文件不是有效的 Android 安装包。")
        return ApkUpdateIdentity(info.packageName, info.longVersionCode, info.versionName.orEmpty(),
            info.applicationInfo?.minSdkVersion ?: throw UpdateException("invalid_apk", "安装包缺少应用信息。"), signers(info))
    }
    private fun signers(info: PackageInfo): Set<String> = info.signingInfo?.apkContentsSigners.orEmpty().map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
    }.toSet()
}
internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
