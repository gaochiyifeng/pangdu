package cn.pocket.assistant.pc

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class RelayRejectedException(val code: String) : IOException(
    when (code) {
        "HOST_OFFLINE" -> "电脑当前未连接到中继。请确认电脑上的胖嘟助手正在运行并已开启跨网中继。"
        "UNAUTHORIZED" -> "电脑中继未授权此手机，可能已撤销配对。请在电脑「直连与中继」核对。"
        "PAIR_DENIED" -> "中继未核对到本次配对码，请在电脑「直连与中继」重新生成免配置配对码。"
        "BUSY" -> "电脑当前并发连接数已满，请先断开不用的会话再试。"
        "TIMEOUT" -> "电脑未及时响应中继连接，请检查电脑网络后重试。"
        else -> "加密中继连接失败，请检查中继地址与电脑状态。"
    }
)

private class WebSocketTunnelFramePipe(
    private val ws: WebSocket,
    private val queue: LinkedBlockingQueue<Any>
) : TunnelFramePipe {
    private val writeLock = Any()
    @Volatile private var closed = false

    companion object {
        val EOF = Any()
    }

    override fun sendFrame(type: Byte, payload: ByteArray) {
        require(payload.size <= TunnelCrypto.MAX_PAYLOAD)
        val packet = ByteArray(5 + payload.size)
        packet[0] = type
        packet[1] = (payload.size ushr 24).toByte()
        packet[2] = (payload.size ushr 16).toByte()
        packet[3] = (payload.size ushr 8).toByte()
        packet[4] = payload.size.toByte()
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, packet, 5, payload.size)
        synchronized(writeLock) {
            if (closed || !ws.send(packet.toByteString())) throw IOException("Relay WebSocket closed")
        }
    }

    override fun receiveFrame(): Pair<Byte, ByteArray>? {
        val item = try { queue.take() } catch (_: InterruptedException) { return null }
        if (item === EOF) {
            queue.offer(EOF)
            return null
        }
        if (item is Throwable) throw IOException(item.message ?: "Relay closed", item)
        val bytes = item as ByteArray
        if (bytes.size < 5) throw IOException("Short relay frame")
        val type = bytes[0]
        val len = ((bytes[1].toInt() and 0xFF) shl 24) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 8) or
            (bytes[4].toInt() and 0xFF)
        if (len != bytes.size - 5 || len > TunnelCrypto.MAX_PAYLOAD) throw IOException("Mismatched relay frame")
        return type to bytes.copyOfRange(5, bytes.size)
    }

    override fun close() {
        closed = true
        runCatching { ws.close(1000, "") }
        queue.offer(EOF)
    }
}

internal object TunnelClient {
    private val wsHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun normalizeRelayUrl(raw: String, allowLoopback: Boolean = false): String {
        val value = raw.trim().trimEnd('/')
        if (value.isEmpty()) return ""
        require(value.length <= 300) { "中继地址过长" }
        val loopbackOk = allowLoopback && Regex("https?://(127\\.0\\.0\\.1|localhost)(:[1-9][0-9]{0,4})?(/[A-Za-z0-9._-]{1,64})*").matches(value)
        if (loopbackOk) return value
        require(Regex("https://[A-Za-z0-9.-]+(:[1-9][0-9]{0,4})?(/[A-Za-z0-9._-]{1,64})*").matches(value)) {
            "中继地址需为 https://域名 或 https://域名/路径"
        }
        val host = value.removePrefix("https://").substringBefore('/').substringBefore(':')
        require('.' in host && !host.endsWith(".localhost")) { "中继地址不能使用本地主机名" }
        return value
    }

    private fun toWsUrl(normalizedBase: String, suffix: String): String =
        (if (normalizedBase.startsWith("https://")) "wss://" + normalizedBase.removePrefix("https://")
        else "ws://" + normalizedBase.removePrefix("http://")) + suffix

    data class ConnectedTunnel(
        val session: AndroidTunnelSession,
        val endpoint: String,
        val routeKind: String
    )

