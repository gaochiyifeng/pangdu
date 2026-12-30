package cn.pocket.assistant.updates

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.content.FileProvider
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.CredentialVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class PortalAccountSession(
    val portalBaseUrl: String,
    val accessToken: String,
    val refreshToken: String,
    val userId: String,
    val email: String,
    val nickname: String,
    val role: String,
    val releaseTrack: String,
) {
    val isSignedIn: Boolean get() = portalBaseUrl.isNotBlank() && (accessToken.isNotBlank() || refreshToken.isNotBlank())
    val isBetaEligible: Boolean get() = role == "admin" || releaseTrack == "beta"
}

data class PortalBetaRelease(
    val id: String,
    val platform: String,
    val versionName: String,
    val versionCode: Long,
    val sha256: String,
    val sizeBytes: Long,
    val fileName: String,
    val downloadUrl: String,
    val downloadPath: String,
    val requiresAuthDownload: Boolean,
    val notes: String,
    val targetMode: String,
    val forced: Boolean,
    val updatedAt: String,
)

data class PortalSiteConfig(
    val emailVerificationRequired: Boolean,
    val betaApplyEnabled: Boolean,
)

data class PortalBetaApplication(
    val id: String,
    val platform: String,
    val deviceInfo: String,
    val reason: String,
    val status: String,
    val adminNote: String,
    val assignedReleaseId: String,
    val createdAt: String,
    val reviewedAt: String,
)

data class PortalBetaCheckResult(
    val eligible: Boolean,
    val releaseTrack: String,
    val role: String,
    val updateAvailable: Boolean,
    val release: PortalBetaRelease?,
)

internal data class PortalRelayTicketResult(
    val ticket: String,
    val expiresAt: Long,
    val ttlSeconds: Int,
    val tier: String,
    val controlRelayUrl: String,
    val nodes: List<cn.pocket.assistant.pc.PcRelayNode>,
)

internal data class PortalAccountDevice(
    val deviceCode: String,
    val hostName: String,
    val platform: String,
    val appVersion: String,
    val lanIps: List<String>,
    val lanIpv6s: List<String>,
    val meshIp: String,
    val streamPort: Int,
    val controlPort: Int,
    val hostId: String,
    val lastSeenAt: Long,
    val online: Boolean,
)

internal object PortalRelayTicketManager {
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var cachedTicket: String = ""
    @Volatile private var cachedExpiresAt: Long = 0L
    @Volatile private var lastAttemptSec: Long = 0L
    @Volatile private var cachedTier: String = ""

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun clear(context: Context? = null) {
        synchronized(lock) {
            cachedTicket = ""
            cachedExpiresAt = 0L
            lastAttemptSec = 0L
            cachedTier = ""
        }
        val ctx = context?.applicationContext ?: appContext
        if (ctx != null) {
            runCatching { cn.pocket.assistant.pc.RelayPoolStore.resetToDefault(ctx) }
        }
    }

    fun getTicketBlocking(allowRefresh: Boolean = true): String {
        val now = System.currentTimeMillis() / 1000L
        synchronized(lock) {
            if (cachedTicket.isNotBlank() && cachedExpiresAt > now + 120L) return cachedTicket
            if (!allowRefresh || now - lastAttemptSec < 15L) return cachedTicket
            lastAttemptSec = now
        }
        val ctx = appContext ?: return cachedTicket
        val store = PortalAccountStore(ctx)
        if (!store.load().isSignedIn) return ""
        return runCatching {
            val res = kotlinx.coroutines.runBlocking { PortalBetaClient(ctx).fetchRelayTicket() }
            storeResult(ctx, res)
            res.ticket
        }.getOrElse { cachedTicket }
    }

    fun resolveAuthorizedSignalServerBlocking(): String {
        val ctx = appContext ?: return ""
        val cur = cn.pocket.assistant.pc.RelayPoolStore.load(ctx).activePrimaryOrNull()
        if (cur != null && cur.idServer.isNotBlank()) return cur.idServer.trim()
        val store = PortalAccountStore(ctx)
        if (!store.load().isSignedIn) return ""
        return runCatching {
            val res = kotlinx.coroutines.runBlocking { PortalBetaClient(ctx).fetchRelayTicket() }
            storeResult(ctx, res)
            res.nodes.firstOrNull { it.idServer.isNotBlank() }?.idServer?.trim().orEmpty()
        }.getOrDefault("")
    }

