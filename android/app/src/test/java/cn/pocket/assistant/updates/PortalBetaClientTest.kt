package cn.pocket.assistant.updates

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.concurrent.thread

class PortalBetaClientTest {
    private lateinit var serverSocket: ServerSocket
    private lateinit var serverThread: Thread
    private lateinit var tempDir: File
    @Volatile private var running = true
    private var baseUrl = ""
    private var apkBytes = "fake-signed-beta-apk-v36".toByteArray()
    private var apkSha = ""
    private var userTrack = "stable"
    private var requireTotp = false
    private var pendingApp: JSONObject? = null
    private val refreshCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var validAccessToken = "acc-token-1"
    @Volatile private var validRefreshToken = "ref-token-1"
    @Volatile private var strictReplayOnRefresh = false

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("pangdu-portal-beta-test").toFile()
        apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
        serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        baseUrl = "http://127.0.0.1:${serverSocket.localPort}/pangdu"
        running = true
        serverThread = thread(isDaemon = true) {
            while (running) {
                val sock = try { serverSocket.accept() } catch (_: Exception) { break }
                try {
                    sock.soTimeout = 5000
                    handleClient(sock)
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }
    }

    @After
    fun tearDown() {
        running = false
        runCatching { serverSocket.close() }
        runCatching { serverThread.join(1000) }
        tempDir.deleteRecursively()
    }

    private fun handleClient(sock: java.net.Socket) {
        val input = BufferedInputStream(sock.getInputStream())
        val rawHeaders = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return
            rawHeaders.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                else -> 0
            }
            if (state == 4) break
        }
        val headerText = rawHeaders.toString("UTF-8")
        val lines = headerText.split("\r\n")
        val reqParts = lines.first().split(" ")
        val path = reqParts.getOrNull(1).orEmpty().substringBefore("?")
        val headers = linkedMapOf<String, String>()
        lines.drop(1).forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArray(contentLen)
        var off = 0
        while (off < contentLen) {
            val n = input.read(bodyBytes, off, contentLen - off)
            if (n < 0) break
            off += n
        }
        val bodyText = bodyBytes.toString(Charsets.UTF_8)

        fun writeResp(status: Int, contentType: String, payload: ByteArray) {
            val statusText = when (status) {
                200 -> "OK"
                201 -> "Created"
                401 -> "Unauthorized"
                404 -> "Not Found"
                409 -> "Conflict"
                else -> "Error"
            }
            val head = "HTTP/1.1 $status $statusText\r\nContent-Type: $contentType\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
            val out = sock.getOutputStream()
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(payload)
            out.flush()
        }

        fun writeJson(status: Int, json: JSONObject) = writeResp(status, "application/json", json.toString().toByteArray(Charsets.UTF_8))