    private val racePool by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "pangdu-tunnel-race").apply { isDaemon = true } }
    }

    fun connect(
        pc: Computer,
        route: DirectRoute,
        proof: PhoneProof?,
        inviteCode: String = "",
        allowLoopbackRelay: Boolean = false,
        onCancelable: (Closeable) -> Unit = {},
        onPresented: (String) -> Unit = {}
    ): ConnectedTunnel {
        val policy = pc.routePolicy
        val hasRelay = pc.relay.isNotBlank()
        val tryDirect = policy != Computer.ROUTE_RELAY
        val tryRelay = hasRelay && policy != Computer.ROUTE_DIRECT

        // Single-path fast branches
        if (tryDirect && !tryRelay) {
            return connectDirect(pc, route, 8500, onPresented)
        }
        if (!tryDirect && tryRelay) {
            return connectViaRelay(pc, proof, inviteCode, policy == Computer.ROUTE_RELAY, allowLoopbackRelay, onCancelable, onPresented)
        }
        if (!tryDirect && !tryRelay) {
            throw IOException("没有可用的连接线路")
        }

        // Happy Eyeballs parallel race (RFC 8305 style):
        // Give LAN/Hotspot direct a 350ms head start (same-LAN connects in 2-25ms!).
        // If direct hasn't won within 350ms, start cross-network relay concurrently — first winner wins, loser is closed!
        val winner = CompletableFuture<ConnectedTunnel>()
        val winnerTaken = AtomicBoolean(false)
        val directErr = CompletableFuture<Throwable?>()
        val relayErr = CompletableFuture<Throwable?>()

        fun acceptResult(res: ConnectedTunnel) {
            if (winnerTaken.compareAndSet(false, true)) {
                winner.complete(res)
            } else {
                runCatching { res.session.close() }
            }
        }

        val directFuture = racePool.submit {
            try {
                val res = connectDirect(pc, route, 2800, onPresented)
                acceptResult(res)
                directErr.complete(null)
            } catch (review: IdentityReview) {
                if (winnerTaken.compareAndSet(false, true)) winner.completeExceptionally(review)
                directErr.complete(review)
            } catch (t: Throwable) {
                directErr.complete(t)
                if (relayErr.isDone && !winner.isDone) {
                    val rErr = relayErr.getNow(null)
                    winner.completeExceptionally(rErr ?: t)
                }
            }
        }

        // Wait up to 350ms for instant same-LAN direct win before launching relay
        try {
            return winner.get(350, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause ?: e
            if (cause is IdentityReview) throw cause
            // Direct already failed cleanly within 350ms -> fall through immediately to relay
        } catch (_: java.util.concurrent.TimeoutException) {
            // Direct still dialing -> start relay in parallel!
        }

        val relayFuture = racePool.submit {
            try {
                val res = connectViaRelay(pc, proof, inviteCode, false, allowLoopbackRelay, onCancelable, onPresented)
                acceptResult(res)
                relayErr.complete(null)
            } catch (review: IdentityReview) {
                if (winnerTaken.compareAndSet(false, true)) winner.completeExceptionally(review)
                relayErr.complete(review)
            } catch (t: Throwable) {
                relayErr.complete(t)
                if (directErr.isDone && !winner.isDone) {
                    winner.completeExceptionally(t)
                }
            }
        }

        return try {
            winner.get(16, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            directFuture.cancel(true)
            relayFuture.cancel(true)
            val cause = e.cause ?: e
            when (cause) {
                is IdentityReview -> throw cause
                is RelayRejectedException -> throw cause
                is IOException -> throw cause
                else -> throw IOException(cause.message ?: "连接电脑失败", cause)
            }
        } catch (e: Exception) {
            directFuture.cancel(true)
            relayFuture.cancel(true)
            throw IOException("连接电脑超时", e)
        }
    }

    private fun connectDirect(
        pc: Computer,
        route: DirectRoute,
        timeoutMs: Int,
        onPresented: (String) -> Unit
    ): ConnectedTunnel {
        val addresses = pc.directAddresses()
        val (addr, socket) = route.choose(addresses, pc.port, timeoutOverride = timeoutMs)
        return connectOverSocket(socket, addr, pc.fingerprint, routeLabel(addr) + " · 免配置加密", onPresented)
    }

    internal fun connectOverSocket(
        socket: Socket,
        endpoint: String,
        expectedFingerprint: String,
        routeKind: String,
        onPresented: (String) -> Unit = {}
    ): ConnectedTunnel {
        socket.tcpNoDelay = true
        socket.soTimeout = 10_000
        val pipe = StreamTunnelFramePipe(socket.getInputStream(), socket.getOutputStream(), socket)
        return try {
            val session = TunnelCrypto.connectClient(pipe, expectedFingerprint)
            socket.soTimeout = 0
            ConnectedTunnel(session, endpoint, routeKind)
        } catch (review: IdentityReview) {
            onPresented(endpoint)
            pipe.close()
            throw review
        } catch (e: Exception) {
            pipe.close()
            throw e
        }
    }

    private fun connectViaRelay(
        pc: Computer,
        proof: PhoneProof?,
        inviteCode: String,
        pinned: Boolean,
        allowLoopback: Boolean,
        onCancelable: (Closeable) -> Unit,
        onPresented: (String) -> Unit
    ): ConnectedTunnel {
        val base = normalizeRelayUrl(pc.relay, allowLoopback)
        require(pc.fingerprint.isNotBlank()) { "使用加密中继前需先扫码保存电脑指纹" }
        val hostId = java.security.MessageDigest.getInstance("SHA-256")
            .digest(pc.fingerprint.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        val ts = System.currentTimeMillis()
        val nonce = TunnelCrypto.randomHex32()
        val authToken = cn.pocket.assistant.updates.PortalRelayTicketManager.getTicketBlocking()
        val hello = when {
            inviteCode.isNotEmpty() -> JSONObject()
                .put("type", "pair")
                .put("hostId", hostId)
                .put("ts", ts)
                .put("nonce", nonce)
                .put("pairHash", TunnelCrypto.pairHash(inviteCode))
            proof != null -> proof.relayConnect(hostId, ts, nonce)
            else -> throw IOException("经加密中继连接需先完成手机配对")
        }.apply {
            if (authToken.isNotBlank()) put("authToken", authToken)
        }

        val ready = CompletableFuture<Unit>()
        val queue = LinkedBlockingQueue<Any>()
        val wsUrl = toWsUrl(base, "/v1/relay/phone")
        val request = Request.Builder().url(wsUrl).build()
        val ws = wsHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(hello.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (ready.isDone) return
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                when (parsed?.optString("type")) {
                    "ready" -> ready.complete(Unit)
                    "error" -> ready.completeExceptionally(RelayRejectedException(parsed.optString("code")))
                    else -> ready.completeExceptionally(IOException("中继返回格式异常"))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                queue.put(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!ready.isDone) ready.completeExceptionally(IOException("中继关闭了连接"))
                queue.offer(WebSocketTunnelFramePipe.EOF)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!ready.isDone) ready.completeExceptionally(IOException("无法连接加密中继", t))
                queue.offer(t)
            }
        })
        onCancelable(Closeable {
            ws.cancel()
            if (!ready.isDone) ready.completeExceptionally(IOException("连接已取消"))
            queue.offer(WebSocketTunnelFramePipe.EOF)
        })

        try {
            ready.get(14, TimeUnit.SECONDS)
        } catch (e: Exception) {
            ws.cancel()
            val cause = e.cause ?: e
            if (cause is RelayRejectedException) throw cause
            throw IOException(cause.message ?: "加密中继连接超时", cause)
        }

        val pipe = WebSocketTunnelFramePipe(ws, queue)
        return try {
            val session = TunnelCrypto.connectClient(pipe, pc.fingerprint)
            ConnectedTunnel(session, base, if (pinned) "加密中继（已固定）" else "加密中继")
        } catch (review: IdentityReview) {
            onPresented(base)
            pipe.close()
            throw review
        } catch (e: Exception) {
            pipe.close()
            throw e
        }
    }

    /**
     * Zero-consent unattended connect via 9-digit Device Code + Access Password (or LAN IP + Password).
     * Automatically prefers LAN direct if an IP is given or hinted, then falls back to blind relay `type:"access"`.
     * Inside E2EE tunnel, runs HMAC-SHA256 `auth-access` and auto-enrolls the phone's RSA key with ZERO clicks on PC!
     */
    fun connectUnattended(
        targetRaw: String,
        passwordRaw: String,
        relayUrl: String,
        proof: PhoneProof,
        pcIdForBookmark: String = java.util.UUID.randomUUID().toString(),
        lanHintHost: String = "",
        lanHintPort: Int = 21120,
        allowLoopbackRelay: Boolean = false
    ): Pair<ConnectedTunnel, Computer> {
        val target = targetRaw.trim()
        val pw = passwordRaw.trim()
        require(target.isNotEmpty()) { "请输入电脑 9 位设备码或局域网 IP" }
        require(pw.length >= 4) { "请输入电脑连接密码（至少 4 位）" }

        val digitsOnly = target.filter { it.isDigit() }
        val isDeviceCode = digitsOnly.length == 9 && '.' !in target
        val normalizedRelay = if (relayUrl.isBlank()) "https://relay.example.com/pangdu-relay" else normalizeRelayUrl(relayUrl, allowLoopbackRelay)

        var pipe: TunnelFramePipe? = null
        var routeKind = ""
        var usedHost = ""
        var usedPort = 21120

        fun openTcp(host: String, port: Int, timeoutMs: Int): TunnelFramePipe {
            val socket = Socket()
            try {
                socket.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                socket.tcpNoDelay = true
                socket.soTimeout = 10_000
                return StreamTunnelFramePipe(socket.getInputStream(), socket.getOutputStream(), socket)
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }

        if (!isDeviceCode) {
            val hostPart = target.substringBefore(':').trim()
            val portPart = if (':' in target && target.indexOf(':') == target.lastIndexOf(':')) {
                target.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: 21120
            } else 21120
            pipe = openTcp(hostPart, portPart, 3500)
            routeKind = routeLabel(hostPart) + " · 密码直连"
            usedHost = hostPart
            usedPort = portPart
        } else {
            if (lanHintHost.isNotBlank()) {
                pipe = runCatching {
                    openTcp(lanHintHost, if (lanHintPort in 1..65535) lanHintPort else 21120, 1500)
                }.onSuccess {
                    routeKind = routeLabel(lanHintHost) + " · 密码直连"
                    usedHost = lanHintHost
                    usedPort = if (lanHintPort in 1..65535) lanHintPort else 21120
                }.getOrNull()
            }
            if (pipe == null) {
                pipe = openRelayAccessPipe(normalizedRelay, digitsOnly, pw)
                routeKind = "跨网盲密文中继 · 免同意"
            }
        }

        val finalPipe = pipe ?: throw IOException("无法建立加密连接")
        val session = try {
            TunnelCrypto.connectClientUnpinned(finalPipe)
        } catch (e: Exception) {
            runCatching { finalPipe.close() }
            throw e
        }

        try {
            val authRes = session.openStream("auth-access").use { st ->
                val reader = java.io.BufferedReader(java.io.InputStreamReader(st.inputStream, Charsets.UTF_8))
                val chalRaw = reader.readLine().orEmpty()
                if (chalRaw.isBlank()) throw IOException("目标电脑尚未更新到支持免同意密码连接的版本")
                val chalObj = JSONObject(chalRaw)
                if (chalObj.has("ok") && !chalObj.optBoolean("ok", true)) {
                    throw IOException(chalObj.optString("message").ifBlank { "目标电脑拒绝认证" })
                }
                val challenge = chalObj.optString("challenge")
                if (challenge.isBlank()) throw IOException("认证挑战格式异常")

                val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply {
                    init(javax.crypto.spec.SecretKeySpec(pw.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                }
                val proofHex = mac.doFinal("pangdu-access-v1|$challenge|${session.hostFingerprint}".toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                val reply = JSONObject()
                    .put("proof", proofHex)
                    .put("phoneModulus", proof.modulusBase64)
                    .toString() + "\n"
                st.outputStream.write(reply.toByteArray(Charsets.UTF_8))
                st.outputStream.flush()

                val resRaw = reader.readLine().orEmpty()
                if (resRaw.isBlank()) throw IOException("密码认证未返回结果")
                val resObj = JSONObject(resRaw)
                if (!resObj.optBoolean("ok", false)) {
                    throw IOException(resObj.optString("message").ifBlank { "连接密码不正确" })
                }
                resObj
            }

            val pcName = authRes.optString("host").trim().ifBlank { if (usedHost.isNotBlank()) usedHost else "电脑 $digitsOnly" }.take(60)
            val pcUser = authRes.optString("user").trim().take(100)
            val devCode = authRes.optString("deviceCode").ifBlank { digitsOnly }
            val usableUsedHost = usedHost.takeIf { h ->
                h.isNotBlank() && !h.startsWith("127.") && !h.equals("localhost", true) && h != "::1"
            }.orEmpty()
            val safeHost = usableUsedHost.ifBlank {
                val cand = pcName.filter { it.isLetterOrDigit() || it == '-' || it == '.' }.trim('.', '-')
                if (cand.isNotEmpty() && cand.any { it.isLetter() } && !cand.equals("localhost", true)) cand
                else "pc-${devCode.ifBlank { "pangdu" }}"
            }
            val bookmark = Computer(
                id = pcIdForBookmark,
                name = pcName,
                host = safeHost,
                user = pcUser,
                port = usedPort,
                fingerprint = session.hostFingerprint,
                lastConnected = System.currentTimeMillis(),
                lastRoute = usableUsedHost,
                pairedPhone = proof.id,
                mode = Computer.MODE_TUNNEL,
                relay = normalizedRelay,
                routePolicy = Computer.ROUTE_AUTO
            ).checked(allowLoopbackRelay = allowLoopbackRelay)

            val endpoint = usedHost.ifBlank { normalizedRelay }
            return ConnectedTunnel(session, endpoint, routeKind) to bookmark
        } catch (e: Exception) {
            runCatching { session.close() }
            throw e
        }
    }

    private fun openRelayAccessPipe(normalizedBase: String, deviceCode9: String, password: String): TunnelFramePipe {
        val hash = TunnelCrypto.accessHash(deviceCode9, password)
        require(hash.length == 64) { "需要 9 位设备码与至少 4 位连接密码" }
        val ts = System.currentTimeMillis()
        val nonce = TunnelCrypto.randomHex32()
        val authToken = cn.pocket.assistant.updates.PortalRelayTicketManager.getTicketBlocking()
        val hello = JSONObject()
            .put("type", "access")
            .put("deviceCode", deviceCode9)
            .put("ts", ts)
            .put("nonce", nonce)
            .put("accessHash", hash)
            .apply { if (authToken.isNotBlank()) put("authToken", authToken) }
        val ready = CompletableFuture<Unit>()
        val queue = LinkedBlockingQueue<Any>()
        val wsUrl = toWsUrl(normalizedBase, "/v1/relay/phone")
        val ws = wsHttp.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(hello.toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (ready.isDone) return
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                when (parsed?.optString("type")) {
                    "ready" -> ready.complete(Unit)
                    "error" -> {
                        val code = parsed.optString("code").uppercase()
                        val msg = when (code) {
                            "AUTH_REQUIRED" -> "使用官方中转需先登录胖嘟邮箱账号（设置 → 版本更新 → 登录账号）；局域网直连免登录"
                            "HOST_OFFLINE" -> "目标电脑当前不在线，或尚未登录启用官方中转"
                            "ACCESS_DENIED", "UNAUTHORIZED" -> "连接密码不正确，已被中继拒绝"
                            "BUSY" -> "目标电脑当前并发连接较多，请稍后再试"
                            "TIMEOUT" -> "目标电脑响应超时，请稍后再试"
                            else -> "跨网免同意连接失败（$code）"
                        }
                        ready.completeExceptionally(IOException(msg))
                    }
                    else -> ready.completeExceptionally(IOException("中继响应格式异常"))
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { queue.put(bytes.toByteArray()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!ready.isDone) ready.completeExceptionally(IOException("中继关闭了连接"))
                queue.offer(WebSocketTunnelFramePipe.EOF)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!ready.isDone) ready.completeExceptionally(IOException("无法连接跨网加密中继", t))
                queue.offer(t)
            }
        })
        try {
            ready.get(14, TimeUnit.SECONDS)
        } catch (e: Exception) {
            ws.cancel()
            val cause = e.cause ?: e
            throw IOException(cause.message ?: "跨网连接超时", cause)
        }
        return WebSocketTunnelFramePipe(ws, queue)
    }
}