    suspend fun refreshAndSync(context: Context, force: Boolean = false): PortalRelayTicketResult? {
        val ctx = context.applicationContext
        appContext = ctx
        val now = System.currentTimeMillis() / 1000L
        if (!force) {
            synchronized(lock) {
                if (cachedTicket.isNotBlank() && cachedExpiresAt > now + 180L) return null
            }
        }
        val store = PortalAccountStore(ctx)
        if (!store.load().isSignedIn) return null
        val res = PortalBetaClient(ctx).fetchRelayTicket()
        storeResult(ctx, res)
        return res
    }

    private fun storeResult(ctx: Context, res: PortalRelayTicketResult) {
        if (res.ticket.isBlank()) return
        synchronized(lock) {
            cachedTicket = res.ticket
            cachedExpiresAt = res.expiresAt
            cachedTier = res.tier
            lastAttemptSec = System.currentTimeMillis() / 1000L
        }
        if (res.nodes.isNotEmpty()) {
            runCatching { cn.pocket.assistant.pc.RelayPoolStore.applyAuthorizedNodes(ctx, res.nodes) }
        }
    }
}

sealed class PortalLoginOutcome {
    object NeedTotp : PortalLoginOutcome()
    data class SignedIn(val session: PortalAccountSession) : PortalLoginOutcome()
}

class PortalAccountStore internal constructor(
    private val prefs: SharedPreferences,
    private val vault: CredentialVault = CredentialVault.inMemoryForTests(),
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences("portal_beta_account", Context.MODE_PRIVATE),
        vault = CredentialVault(context.applicationContext, "portal-account-vault.bin", "pangdu-portal-account-v1"),
    )

    private fun scrubLegacyPlaintext(keepBaseUrl: String) {
        val hasLegacySecrets = LEGACY_SECRET_KEYS.any { prefs.contains(it) }
        if (hasLegacySecrets || prefs.getString("base_url", null) != keepBaseUrl) {
            val ed = prefs.edit()
            LEGACY_SECRET_KEYS.forEach { ed.remove(it) }
            ed.putString("base_url", keepBaseUrl)
            ed.commit()
        }
    }

    fun load(): PortalAccountSession = synchronized(LOCK) {
        val encrypted = runCatching { vault.readMap() }.getOrDefault(emptyMap())
        val fallbackBase = prefs.getString("base_url", DEFAULT_PORTAL_URL).orEmpty().ifBlank { DEFAULT_PORTAL_URL }

        if (encrypted.isNotEmpty()) {
            val base = encrypted["base_url"].orEmpty().ifBlank { fallbackBase }
            scrubLegacyPlaintext(base)
            return@synchronized PortalAccountSession(
                portalBaseUrl = base,
                accessToken = encrypted["access"].orEmpty(),
                refreshToken = encrypted["refresh"].orEmpty(),
                userId = encrypted["user_id"].orEmpty(),
                email = encrypted["email"].orEmpty(),
                nickname = encrypted["nickname"].orEmpty(),
                role = encrypted["role"].orEmpty().ifBlank { "user" },
                releaseTrack = encrypted["release_track"].orEmpty().ifBlank { "stable" },
            )
        }

        // Seamless one-time migration from legacy plaintext SharedPreferences -> AndroidKeyStore vault
        val legacyAccess = prefs.getString("access", "").orEmpty()
        val legacyRefresh = prefs.getString("refresh", "").orEmpty()
        val legacyUserId = prefs.getString("user_id", "").orEmpty()
        val legacyEmail = prefs.getString("email", "").orEmpty()
        if (legacyAccess.isNotBlank() || legacyRefresh.isNotBlank() || legacyUserId.isNotBlank() || legacyEmail.isNotBlank()) {
            val migrated = PortalAccountSession(
                portalBaseUrl = fallbackBase,
                accessToken = legacyAccess,
                refreshToken = legacyRefresh,
                userId = legacyUserId,
                email = legacyEmail,
                nickname = prefs.getString("nickname", "").orEmpty(),
                role = prefs.getString("role", "user").orEmpty().ifBlank { "user" },
                releaseTrack = prefs.getString("release_track", "stable").orEmpty().ifBlank { "stable" },
            )
            persistToVault(migrated)
            scrubLegacyPlaintext(migrated.portalBaseUrl)
            return@synchronized migrated
        }

        PortalAccountSession(
            portalBaseUrl = fallbackBase,
            accessToken = "",
            refreshToken = "",
            userId = "",
            email = "",
            nickname = "",
            role = "user",
            releaseTrack = "stable",
        )
    }

    private fun persistToVault(session: PortalAccountSession) {
        vault.writeMap(
            linkedMapOf(
                "base_url" to session.portalBaseUrl.trim().trimEnd('/'),
                "access" to session.accessToken,
                "refresh" to session.refreshToken,
                "user_id" to session.userId,
                "email" to session.email,
                "nickname" to session.nickname,
                "role" to session.role,
                "release_track" to session.releaseTrack,
            )
        )
    }

    fun save(session: PortalAccountSession) = synchronized(LOCK) {
        val cleanBase = session.portalBaseUrl.trim().trimEnd('/')
        val normalized = session.copy(portalBaseUrl = cleanBase)
        persistToVault(normalized)
        scrubLegacyPlaintext(cleanBase)
    }

    fun clearAuthKeepBaseUrl() = synchronized(LOCK) {
        val base = load().portalBaseUrl
        vault.clear()
        vault.writeMap(mapOf("base_url" to base))
        prefs.edit().clear().putString("base_url", base).commit()
    }

    companion object {
        val DEFAULT_PORTAL_URL: String
            get() = BuildConfig.DEFAULT_PORTAL_URL
        private val LEGACY_SECRET_KEYS = listOf(
            "access", "refresh", "user_id", "email", "nickname", "role", "release_track"
        )
        private val LOCK = Any()
    }
}