        when (path) {
            "/pangdu/api/v1/site-config" -> {
                writeJson(200, JSONObject().put("email_verification_required", false).put("beta_apply_enabled", true))
            }
            "/pangdu/api/v1/auth/register" -> {
                val body = JSONObject(bodyText)
                writeJson(200, JSONObject()
                    .put("access", "acc-token-1")
                    .put("refresh", "ref-token-1")
                    .put("user", JSONObject()
                        .put("id", "usr_new")
                        .put("email", body.getString("email"))
                        .put("nickname", body.optString("nickname", ""))
                        .put("role", "user")
                        .put("release_track", "stable")))
            }
            "/pangdu/api/v1/auth/me/beta/apply" -> {
                if (pendingApp != null) {
                    writeJson(409, JSONObject().put("error", JSONObject().put("message", "你已有一条待管理员审核的内测申请")))
                } else {
                    val body = JSONObject(bodyText)
                    val app = JSONObject()
                        .put("id", "bapp_01")
                        .put("platform", body.optString("platform", "android"))
                        .put("deviceInfo", body.optString("deviceInfo", ""))
                        .put("reason", body.optString("reason", ""))
                        .put("status", "pending")
                        .put("adminNote", "")
                        .put("assignedReleaseId", "")
                        .put("createdAt", "2026-12-28T00:00:00Z")
                        .put("reviewedAt", "")
                    pendingApp = app
                    writeJson(201, JSONObject().put("ok", true).put("application", app))
                }
            }
            "/pangdu/api/v1/auth/me/beta/application" -> {
                val resp = JSONObject()
                    .put("releaseTrack", userTrack)
                    .put("role", "user")
                if (pendingApp != null) resp.put("application", pendingApp)
                writeJson(200, resp)
            }
            "/pangdu/api/v1/auth/login" -> {
                val body = JSONObject(bodyText)
                val totp = body.optString("totp", "")
                val resp = if (requireTotp && totp != "123456") {
                    JSONObject().put("need_totp", true).put("message", "请输入二次验证码")
                } else {
                    JSONObject()
                        .put("access", "acc-token-1")
                        .put("refresh", "ref-token-1")
                        .put("user", JSONObject()
                            .put("id", "usr_1")
                            .put("email", body.getString("email"))
                            .put("nickname", "Tester")
                            .put("role", "user")
                            .put("release_track", userTrack))
                }
                writeJson(200, resp)
            }
            "/pangdu/api/v1/auth/me/beta/redeem" -> {
                val body = JSONObject(bodyText)
                if (body.optString("code") == "PANGDU-OK-01") {
                    userTrack = "beta"
                    writeJson(200, JSONObject().put("ok", true).put("releaseTrack", "beta"))
                } else {
                    writeJson(404, JSONObject().put("error", JSONObject().put("message", "邀请码无效")))
                }
            }
            "/pangdu/api/v1/auth/me" -> {
                if (strictReplayOnRefresh && headers["authorization"] != "Bearer $validAccessToken") {
                    writeJson(401, JSONObject().put("message", "expired"))
                } else {
                    writeJson(200, JSONObject().put("user", JSONObject()
                        .put("id", "usr_1")
                        .put("email", "tester@example.com")
                        .put("nickname", "Tester")
                        .put("role", "user")
                        .put("release_track", userTrack)))
                }
            }
            "/pangdu/api/v1/auth/refresh" -> {
                val body = JSONObject(bodyText)
                val sent = body.optString("refresh", "")
                if (sent != validRefreshToken) {
                    writeJson(401, JSONObject().put("code", "refresh_invalid").put("message", "replayed"))
                } else {
                    val n = refreshCount.incrementAndGet()
                    Thread.sleep(60)
                    validAccessToken = "acc-token-rotated-$n"
                    validRefreshToken = "ref-token-rotated-$n"
                    writeJson(200, JSONObject().put("access", validAccessToken).put("refresh", validRefreshToken))
                }
            }
            "/pangdu/api/v1/beta/check" -> {
                val eligible = userTrack == "beta"
                val resp = JSONObject()
                    .put("eligible", eligible)
                    .put("releaseTrack", userTrack)
                    .put("role", "user")
                    .put("updateAvailable", eligible)
                if (eligible) {
                    resp.put("release", JSONObject()
                        .put("id", "beta_1234567890ab")
                        .put("platform", "android")
                        .put("versionName", "0.014-b36")
                        .put("versionCode", 36)
                        .put("sha256", apkSha)
                        .put("sizeBytes", apkBytes.size)
                        .put("fileName", "pangdu-b36.apk")
                        .put("downloadUrl", "$baseUrl/api/v1/beta/download/beta_1234567890ab")
                        .put("downloadPath", "/pangdu/api/v1/beta/download/beta_1234567890ab")
                        .put("requiresAuthDownload", true)
                        .put("notes", "测试内测下发")
                        .put("targetMode", "testers")
                        .put("forced", true)
                        .put("updatedAt", "2026-12-28T00:00:00Z"))
                }
                writeJson(200, resp)
            }
            "/pangdu/api/v1/beta/download/beta_1234567890ab" -> {
                if (headers["authorization"] != "Bearer acc-token-1") {
                    writeJson(401, JSONObject().put("message", "unauthorized"))
                } else {
                    writeResp(200, "application/vnd.android.package-archive", apkBytes)
                }
            }
            "/pangdu/api/v1/beta/receipt" -> writeJson(200, JSONObject().put("ok", true))
            else -> writeJson(404, JSONObject().put("message", "not found"))
        }
    }

    @Test
    fun loginRedeemCheckAndVerifiedDownload() = runBlocking {
        val prefs = InMemoryPrefs()
        val store = PortalAccountStore(prefs)
        val runtime = object : UpdateRuntime {
            override fun installed() = InstalledUpdateIdentity("cn.pocket.assistant", 35L, "0.014", 35, setOf("aa".repeat(32)))
            override fun archive(file: File) = ApkUpdateIdentity("cn.pocket.assistant", 36L, "0.014-b36", 31, setOf("aa".repeat(32)))
        }
        val client = PortalBetaClient(store, File(tempDir, "dl"), runtime, allowLoopbackHttp = true)

        requireTotp = true
        assertTrue(client.login(baseUrl, "tester@example.com", "Pass1234", "") is PortalLoginOutcome.NeedTotp)
        val signed = client.login(baseUrl, "tester@example.com", "Pass1234", "123456") as PortalLoginOutcome.SignedIn
        assertEquals("stable", signed.session.releaseTrack)

        val before = client.checkBeta(35L)
        assertFalse(before.updateAvailable)

        val upgraded = client.redeemInvite("pangdu-ok-01")
        assertEquals("beta", upgraded.releaseTrack)

        val after = client.checkBeta(35L)
        assertTrue(after.updateAvailable)
        val rel = after.release
        assertNotNull(rel)

        val file = client.downloadAndVerifyBetaApk(rel!!)
        assertTrue(file.isFile)
        assertEquals(apkBytes.size.toLong(), file.length())
    }

    @Test
    fun rejectsWrongSigner() = runBlocking {
        val prefs = InMemoryPrefs()
        val store = PortalAccountStore(prefs)
        userTrack = "beta"
        val badSignerRuntime = object : UpdateRuntime {
            override fun installed() = InstalledUpdateIdentity("cn.pocket.assistant", 35L, "0.014", 35, setOf("aa".repeat(32)))
            override fun archive(file: File) = ApkUpdateIdentity("cn.pocket.assistant", 36L, "0.014-b36", 31, setOf("bb".repeat(32)))
        }
        val client = PortalBetaClient(store, File(tempDir, "dl2"), badSignerRuntime, allowLoopbackHttp = true)
        client.login(baseUrl, "tester@example.com", "Pass1234", "")
        val rel = client.checkBeta(35L).release!!
        var caughtCode = ""
        try {
            client.downloadAndVerifyBetaApk(rel)
        } catch (err: UpdateException) {
            caughtCode = err.code
        }
        assertEquals("signature_mismatch", caughtCode)
    }

    @Test
    fun registerApplyAndPendingConflict() = runBlocking {
        val prefs = InMemoryPrefs()
        val store = PortalAccountStore(prefs)
        val runtime = object : UpdateRuntime {
            override fun installed() = InstalledUpdateIdentity("cn.pocket.assistant", 35L, "0.014", 35, setOf("aa".repeat(32)))
            override fun archive(file: File) = ApkUpdateIdentity("cn.pocket.assistant", 36L, "0.014-b36", 31, setOf("aa".repeat(32)))
        }
        val client = PortalBetaClient(store, File(tempDir, "dl3"), runtime, allowLoopbackHttp = true)
        val cfg = client.fetchSiteConfig(baseUrl)
        assertFalse(cfg.emailVerificationRequired)
        assertTrue(cfg.betaApplyEnabled)

        val regSession = client.register(baseUrl, "applicant@example.com", "Pass1234", "小明")
        assertEquals("stable", regSession.releaseTrack)
        assertEquals("user", regSession.role)

        val app = client.applyForBeta("android", "Pixel / Android 15", "测试 5G 远程")
        assertEquals("pending", app.status)
        assertEquals("android", app.platform)

        var dupCode = ""
        try {
            client.applyForBeta("android", "Pixel", "重复申请")
        } catch (err: UpdateException) {
            dupCode = err.code
        }
        assertEquals("http_409", dupCode)

        val fetched = client.fetchMyApplication()
        assertNotNull(fetched)
        assertEquals("bapp_01", fetched!!.id)
        assertEquals("pending", fetched.status)
    }

    @Test
    fun concurrentExpiredRefreshOnlyRefreshesOnceAndPreservesLogin() = runBlocking {
        val prefs = InMemoryPrefs()
        val store = PortalAccountStore(prefs)
        val runtime = object : UpdateRuntime {
            override fun installed() = InstalledUpdateIdentity("cn.pocket.assistant", 53L, "0.014", 53, setOf("aa".repeat(32)))
            override fun archive(file: File) = ApkUpdateIdentity("cn.pocket.assistant", 55L, "0.014-b55", 31, setOf("aa".repeat(32)))
        }
        strictReplayOnRefresh = true
        validAccessToken = "acc-fresh-server"
        validRefreshToken = "ref-initial-1"
        refreshCount.set(0)
        // Simulate saved session after upgrade whose access token has expired on server
        store.save(PortalAccountSession(
            portalBaseUrl = baseUrl,
            accessToken = "acc-expired-old",
            refreshToken = "ref-initial-1",
            userId = "usr_1",
            email = "tester@example.com",
            nickname = "Tester",
            role = "user",
            releaseTrack = "stable",
        ))

        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val startGate = java.util.concurrent.CountDownLatch(1)
        val threads = (1..4).map {
            thread(start = true) {
                startGate.await()
                try {
                    val c = PortalBetaClient(store, File(tempDir, "dl-race-$it"), runtime, allowLoopbackHttp = true)
                    runBlocking { c.fetchMe() }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        startGate.countDown()
        threads.forEach { it.join(5000) }

        assertTrue("Expected zero errors across concurrent refreshes, got: $errors", errors.isEmpty())
        assertEquals("Must only send ONE /auth/refresh across 4 concurrent 401s", 1, refreshCount.get())
        val finalSession = store.load()
        assertTrue("Session must remain signed in after concurrent refresh", finalSession.isSignedIn)
        assertEquals("acc-token-rotated-1", finalSession.accessToken)
        assertEquals("ref-token-rotated-1", finalSession.refreshToken)
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true; pending.clear() }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
