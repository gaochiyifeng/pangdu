// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.
// Clean-room PC -> Phone remote control host service (MediaProjection + Accessibility fallback +
// LAN TCP + Multi-Node E2EE Signaling/Blind Relay).

package cn.pocket.assistant.stream

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import cn.pocket.assistant.CredentialVault
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.R
import cn.pocket.assistant.device.PhoneAccessibilityService
import cn.pocket.assistant.pc.RelayPoolStore
import cn.pocket.assistant.updates.PortalRelayTicketManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

data class PhoneMirrorUiState(
    val running: Boolean = false,
    val deviceCode: String = "",
    val password: String = "",
    val lanIp: String = "",
    val captureMode: String = "idle", // "mediaProjection" | "a11y" | "idle"
    val signalingOnlineCount: Int = 0,
    val connectedClient: String = "",
    val fps: Int = 0,
    val statusText: String = "未开启"
)

class PhoneMirrorService : Service() {
    companion object {
        private const val PREFS_NAME = "pangdu_phone_mirror_v1"
        private const val KEY_DEVICE_CODE = "phone_device_code"
        private const val KEY_PASSWORD = "phone_password"
        private val CRED_LOCK = Any()

        private const val CHANNEL_ID = "pangdu_phone_mirror"
        private const val NOTIF_ID = 41092

        private const val ACTION_START = "cn.pocket.assistant.action.PHONE_MIRROR_START"
        private const val ACTION_STOP = "cn.pocket.assistant.action.PHONE_MIRROR_STOP"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_PROJECTION_DATA = "projection_data"
        private const val EXTRA_USE_A11Y_ONLY = "use_a11y_only"

        private val _uiState = MutableStateFlow(PhoneMirrorUiState())
        val uiState: StateFlow<PhoneMirrorUiState> = _uiState.asStateFlow()

        internal class PhoneMirrorCredentialStore(
            private val legacyPrefs: SharedPreferences,
            private val vault: CredentialVault,
        ) {
            constructor(context: Context) : this(
                legacyPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                vault = CredentialVault(
                    context.applicationContext,
                    "phone-mirror-vault.bin",
                    "pangdu-phone-mirror-v1",
                ),
            )

            private fun scrubLegacy() {
                if (legacyPrefs.contains(KEY_PASSWORD) || legacyPrefs.contains(KEY_DEVICE_CODE)) {
                    legacyPrefs.edit()
                        .remove(KEY_PASSWORD)
                        .remove(KEY_DEVICE_CODE)
                        .commit()
                }
            }

            fun ensureCredentials(): Pair<String, String> = synchronized(CRED_LOCK) {
                val stored = runCatching { vault.readMap() }.getOrDefault(emptyMap())
                var code = stored["device_code"].orEmpty().filter(Char::isDigit)
                var pw = stored["password"].orEmpty().trim()
                var changed = false

                if (code.length != 9) {
                    val legacyCode = legacyPrefs.getString(KEY_DEVICE_CODE, "").orEmpty().filter(Char::isDigit)
                    code = if (legacyCode.length == 9) legacyCode else generateDeviceCode()
                    changed = true
                }
                if (pw.length < 4) {
                    val legacyPw = legacyPrefs.getString(KEY_PASSWORD, "").orEmpty().trim()
                    pw = if (legacyPw.length >= 4) legacyPw else generatePassword()
                    changed = true
                }
                if (changed) {
                    vault.writeMap(mapOf("device_code" to code, "password" to pw))
                }
                scrubLegacy()
                code to pw
            }

            fun regeneratePassword(): String = synchronized(CRED_LOCK) {
                val (code, oldPw) = ensureCredentials()
                var nextPw = generatePassword()
                if (nextPw == oldPw) nextPw = generatePassword()
                vault.writeMap(mapOf("device_code" to code, "password" to nextPw))
                scrubLegacy()
                nextPw
            }
        }

        fun ensureCredentials(context: Context): Pair<String, String> {
            val (code, pw) = PhoneMirrorCredentialStore(context).ensureCredentials()
            val lanIp = findLanIpv4()
            _uiState.update { cur ->
                cur.copy(
                    deviceCode = code,
                    password = pw,
                    lanIp = if (lanIp.isNotBlank()) lanIp else cur.lanIp
                )
            }
            return code to pw
        }

        fun regeneratePassword(context: Context): String {
            val pw = PhoneMirrorCredentialStore(context).regeneratePassword()
            _uiState.update { it.copy(password = pw) }
            return pw
        }

        private fun generateDeviceCode(): String {
            val rng = SecureRandom()
            return (700_000_000 + rng.nextInt(199_999_999)).toString()
        }

        private fun generatePassword(): String {
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val rng = SecureRandom()
            return (1..8).map { chars[rng.nextInt(chars.length)] }.joinToString("")
        }

        fun findLanIpv4(): String {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
                var fallback = ""
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                    val name = nif.name.lowercase()
                    if (name.contains("tun") || name.contains("rmnet") || name.contains("ccmni")) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                            val ip = a.hostAddress.orEmpty()
                            if (name.startsWith("wlan")) return ip
                            if (fallback.isEmpty()) fallback = ip
                        }
                    }
                }
                fallback
            }.getOrDefault("")
        }

        fun startWithProjection(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, PhoneMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, data)
                putExtra(EXTRA_USE_A11Y_ONLY, false)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun startA11yFallback(context: Context) {
            val i = Intent(context, PhoneMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_USE_A11Y_ONLY, true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            val i = Intent(context, PhoneMirrorService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(i) }
        }
    }

    private val running = AtomicBoolean(false)
    private val qualityHd = AtomicBoolean(false)
    private val signalingOnline = AtomicInteger(0)
    private val activeClientSocket = AtomicReference<Socket?>(null)
    private val activeSignalSockets = CopyOnWriteArrayList<Socket>()

    private var serverSocket: ServerSocket? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var latestJpeg = AtomicReference<Triple<Int, Int, ByteArray>?>(null)
    private var latestFrameSeq = AtomicLong(0L)
    private var lastFrameSampleHash = 0L

    private var screenW = 1080
    private var screenH = 2400
    private var captureW = 540
    private var captureH = 1200
    private var captureDpi = 240
    private var useProjection = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownAll()
            stopSelf()
            return START_NOT_STICKY
        }

        val (code, _) = ensureCredentials(this)
        PortalRelayTicketManager.init(this)

        val a11yOnly = intent?.getBooleanExtra(EXTRA_USE_A11Y_ONLY, false) ?: true
        val resCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val projData: Intent? = intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        val wantProj = !a11yOnly && resCode == Activity.RESULT_OK && projData != null

        ensureChannel()
        val notif = buildNotification("等待电脑连接 · 设备码 ${formatCode(code)}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgType = if (wantProj) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIF_ID, notif, fgType)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        shutdownAll(keepForeground = true)
        running.set(true)
        detectScreenSize()

        useProjection = false
        if (wantProj && projData != null) {
            useProjection = setupMediaProjection(resCode, projData)
        }

        val modeStr = if (useProjection) "mediaProjection" else "a11y"
        val lanIp = findLanIpv4()
        _uiState.update {
            it.copy(
                running = true,
                lanIp = lanIp,
                captureMode = modeStr,
                connectedClient = "",
                fps = 0,
                statusText = if (useProjection) "已开启高清投屏被控 · 等待电脑连接" else "已开启无障碍画面被控 · 等待电脑连接"
            )
        }

        startLanServer()
        startSignalingLoops(code, lanIp)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdownAll()
        super.onDestroy()
    }

    private fun detectScreenSize() {
        val wm = getSystemService(WindowManager::class.java)
        val bounds = wm.maximumWindowMetrics.bounds
        screenW = bounds.width().coerceAtLeast(360)
        screenH = bounds.height().coerceAtLeast(640)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(dm)
        captureDpi = dm.densityDpi.takeIf { it in 120..640 } ?: resources.displayMetrics.densityDpi.coerceIn(120, 640)
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent): Boolean {
        return runCatching {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val mp = mpm.getMediaProjection(resultCode, data) ?: return false
            mediaProjection = mp
            val ht = HandlerThread("PangduPhoneCap").also { it.start() }
            captureThread = ht
            val handler = Handler(ht.looper)
            captureHandler = handler

            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (running.get()) {
                        shutdownAll()
                        stopSelf()
                    }
                }
            }, handler)

            rebuildVirtualDisplay(hd = qualityHd.get())
            true
        }.getOrDefault(false)
    }

    private fun rebuildVirtualDisplay(hd: Boolean) {
        val mp = mediaProjection ?: return
        val handler = captureHandler ?: return
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }

        val targetShort = if (hd) 720 else 504
        val minDim = minOf(screenW, screenH).coerceAtLeast(1)
        val scale = (targetShort.toFloat() / minDim.toFloat()).coerceAtMost(1f)
        captureW = ((screenW * scale).roundToInt() / 2 * 2).coerceAtLeast(240)
        captureH = ((screenH * scale).roundToInt() / 2 * 2).coerceAtLeast(320)

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        var lastEncodeNs = 0L

        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (activeClientSocket.get() == null) return@setOnImageAvailableListener
                val nowNs = System.nanoTime()
                val minIntervalNs = if (qualityHd.get()) 50_000_000L else 66_000_000L // ~20 / ~15 FPS
                if (nowNs - lastEncodeNs < minIntervalNs) return@setOnImageAvailableListener

                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureW
                val bmpW = captureW + rowPadding / pixelStride
                val rawBmp = Bitmap.createBitmap(bmpW, captureH, Bitmap.Config.ARGB_8888)
                try {
                    rawBmp.copyPixelsFromBuffer(buf)
                    val cropped = if (bmpW != captureW) {
                        Bitmap.createBitmap(rawBmp, 0, 0, captureW, captureH)
                    } else rawBmp
                    try {
                        val sampleHash = quickBitmapHash(cropped)
                        if (sampleHash == lastFrameSampleHash && latestJpeg.get() != null) return@setOnImageAvailableListener
                        val baos = ByteArrayOutputStream(32 * 1024)
                        val q = if (qualityHd.get()) 76 else 60
                        cropped.compress(Bitmap.CompressFormat.JPEG, q, baos)
                        lastFrameSampleHash = sampleHash
                        lastEncodeNs = nowNs
                        latestJpeg.set(Triple(captureW, captureH, baos.toByteArray()))
                        latestFrameSeq.incrementAndGet()
                    } finally {
                        if (cropped !== rawBmp) cropped.recycle()
                    }
                } finally {
                    rawBmp.recycle()
                }
            } catch (_: Throwable) {
            } finally {
                img.close()
            }
        }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "PangduPhoneMirror",
            captureW,
            captureH,
            captureDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun quickBitmapHash(bmp: Bitmap): Long {
        var h = 1125899906842597L
        val stepX = (bmp.width / 12).coerceAtLeast(1)
        val stepY = (bmp.height / 16).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                h = h * 31L + bmp.getPixel(x, y).toLong()
                x += stepX
            }
            y += stepY
        }
        return h
    }

    private fun startLanServer() {
        Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PhoneMirrorProtocol.DEFAULT_PORT))
                serverSocket = ss
                while (running.get() && !ss.isClosed) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    Thread({ serveClient(sock, "局域网电脑") }, "PhoneMirrorLanClient").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Exception) {
            }
        }, "PhoneMirrorLanAccept").apply {
            isDaemon = true
            start()
        }
    }

    private fun startSignalingLoops(deviceCode: String, lanIp: String) {
        val servers = RelayPoolStore.orderedSignalServers(this).ifEmpty {
            val auth = PortalRelayTicketManager.resolveAuthorizedSignalServerBlocking()
            if (auth.isNotBlank()) listOf(auth) else emptyList()
        }
        for (srv in servers) {
            val ep = StreamNetworkUtils.parseHostPort(srv, PangduStreamProtocol.DEFAULT_SIGNAL_PORT) ?: continue
            Thread({ runSignalLoop(ep.first, ep.second, deviceCode, lanIp) }, "PhoneMirrorSig-${ep.first}").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun runSignalLoop(host: String, port: Int, deviceCode: String, lanIp: String) {
        var backoffMs = 800L
        while (running.get()) {
            var markedOnline = false
            var sock: Socket? = null
            try {
                val s = StreamNetworkUtils.dialTcpSocket(host, port, 6000, preferPhysicalBind = true)
                sock = s
                activeSignalSockets.add(s)
                s.soTimeout = 0
                val authToken = PortalRelayTicketManager.getTicketBlocking()
                val lanArr = JSONArray().apply { if (lanIp.isNotBlank()) put(lanIp) }
                val reg = JSONObject()
                    .put("type", "register_host")
                    .put("deviceCode", deviceCode)
                    .put("hostName", Build.MODEL?.ifBlank { "Android-Phone" } ?: "Android-Phone")
                    .put("lanIps", lanArr)
                    .put("listenPort", PhoneMirrorProtocol.DEFAULT_PORT)
                    .apply { if (authToken.isNotBlank()) put("authToken", authToken) }
                val out = s.getOutputStream()
                synchronized(out) {
                    out.write((reg.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }

                val pingStop = AtomicBoolean(false)
                val pinger = Thread({
                    while (running.get() && !pingStop.get() && !s.isClosed) {
                        try {
                            Thread.sleep(20_000L)
                            if (!running.get() || pingStop.get() || s.isClosed) break
                            val ping = JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()).toString() + "\n"
                            synchronized(out) {
                                out.write(ping.toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        } catch (_: Exception) {
                            runCatching { s.close() }
                            break
                        }
                    }
                }, "PhoneMirrorSigPing").apply { isDaemon = true; start() }

                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                try {
                    while (running.get()) {
                        val line = reader.readLine() ?: break
                        val msg = runCatching { JSONObject(line.trim()) }.getOrNull() ?: continue
                        when (msg.optString("type")) {
                            "registered" -> {
                                if (msg.optBoolean("ok", false) && !markedOnline) {
                                    markedOnline = true
                                    backoffMs = 800L
                                    val cnt = signalingOnline.incrementAndGet()
                                    _uiState.update { it.copy(signalingOnlineCount = cnt) }
                                }
                            }
                            "incoming_session" -> {
                                val relayToken = msg.optString("relayToken", "").trim()
                                val clientName = msg.optString("clientName", "远程电脑").ifBlank { "远程电脑" }
                                val relayPort = msg.optInt("relayPort", PangduStreamProtocol.DEFAULT_RELAY_PORT)
                                    .takeIf { it in 1..65535 } ?: PangduStreamProtocol.DEFAULT_RELAY_PORT
                                val relayHost = msg.optString("relayAddr", "").substringBefore(':').trim().ifBlank { host }
                                if (relayToken.isNotBlank()) {
                                    Thread({
                                        dialRelayAndServe(relayHost, relayPort, relayToken, clientName)
                                    }, "PhoneMirrorRelaySession").apply { isDaemon = true; start() }
                                }
                            }
                        }
                    }
                } finally {
                    pingStop.set(true)
                    pinger.interrupt()
                }
            } catch (_: Exception) {
            } finally {
                if (markedOnline) {
                    val cnt = signalingOnline.decrementAndGet().coerceAtLeast(0)
                    _uiState.update { it.copy(signalingOnlineCount = cnt) }
                }
                sock?.let {
                    activeSignalSockets.remove(it)
                    runCatching { it.close() }
                }
            }
            if (!running.get()) break
            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
            backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
        }
    }

    private fun dialRelayAndServe(relayHost: String, relayPort: Int, relayToken: String, clientName: String) {
        try {
            val s = StreamNetworkUtils.dialTcpSocket(relayHost, relayPort, 8000, preferPhysicalBind = true)
            s.tcpNoDelay = true
            s.getOutputStream().write(("RELAY $relayToken\n").toByteArray(Charsets.US_ASCII))
            s.getOutputStream().flush()
            serveClient(s, clientName)
        } catch (_: Exception) {
        }
    }

    private fun serveClient(socket: Socket, clientLabel: String) {
        val prev = activeClientSocket.getAndSet(socket)
        runCatching { prev?.close() }
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val inp = DataInputStream(socket.getInputStream())
            val out = DataOutputStream(socket.getOutputStream())
            val writeLock = Any()

            val password = _uiState.value.password
            val hostNonce = PhoneMirrorProtocol.randomBytes(32)
            out.write(PhoneMirrorProtocol.MAGIC)
            out.write(hostNonce)
            out.flush()

            val clientNonce = PhoneMirrorProtocol.readExact(inp, 32)
            val clientMac = PhoneMirrorProtocol.readExact(inp, 32)
            val expectedMac = PhoneMirrorProtocol.computeAuthMac(password, hostNonce, clientNonce)
            if (!PhoneMirrorProtocol.constantTimeEquals(clientMac, expectedMac)) {
                out.writeByte(0)
                out.flush()
                return
            }
            out.writeByte(1)
            out.flush()
            socket.soTimeout = 0

            val (encKey, macKey) = PhoneMirrorProtocol.deriveSessionKeys(password, hostNonce, clientNonce)
            val cipher = PhoneMirrorProtocol.PdsrCipher(encKey, macKey)
            val sendSeq = AtomicLong(0L)
            var recvSeq = 0L

            fun sendFrame(type: Byte, payload: ByteArray) {
                synchronized(writeLock) {
                    val seq = sendSeq.getAndIncrement()
                    cipher.writeFrame(out, PhoneMirrorProtocol.DIR_PHONE_TO_PC, seq, type, payload)
                }
            }

            val a11yReady = PhoneAccessibilityService.instance != null
            val helloJson = JSONObject()
                .put("deviceName", Build.MODEL?.ifBlank { "Android 手机" } ?: "Android 手机")
                .put("screenW", screenW)
                .put("screenH", screenH)
                .put("a11yReady", a11yReady)
                .put("captureMode", if (useProjection) "mediaProjection" else "a11y")
                .toString()
            sendFrame(PhoneMirrorProtocol.MSG_HELLO, helloJson.toByteArray(Charsets.UTF_8))

            _uiState.update {
                it.copy(
                    connectedClient = clientLabel,
                    statusText = "正在被电脑控制（$clientLabel）"
                )
            }
            updateNotification("正在被「$clientLabel」控制 · 点停止立即断开")

            val sessionAlive = AtomicBoolean(true)
            val frameSender = Thread({
                var lastSentSeq = -1L
                var framesInSec = 0
                var fpsWindowStart = System.currentTimeMillis()
                lastFrameSampleHash = 0L
                while (running.get() && sessionAlive.get() && !socket.isClosed) {
                    try {
                        if (useProjection) {
                            val seqNow = latestFrameSeq.get()
                            val frame = latestJpeg.get()
                            if (frame != null && seqNow != lastSentSeq) {
                                lastSentSeq = seqNow
                                sendFrame(
                                    PhoneMirrorProtocol.MSG_JPEG,
                                    PhoneMirrorProtocol.packJpegPayload(frame.first, frame.second, frame.third)
                                )
                                framesInSec++
                            } else {
                                Thread.sleep(25L)
                            }
                        } else {
                            val bmp = captureViaAccessibilitySync()
                            if (bmp != null) {
                                try {
                                    val targetW = if (qualityHd.get()) 600 else 440
                                    val sc = (targetW.toFloat() / bmp.width.coerceAtLeast(1)).coerceAtMost(1f)
                                    val w = (bmp.width * sc).roundToInt().coerceAtLeast(240)
                                    val h = (bmp.height * sc).roundToInt().coerceAtLeast(320)
                                    val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                                    try {
                                        val baos = ByteArrayOutputStream(28 * 1024)
                                        scaled.compress(Bitmap.CompressFormat.JPEG, if (qualityHd.get()) 72 else 58, baos)
                                        sendFrame(
                                            PhoneMirrorProtocol.MSG_JPEG,
                                            PhoneMirrorProtocol.packJpegPayload(w, h, baos.toByteArray())
                                        )
                                        framesInSec++
                                    } finally {
                                        if (scaled !== bmp) scaled.recycle()
                                    }
                                } finally {
                                    bmp.recycle()
                                }
                            }
                            Thread.sleep(650L)
                        }
                        val now = System.currentTimeMillis()
                        if (now - fpsWindowStart >= 1000L) {
                            val curFps = framesInSec
                            framesInSec = 0
                            fpsWindowStart = now
                            _uiState.update { it.copy(fps = curFps) }
                        }
                    } catch (_: Exception) {
                        sessionAlive.set(false)
                        runCatching { socket.close() }
                        break
                    }
                }
            }, "PhoneMirrorFramePump").apply { isDaemon = true; start() }

            try {
                while (running.get() && sessionAlive.get() && !socket.isClosed) {
                    val (msgType, payload) = cipher.readFrame(inp, PhoneMirrorProtocol.DIR_PC_TO_PHONE, recvSeq++)
                    when (msgType) {
                        PhoneMirrorProtocol.MSG_PING -> sendFrame(PhoneMirrorProtocol.MSG_PONG, payload)
                        PhoneMirrorProtocol.MSG_CONTROL -> {
                            handleControlJson(String(payload, Charsets.UTF_8), ::sendFrame)
                        }
                    }
                }
            } finally {
                sessionAlive.set(false)
                frameSender.interrupt()
            }
        } catch (_: Exception) {
        } finally {
            activeClientSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            if (running.get()) {
                val code = _uiState.value.deviceCode
                _uiState.update {
                    it.copy(
                        connectedClient = "",
                        fps = 0,
                        statusText = if (useProjection) "已开启高清投屏被控 · 等待电脑连接" else "已开启无障碍画面被控 · 等待电脑连接"
                    )
                }
                updateNotification("等待电脑连接 · 设备码 ${formatCode(code)}")
            }
        }
    }

    private fun captureViaAccessibilitySync(): Bitmap? {
        val svc = PhoneAccessibilityService.instance ?: return null
        val ref = AtomicReference<Bitmap?>(null)
        val latch = CountDownLatch(1)
        svc.remoteTakeScreenshotBitmap { bmp ->
            ref.set(bmp)
            latch.countDown()
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    private fun handleControlJson(raw: String, sendFrame: (Byte, ByteArray) -> Unit) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val cmd = obj.optString("cmd", "")
        if (cmd == "quality") {
            val hd = obj.optString("level", "smooth").equals("hd", ignoreCase = true)
            if (qualityHd.getAndSet(hd) != hd && useProjection) {
                captureHandler?.post { runCatching { rebuildVirtualDisplay(hd) } }
            }
            return
        }
        val svc = PhoneAccessibilityService.instance
        if (svc == null) {
            val status = JSONObject()
                .put("a11yReady", false)
                .put("message", "手机尚未开启「胖嘟 · 手机控制」无障碍服务，当前仅预览画面无法点击")
                .toString()
            runCatching { sendFrame(PhoneMirrorProtocol.MSG_STATUS, status.toByteArray(Charsets.UTF_8)) }
            return
        }
        when (cmd) {
            "tap" -> svc.remoteTap(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
            "longpress" -> svc.remoteLongPress(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
            "swipe" -> svc.remoteSwipe(
                obj.optDouble("x1", 0.5).toFloat(),
                obj.optDouble("y1", 0.7).toFloat(),
                obj.optDouble("x2", 0.5).toFloat(),
                obj.optDouble("y2", 0.3).toFloat(),
                obj.optLong("ms", 260L)
            )
            "key" -> svc.remoteGlobalAction(obj.optString("action", ""))
            "text" -> svc.remoteInputText(obj.optString("value", ""))
        }
    }

    private fun shutdownAll(keepForeground: Boolean = false) {
        running.set(false)
        runCatching { activeClientSocket.getAndSet(null)?.close() }
        activeSignalSockets.forEach { runCatching { it.close() } }
        activeSignalSockets.clear()
        signalingOnline.set(0)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null
        latestJpeg.set(null)
        if (!keepForeground) {
            _uiState.update {
                it.copy(
                    running = false,
                    captureMode = "idle",
                    signalingOnlineCount = 0,
                    connectedClient = "",
                    fps = 0,
                    statusText = "未开启"
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "电脑控手机服务", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "显示手机当前正允许电脑远程查看与控制"
                    }
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PhoneMirrorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.avatar_dog)
            .setContentTitle("胖嘟 · 电脑控手机已开启")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "立即停止被控", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun formatCode(code: String): String {
        val d = code.filter(Char::isDigit)
        return if (d.length == 9) "${d.substring(0, 3)} ${d.substring(3, 6)} ${d.substring(6, 9)}" else d
    }
}