class PortalBetaClient internal constructor(
    private val store: PortalAccountStore,
    private val directory: File,
    private val runtime: UpdateRuntime,
    private val allowLoopbackHttp: Boolean = false,
) {
    constructor(context: Context) : this(
        PortalAccountStore(context.applicationContext),
        File(context.applicationContext.cacheDir, "beta-updates"),
        AndroidUpdateRuntime(context.applicationContext),
        allowLoopbackHttp = false,
    )

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    fun normalizeBaseUrl(raw: String): String {
        val clean = raw.trim().trimEnd('/')
        val url = clean.toHttpUrlOrNull() ?: throw UpdateException("invalid_url", "请填写完整的服务器 HTTPS 地址。")
        val loopback = allowLoopbackHttp && url.scheme == "http" && url.host in setOf("127.0.0.1", "::1")
        if (!url.isHttps && !loopback) throw UpdateException("invalid_url", "账号服务器必须使用 HTTPS 地址。")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            throw UpdateException("invalid_url", "服务器地址不能包含账号信息或查询参数。")
        }
        return clean
    }

    private fun apiUrl(baseUrl: String, endpoint: String): String {
        val base = normalizeBaseUrl(baseUrl)
        val ep = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
        return "$base/api/v1$ep"
    }

    suspend fun fetchSiteConfig(baseUrl: String): PortalSiteConfig = withContext(Dispatchers.IO) {
        val cleanBase = normalizeBaseUrl(baseUrl)
        val json = executeJson(
            Request.Builder()
                .url(apiUrl(cleanBase, "/site-config"))
                .header("Accept", "application/json")
                .get()
                .build()
        )
        PortalSiteConfig(
            emailVerificationRequired = json.optBoolean("email_verification_required", true),
            betaApplyEnabled = json.optBoolean("beta_apply_enabled", true),
        )
    }

    suspend fun register(
        baseUrl: String,
        email: String,
        password: String,
        nickname: String = "",
        code: String = "",
    ): PortalAccountSession = withContext(Dispatchers.IO) {
        val cleanBase = normalizeBaseUrl(baseUrl)
        val payload = JSONObject()
            .put("email", email.trim().lowercase())
            .put("password", password)
            .put("nickname", nickname.trim())
            .put("code", code.trim())
        val json = executeJson(
            Request.Builder()
                .url(apiUrl(cleanBase, "/auth/register"))
                .header("Accept", "application/json")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        )
        val access = json.optString("access", "")
        val refresh = json.optString("refresh", "")
        val user = json.optJSONObject("user")
        if (access.isBlank() || refresh.isBlank() || user == null) {
            throw UpdateException("register_failed", "注册服务未返回有效凭证。")
        }
        val session = PortalAccountSession(
            portalBaseUrl = cleanBase,
            accessToken = access,
            refreshToken = refresh,
            userId = user.optString("id", ""),
            email = user.optString("email", email.trim().lowercase()),
            nickname = user.optString("nickname", nickname.trim()),
            role = user.optString("role", "user"),
            releaseTrack = user.optString("release_track", "stable"),
        )
        store.save(session)
        session
    }

    suspend fun applyForBeta(
        platform: String = "android",
        deviceInfo: String = "",
        reason: String = "",
    ): PortalBetaApplication = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("platform", platform.trim().lowercase().ifBlank { "android" })
            .put("deviceInfo", deviceInfo.trim().take(160))
            .put("reason", reason.trim().take(500))
        val json = authenticatedJson("POST", "/auth/me/beta/apply", payload)
        val app = json.optJSONObject("application") ?: throw UpdateException("bad_response", "服务器未返回申请记录。")
        parseBetaApplication(app)
    }

    suspend fun fetchMyApplication(): PortalBetaApplication? = withContext(Dispatchers.IO) {
        val json = authenticatedJson("GET", "/auth/me/beta/application")
        val current = store.load()
        val track = json.optString("releaseTrack", current.releaseTrack)
        val role = json.optString("role", current.role)
        if (track != current.releaseTrack || role != current.role) {
            store.save(current.copy(releaseTrack = track, role = role))
        }
        json.optJSONObject("application")?.let { parseBetaApplication(it) }
    }

    suspend fun login(baseUrl: String, email: String, password: String, totp: String = ""): PortalLoginOutcome =
        withContext(Dispatchers.IO) {
            val cleanBase = normalizeBaseUrl(baseUrl)
            val payload = JSONObject()
                .put("email", email.trim().lowercase())
                .put("password", password)
                .put("totp", totp.trim())
            val json = executeJson(
                Request.Builder()
                    .url(apiUrl(cleanBase, "/auth/login"))
                    .header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
            )
            if (json.optBoolean("need_totp", false)) {
                return@withContext PortalLoginOutcome.NeedTotp
            }
            val access = json.optString("access", "")
            val refresh = json.optString("refresh", "")
            val user = json.optJSONObject("user")
            if (access.isBlank() || refresh.isBlank() || user == null) {
                throw UpdateException("login_failed", "登录服务未返回有效凭证。")
            }
            val session = PortalAccountSession(
                portalBaseUrl = cleanBase,
                accessToken = access,
                refreshToken = refresh,
                userId = user.optString("id", ""),
                email = user.optString("email", email.trim().lowercase()),
                nickname = user.optString("nickname", ""),
                role = user.optString("role", "user"),
                releaseTrack = user.optString("release_track", "stable"),
            )
            store.save(session)
            PortalLoginOutcome.SignedIn(session)
        }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val current = store.load()
        if (current.portalBaseUrl.isNotBlank() && current.refreshToken.isNotBlank()) {
            runCatching {
                val payload = JSONObject().put("refresh", current.refreshToken)
                executeJson(
                    Request.Builder()
                        .url(apiUrl(current.portalBaseUrl, "/auth/logout"))
                        .header("Accept", "application/json")
                        .post(payload.toString().toRequestBody(jsonMedia))
                        .build()
                )
            }
        }
        store.clearAuthKeepBaseUrl()
    }

    suspend fun fetchMe(): PortalAccountSession = withContext(Dispatchers.IO) {
        val json = authenticatedJson("GET", "/auth/me")
        val user = json.optJSONObject("user") ?: throw UpdateException("bad_response", "未能读取账号资料。")
        val current = store.load()
        val updated = current.copy(
            userId = user.optString("id", current.userId),
            email = user.optString("email", current.email),
            nickname = user.optString("nickname", current.nickname),
            role = user.optString("role", current.role),
            releaseTrack = user.optString("release_track", "stable"),
        )
        store.save(updated)
        updated
    }

    suspend fun redeemInvite(code: String): PortalAccountSession = withContext(Dispatchers.IO) {
        val clean = code.trim().uppercase()
        if (clean.length < 4) throw UpdateException("invalid_invite", "请输入有效的内测邀请码。")
        authenticatedJson("POST", "/auth/me/beta/redeem", JSONObject().put("code", clean))
        fetchMe()
    }

    suspend fun leaveBeta(): PortalAccountSession = withContext(Dispatchers.IO) {
        authenticatedJson("POST", "/auth/me/beta/leave", JSONObject())
        fetchMe()
    }

    suspend fun checkBeta(currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong()): PortalBetaCheckResult =
        withContext(Dispatchers.IO) {
            val json = authenticatedJson("GET", "/beta/check?platform=android&versionCode=$currentVersionCode")
            val relJson = json.optJSONObject("release")
            val release = relJson?.let { parseBetaRelease(it) }
            val current = store.load()
            val track = json.optString("releaseTrack", current.releaseTrack)
            val role = json.optString("role", current.role)
            if (track != current.releaseTrack || role != current.role) {
                store.save(current.copy(releaseTrack = track, role = role))
            }
            PortalBetaCheckResult(
                eligible = json.optBoolean("eligible", false),
                releaseTrack = track,
                role = role,
                updateAvailable = json.optBoolean("updateAvailable", false),
                release = release,
            )
        }

    internal suspend fun fetchRelayTicket(): PortalRelayTicketResult = withContext(Dispatchers.IO) {
        val json = authenticatedJson("POST", "/relay/ticket", JSONObject())
        val defaultCtrl = json.optString("controlRelayUrl", "")
        val nodes = mutableListOf<cn.pocket.assistant.pc.PcRelayNode>()
        json.optJSONArray("nodes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sigAddr = o.optString("signalAddr", o.optString("idServer", "")).trim()
                val relAddr = o.optString("relayAddr", o.optString("relayServer", "")).trim()
                val ctrlUrl = o.optString("controlRelayUrl", defaultCtrl).trim()
                nodes.add(
                    cn.pocket.assistant.pc.PcRelayNode(
                        id = o.optString("id", "official").ifBlank { "official" },
                        name = o.optString("name", "官方中转").ifBlank { "官方中转" },
                        region = o.optString("region", "OFFICIAL").ifBlank { "OFFICIAL" },
                        idServer = sigAddr,
                        relayServer = relAddr,
                        publicKey = "",
                        controlRelayUrl = ctrlUrl,
                        enabled = true,
                        isPrimary = o.optBoolean("isPrimary", i == 0),
                        builtIn = true,
                        lastStatus = "已鉴权可用（登录账号自动下发）",
                    )
                )
            }
        }
        PortalRelayTicketResult(
            ticket = json.optString("ticket", ""),
            expiresAt = json.optLong("expiresAt", 0L),
            ttlSeconds = json.optInt("ttlSeconds", 900),
            tier = json.optString("tier", "official"),
            controlRelayUrl = defaultCtrl,
            nodes = nodes,
        )
    }

    suspend fun downloadAndVerifyBetaApk(
        release: PortalBetaRelease,
        progress: (UpdateProgress) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val session = store.load()
        if (!session.isSignedIn) throw UpdateException("unauthorized", "请先登录胖嘟账号。")
        val url = resolveDownloadUrl(session.portalBaseUrl, release)
        val parsed = url.toHttpUrlOrNull() ?: throw UpdateException("invalid_url", "内测包下载地址无效。")
        val loopback = allowLoopbackHttp && parsed.scheme == "http" && parsed.host in setOf("127.0.0.1", "::1")
        if (!parsed.isHttps && !loopback) throw UpdateException("invalid_url", "内测包必须通过 HTTPS 下载。")

        val response = openAuthorizedDownload(url, release.requiresAuthDownload)
        response.use { resp ->
            val body = resp.body ?: throw UpdateException("empty_response", "内测包响应为空。")
            val declaredLen = if (release.sizeBytes > 0) release.sizeBytes else body.contentLength()
            if (declaredLen > UpdateRules.MAX_APK_BYTES) {
                throw UpdateException("size_mismatch", "安装包体积超过允许上限。")
            }
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw UpdateException("storage_error", "无法创建内测包缓存目录。")
            }
            val stem = "beta-${release.versionCode}-${UUID.randomUUID()}"
            val part = File(directory, "$stem.part")
            val complete = File(directory, "$stem.apk")
            var kept = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var lastReport = 0L
                val totalForBar = declaredLen.coerceAtLeast(1L)
                part.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            received += n
                            if (received > UpdateRules.MAX_APK_BYTES || (release.sizeBytes > 0 && received > release.sizeBytes)) {
                                throw UpdateException("size_mismatch", "下载字节数超过内测清单声明的大小。")
                            }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            if (received - lastReport >= 256 * 1024 || received == declaredLen) {
                                progress(UpdateProgress(received, totalForBar))
                                lastReport = received
                            }
                        }
                    }
                    out.fd.sync()
                }
                if (release.sizeBytes > 0 && received != release.sizeBytes) {
                    throw UpdateException("size_mismatch", "安装包下载不完整，已自动清理。")
                }
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (actualSha != release.sha256.lowercase()) {
                    throw UpdateException("hash_mismatch", "内测安装包 SHA-256 校验不一致，已拒绝安装。")
                }
                if (!part.renameTo(complete)) {
                    throw UpdateException("storage_error", "无法保存已校验的内测安装包。")
                }
                // Enforce exact package name, newer versionCode, and SAME Android signing certificate!
                val installed = runtime.installed()
                val archive = runtime.archive(complete)
                val synthetic = UpdateManifest(
                    packageName = installed.packageName,
                    versionCode = release.versionCode,
                    versionName = archive.versionName.ifBlank { release.versionName },
                    minSdk = archive.minSdk,
                    apkUrl = url,
                    sha256 = actualSha,
                    sizeBytes = received,
                    notes = release.notes,
                )
                UpdateRules.verifyArchive(archive, synthetic, installed)
                runCatching {
                    authenticatedJson(
                        "POST",
                        "/beta/receipt",
                        JSONObject().put("releaseId", release.id).put("action", "downloaded").put("versionCode", release.versionCode)
                    )
                }
                kept = true
                complete
            } finally {
                part.delete()
                if (!kept) complete.delete()
            }
        }
    }

    fun installerIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apkFile)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun resolveDownloadUrl(portalBaseUrl: String, release: PortalBetaRelease): String {
        if (!release.requiresAuthDownload) return release.downloadUrl
        val base = normalizeBaseUrl(portalBaseUrl).toHttpUrlOrNull()
            ?: throw UpdateException("invalid_url", "服务器地址无效。")
        val origin = "${base.scheme}://${base.host}" + if ((base.scheme == "https" && base.port == 443) || (base.scheme == "http" && base.port == 80)) "" else ":${base.port}"
        return if (release.downloadPath.startsWith("/")) origin + release.downloadPath else release.downloadUrl
    }

    private fun openAuthorizedDownload(url: String, sendAuth: Boolean): okhttp3.Response {
        fun buildReq(token: String): Request {
            val b = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.android.package-archive, application/octet-stream")
                .header("Accept-Encoding", "identity")
            if (sendAuth && token.isNotBlank()) b.header("Authorization", "Bearer $token")
            return b.build()
        }
        var session = store.load()
        var resp = try {
            http.newCall(buildReq(session.accessToken)).execute()
        } catch (_: IOException) {
            throw UpdateException("network_error", "下载内测安装包失败，请检查网络。")
        }
        if (sendAuth && resp.code == 401 && session.refreshToken.isNotBlank()) {
            resp.close()
            session = refreshTokenSync(session.accessToken)
            resp = try {
                http.newCall(buildReq(session.accessToken)).execute()
            } catch (_: IOException) {
                throw UpdateException("network_error", "下载内测安装包失败，请检查网络。")
            }
        }
        if (resp.code in 300..399) {
            resp.close()
            throw UpdateException("redirect_refused", "下载地址发生重定向，已中止。")
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            val msg = if (code == 403) "当前账号无权下载此内测版本，或管理员已暂停下发。" else "下载服务器返回 HTTP $code。"
            throw UpdateException("http_error", msg)
        }
        return resp
    }

    private fun authenticatedJson(method: String, endpoint: String, body: JSONObject? = null): JSONObject {
        var session = store.load()
        if (!session.isSignedIn) throw UpdateException("unauthorized", "尚未登录胖嘟账号。")
        fun makeRequest(token: String): Request {
            val builder = Request.Builder()
                .url(apiUrl(session.portalBaseUrl, endpoint))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
            when (method) {
                "POST" -> builder.post((body ?: JSONObject()).toString().toRequestBody(jsonMedia))
                "DELETE" -> builder.delete()
                else -> builder.get()
            }
            return builder.build()
        }
        return try {
            executeJson(makeRequest(session.accessToken))
        } catch (err: UpdateException) {
            if (err.code == "http_401" && session.refreshToken.isNotBlank()) {
                session = refreshTokenSync(session.accessToken)
                executeJson(makeRequest(session.accessToken))
            } else {
                throw err
            }
        }
    }

    private fun refreshTokenSync(failedAccessToken: String? = null): PortalAccountSession = synchronized(REFRESH_LOCK) {
        val current = store.load()
        if (!failedAccessToken.isNullOrBlank() &&
            current.accessToken.isNotBlank() &&
            current.accessToken != failedAccessToken
        ) {
            return current
        }
        if (current.refreshToken.isBlank()) {
            store.clearAuthKeepBaseUrl()
            throw UpdateException("unauthorized", "登录已过期，请重新登录。")
        }
        val sentRefresh = current.refreshToken
        val payload = JSONObject().put("refresh", sentRefresh)
        val json = try {
            executeJson(
                Request.Builder()
                    .url(apiUrl(current.portalBaseUrl, "/auth/refresh"))
                    .header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
            )
        } catch (err: UpdateException) {
            if (err.code == "http_401" || err.code == "http_403") {
                if (store.load().refreshToken == sentRefresh) {
                    store.clearAuthKeepBaseUrl()
                }
                throw UpdateException("unauthorized", "登录凭证已失效，请重新登录。")
            }
            // Transient network / 5xx error: preserve stored session and let callers retry later.
            throw err
        }
        val newAccess = json.optString("access", "")
        val newRefresh = json.optString("refresh", "")
        if (newAccess.isBlank() || newRefresh.isBlank()) {
            throw UpdateException("bad_response", "登录刷新返回异常，已保留本地会话，请稍后重试。")
        }
        val updated = current.copy(accessToken = newAccess, refreshToken = newRefresh)
        store.save(updated)
        updated
    }

    private fun executeJson(request: Request): JSONObject {
        val resp = try {
            http.newCall(request).execute()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            throw UpdateException("network_error", "无法连接账号服务，请检查网络和服务器地址。")
        }
        resp.use {
            val raw = it.body?.string().orEmpty()
            val parsed = runCatching { JSONObject(raw) }.getOrNull()
            if (!it.isSuccessful) {
                val msg = parsed?.optJSONObject("error")?.optString("message")?.takeIf { s -> s.isNotBlank() }
                    ?: parsed?.optJSONObject("detail")?.optString("message")?.takeIf { s -> s.isNotBlank() }
                    ?: parsed?.optString("message")?.takeIf { s -> s.isNotBlank() }
                    ?: "请求失败（HTTP ${it.code}）。"
                throw UpdateException("http_${it.code}", msg)
            }
            return parsed ?: throw UpdateException("bad_response", "服务器未返回有效 JSON。")
        }
    }

    private fun parseBetaApplication(json: JSONObject): PortalBetaApplication = PortalBetaApplication(
        id = json.optString("id", ""),
        platform = json.optString("platform", "android"),
        deviceInfo = json.optString("deviceInfo", ""),
        reason = json.optString("reason", ""),
        status = json.optString("status", "pending"),
        adminNote = json.optString("adminNote", ""),
        assignedReleaseId = json.optString("assignedReleaseId", ""),
        createdAt = json.optString("createdAt", ""),
        reviewedAt = json.optString("reviewedAt", ""),
    )

    internal suspend fun fetchAccountDevices(): List<PortalAccountDevice> = withContext(Dispatchers.IO) {
        val json = authenticatedJson("GET", "/devices")
        parseAccountDevicesJson(json)
    }

    internal suspend fun removeAccountDevice(deviceCode: String): Boolean = withContext(Dispatchers.IO) {
        val digits = deviceCode.filter(Char::isDigit)
        if (digits.length < 6) throw UpdateException("invalid_device_code", "设备码格式不正确。")
        val json = authenticatedJson("DELETE", "/devices/$digits")
        json.optBoolean("removed", false)
    }

    private fun parseBetaRelease(json: JSONObject): PortalBetaRelease = PortalBetaRelease(
        id = json.optString("id", ""),
        platform = json.optString("platform", "android"),
        versionName = json.optString("versionName", ""),
        versionCode = json.optLong("versionCode", 0L),
        sha256 = json.optString("sha256", "").lowercase(),
        sizeBytes = json.optLong("sizeBytes", 0L),
        fileName = json.optString("fileName", ""),
        downloadUrl = json.optString("downloadUrl", ""),
        downloadPath = json.optString("downloadPath", ""),
        requiresAuthDownload = json.optBoolean("requiresAuthDownload", false),
        notes = json.optString("notes", ""),
        targetMode = json.optString("targetMode", "testers"),
        forced = json.optBoolean("forced", false),
        updatedAt = json.optString("updatedAt", ""),
    )

    companion object {
        private val REFRESH_LOCK = Any()

        internal fun parseAccountDevicesJson(json: JSONObject): List<PortalAccountDevice> {
            val arr = json.optJSONArray("devices") ?: return emptyList()
            val out = mutableListOf<PortalAccountDevice>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val code = obj.optString("device_code", "").filter(Char::isDigit)
                if (code.length < 6) continue
                fun readStrList(key: String): List<String> {
                    val a = obj.optJSONArray(key) ?: return emptyList()
                    val list = mutableListOf<String>()
                    for (j in 0 until a.length()) {
                        val s = a.optString(j, "").trim()
                        if (s.isNotEmpty()) list.add(s)
                    }
                    return list
                }
                out.add(
                    PortalAccountDevice(
                        deviceCode = code,
                        hostName = obj.optString("host_name", "").ifBlank { "PC-${code.takeLast(4)}" },
                        platform = obj.optString("platform", "windows").lowercase(),
                        appVersion = obj.optString("app_version", ""),
                        lanIps = readStrList("lan_ips"),
                        lanIpv6s = readStrList("lan_ipv6s"),
                        meshIp = obj.optString("mesh_ip", "").trim(),
                        streamPort = obj.optInt("stream_port", 21128).takeIf { it in 1..65535 } ?: 21128,
                        controlPort = obj.optInt("control_port", 21120).takeIf { it in 1..65535 } ?: 21120,
                        hostId = obj.optString("host_id", "").trim(),
                        lastSeenAt = obj.optLong("last_seen_at", 0L),
                        online = obj.optBoolean("online", false),
                    )
                )
            }
            return out.sortedWith(compareByDescending<PortalAccountDevice> { it.online }.thenByDescending { it.lastSeenAt })
        }
    }
}
