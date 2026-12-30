package cn.pocket.assistant.stream

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStreamReader
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class WarmPunchPhase {
    IDLE,
    PUNCHING,
    WARM,
    FAILED
}

data class WarmPunchStatus(
    val pcId: String,
    val phase: WarmPunchPhase = WarmPunchPhase.IDLE,
    val route: StreamRoute? = null,
    val endpoint: String = "",
    val rttMs: Int = -1,
    val phoneIpv6: String = "",
    val pcIpv6: String = "",
    val isTcpDirect: Boolean = false,
    val summary: String = "",
    val detail: String = "",
    val updatedAtMs: Long = 0L,
    val expiresAtMs: Long = 0L
) {
    val isWarmReady: Boolean
        get() = phase == WarmPunchPhase.WARM && (expiresAtMs == 0L || System.currentTimeMillis() < expiresAtMs)
}

data class WarmTunnelLease(
    val tunnel: Pds1UdpTunnel,
    val route: StreamRoute,
    val endpoint: String
)

/**
 * Scheme A+ Smart Pre-Punched Warm Tunnel Pool:
 * - Coordinates IPv6 + IPv4 bidirectional UDP hole-punching via signaling ("matchmaker only, 0 relay bytes!")
 * - On success: keeps the punched UDP socket alive with 14B PDU1 PING/PONG every 3s (~12 KB/hr, 0% host GPU/capture)
 *   for up to 180s and live-updates RTT on the Device card; clicking "60FPS 远控" takes over in ~0.3s!
 * - On failure: closes temporary sockets cleanly, cools down for 60s (prevents firewall port-scan rate limits),
 *   and leaves all default relay/direct paths untouched.
 */
object WarmPunchPool {
    private const val WARM_TTL_MS = 175_000L
    private const val FAILURE_COOLDOWN_MS = 60_000L
    private const val PRE_PUNCH_CLIENT_NAME = "pangdu-pre-punch-android"

    private class ActiveSlot(
        val pcId: String,
        val deviceCode: String,
        val tunnel: Pds1UdpTunnel,
        val route: StreamRoute,
        val endpoint: String,
        val expiresAtMs: Long,
        val phoneIpv6: String,
        val pcIpv6: String
    )

    private class WarmTcp6Slot(
        val pcId: String,
        val deviceCode: String,
        val ip6: String,
        val port: Int,
        val expiresAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSlots = ConcurrentHashMap<String, ActiveSlot>()
    private val warmTcp6Slots = ConcurrentHashMap<String, WarmTcp6Slot>()
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val lastFailedAt = ConcurrentHashMap<String, Long>()
    private val _statusByPc = MutableStateFlow<Map<String, WarmPunchStatus>>(emptyMap())
    val statusByPc: StateFlow<Map<String, WarmPunchStatus>> = _statusByPc.asStateFlow()

    init {
        scope.launch {
            while (true) {
                delay(1_200L)
                tickKeepaliveAndExpiry()
            }
        }
    }

    fun statusFor(pcId: String): WarmPunchStatus? = _statusByPc.value[pcId]

    /** Returns a verified Direct TCP6 (:21128) endpoint if available (immune to cross-carrier UDP QoS, 0ms signaling!). */
    fun takeWarmTcp6Endpoint(pcId: String, deviceCode: String = ""): Pair<String, Int>? {
        val now = System.currentTimeMillis()
        val key = when {
            pcId.isNotBlank() && warmTcp6Slots.containsKey(pcId) -> pcId
            deviceCode.isNotBlank() -> warmTcp6Slots.entries.firstOrNull {
                it.value.deviceCode.equals(deviceCode.trim(), ignoreCase = true)
            }?.key
            else -> null
        } ?: return null

        val slot = warmTcp6Slots[key] ?: return null
        if (now >= slot.expiresAtMs) {
            warmTcp6Slots.remove(key)
            clearStatusIfWarm(slot.pcId)
            return null
        }
        return slot.ip6 to slot.port
    }

    /** Atomically hands over a live warm tunnel when user clicks "60FPS 远控" (0ms takeover!). */
    fun takeWarmTunnel(pcId: String, deviceCode: String = ""): WarmTunnelLease? {
        val now = System.currentTimeMillis()
        val key = when {
            pcId.isNotBlank() && activeSlots.containsKey(pcId) -> pcId
            deviceCode.isNotBlank() -> activeSlots.entries.firstOrNull {
                it.value.deviceCode.equals(deviceCode.trim(), ignoreCase = true)
            }?.key
            else -> null
        } ?: return null

        val slot = activeSlots.remove(key) ?: return null
        if (!slot.tunnel.isAlive || now >= slot.expiresAtMs) {
            runCatching { slot.tunnel.close() }
            clearStatusIfWarm(slot.pcId)
            return null
        }
        clearStatusIfWarm(slot.pcId)
        return WarmTunnelLease(slot.tunnel, slot.route, slot.endpoint)
    }

    /** Clears failure cooldowns (e.g., when network switches Wi-Fi <-> 5G) so next auto-punch retries immediately. */
    fun onNetworkChanged() {
        lastFailedAt.clear()
        val now = System.currentTimeMillis()
        for ((key, slot) in activeSlots.entries) {
            if (!slot.tunnel.isAlive || now >= slot.expiresAtMs) {
                activeSlots.remove(key)
                runCatching { slot.tunnel.close() }
                clearStatusIfWarm(key)
            }
        }
        for ((key, slot) in warmTcp6Slots.entries) {
            if (now >= slot.expiresAtMs) {
                warmTcp6Slots.remove(key)
                clearStatusIfWarm(key)
            }
        }
    }

    fun release(pcId: String) {
        activeSlots.remove(pcId)?.let { runCatching { it.tunnel.close() } }
        warmTcp6Slots.remove(pcId)
        _statusByPc.update { it - pcId }
    }

    /**
     * Triggers an automatic or manual concurrent IPv6 + IPv4 UDP pre-punch for [pcId].
     * - If [forceManual] is false: skips if already warm or within 60s failure cooldown.
     * - If [forceManual] is true: resets cooldown, closes stale slot, and punches immediately.
     */
    fun triggerPrePunch(
        pcId: String,
        pcName: String,
        deviceCode: String,
        signalServer: String,
        forceManual: Boolean = false
    ) {
        triggerPrePunch(pcId, pcName, deviceCode, listOf(signalServer), forceManual)
    }

    fun triggerPrePunch(
        pcId: String,
        pcName: String,
        deviceCode: String,
        signalServers: List<String>,
        forceManual: Boolean = false
    ) {
        val cleanId = pcId.trim()
        val cleanCode = deviceCode.trim()
        val cleanServers = signalServers.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanId.isEmpty() || cleanCode.isEmpty() || cleanServers.isEmpty()) return

        val now = System.currentTimeMillis()
        if (!forceManual) {
            val existing = activeSlots[cleanId]
            if (existing != null && existing.tunnel.isAlive && now < existing.expiresAtMs) return
            val existingTcp6 = warmTcp6Slots[cleanId]
            if (existingTcp6 != null && now < existingTcp6.expiresAtMs) return
            val failedTs = lastFailedAt[cleanId] ?: 0L
            if (now - failedTs < FAILURE_COOLDOWN_MS) return
        } else {
            lastFailedAt.remove(cleanId)
            warmTcp6Slots.remove(cleanId)
            activeSlots.remove(cleanId)?.let { runCatching { it.tunnel.close() } }
        }

        if (inFlight.putIfAbsent(cleanId, true) != null) return

        publish(
            WarmPunchStatus(
                pcId = cleanId,
                phase = WarmPunchPhase.PUNCHING,
                summary = "正在通过信令协调 IPv6 / IPv4 双向打洞…",
                detail = "服务器仅帮双端交换地址，不走中继流量",
                updatedAtMs = now
            )
        )

        scope.launch {
            try {
                runPrePunchBlocking(cleanId, pcName, cleanCode, cleanServers)
            } finally {
                inFlight.remove(cleanId)
            }
        }
    }

    private fun runPrePunchBlocking(pcId: String, pcName: String, deviceCode: String, signalServers: List<String>) {
        val sigEps = signalServers.mapNotNull {
            StreamNetworkUtils.parseHostPort(it, PangduStreamProtocol.DEFAULT_SIGNAL_PORT)
        }.distinct()
        if (sigEps.isEmpty()) {
            recordFail(pcId, "", "", "信令服务器地址无效", "请检查节点池配置")
            return
        }

        StreamNetworkUtils.resetVpnBypassTelemetry()
        val vpnActive = StreamNetworkUtils.isVpnActive()
        val phoneV6s = StreamNetworkUtils.findGlobalUnicastIpv6s()
        val phoneV6 = phoneV6s.firstOrNull().orEmpty()
        val phoneUla = if (phoneV6.isEmpty()) StreamNetworkUtils.findUlaIpv6s().firstOrNull().orEmpty() else ""

        val udp4Sock = StreamNetworkUtils.openPhysicalUdp4Socket()
        val udp6Socks = if (phoneV6s.isNotEmpty()) {
            StreamNetworkUtils.openPhysicalUdp6Sockets(phoneV6s, maxCount = 3)
        } else emptyList()

        var transferV4 = false
        var transferredV6Sock: DatagramSocket? = null
        try {
            val primaryEp = sigEps.first()
            val v4Cands = if (udp4Sock != null) {
                val stunServers = StunClient.defaultStunServers(primaryEp.first, primaryEp.second)
                runCatching { StunClient.probeMulti(udp4Sock, stunServers, timeoutMs = 850) }.getOrDefault(emptyList())
            } else emptyList()
            val v6Cands = udp6Socks.map { (ip6, s6) -> "[$ip6]:${s6.localPort}" }
            val allCands = v6Cands + v4Cands

            val authToken = cn.pocket.assistant.updates.PortalRelayTicketManager.getTicketBlocking()
            val req = JSONObject()
                .put("type", "dial_peer")
                .put("deviceCode", deviceCode)
                .put("clientName", PRE_PUNCH_CLIENT_NAME)
                .put("preferRelay", false)
                .apply { if (authToken.isNotBlank()) put("authToken", authToken) }
            if (allCands.isNotEmpty()) {
                req.put("clientPubUdpAddr", allCands.first())
                val arr = JSONArray()
                allCands.forEach { arr.put(it) }
                req.put("clientPubUdpAddrs", arr)
            }
            val reqBytes = (req.toString() + "\n").toByteArray(Charsets.UTF_8)

            var matchedSock: Socket? = null
            var matchedReader: BufferedReader? = null
            var matchedResp: JSONObject? = null
            var lastErrMsg = "$pcName 暂未在线"
            for (ep in sigEps) {
                var candidateSock: Socket? = null
                try {
                    candidateSock = StreamNetworkUtils.dialTcpSocket(ep.first, ep.second, 4000, preferPhysicalBind = true)
                    candidateSock.soTimeout = 4000
                    candidateSock.getOutputStream().write(reqBytes)
                    candidateSock.getOutputStream().flush()
                    val r = BufferedReader(InputStreamReader(candidateSock.getInputStream(), Charsets.UTF_8))
                    val line = r.readLine()
                    if (line == null) {
                        lastErrMsg = "信令无响应"
                        runCatching { candidateSock.close() }
                        continue
                    }
                    val respObj = JSONObject(line.trim())
                    if (respObj.optBoolean("ok", false)) {
                        matchedSock = candidateSock
                        matchedReader = r
                        matchedResp = respObj
                        break
                    }
                    lastErrMsg = respObj.optString("message", "$pcName 暂未在线")
                    runCatching { candidateSock.close() }
                } catch (e: Exception) {
                    lastErrMsg = e.message ?: lastErrMsg
                    runCatching { candidateSock?.close() }
                }
            }

            if (matchedSock == null || matchedReader == null || matchedResp == null) {
                recordFail(pcId, phoneV6, "", lastErrMsg, "请确认电脑端胖嘟已启动并登录同一中转节点")
                return
            }

            matchedSock.use { s ->
                val reader = matchedReader
                val resp = matchedResp

                val sessionId = resp.optString("sessionId", "").trim()
                val remoteListenPort = resp.optInt("listenPort", PangduStreamProtocol.DEFAULT_STREAM_PORT)
                    .takeIf { it in 1..65535 } ?: PangduStreamProtocol.DEFAULT_STREAM_PORT
                val pcV6List = ArrayList<String>()
                resp.optJSONArray("lanIpv6s")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i, "").trim()
                        if (StreamNetworkUtils.isGlobalUnicastIpv6(v)) pcV6List.add(v)
                    }
                }
                val pcV6 = pcV6List.firstOrNull().orEmpty()

                val liveV4 = CopyOnWriteArrayList<String>()
                val liveV6 = CopyOnWriteArrayList<String>()
                fun addHostCand(raw: String) {
                    val c = raw.trim()
                    if (c.isEmpty()) return
                    if (c.startsWith("[")) {
                        if (!liveV6.contains(c)) liveV6.add(c)
                    } else {
                        if (!liveV4.contains(c)) liveV4.add(c)
                    }
                }
                addHostCand(resp.optString("hostPubUdpAddr", ""))
                resp.optJSONArray("hostPubUdpAddrs")?.let { arr ->
                    for (i in 0 until arr.length()) addHostCand(arr.optString(i, ""))
                }

                val reading = AtomicBoolean(true)
                val sigEnded = AtomicBoolean(false)
                val sigThread = Thread({
                    try {
                        s.soTimeout = 3600
                        while (reading.get()) {
                            val next = reader.readLine() ?: break
                            val msg = runCatching { JSONObject(next.trim()) }.getOrNull() ?: continue
                            if (msg.optString("type") == "punch_info") {
                                addHostCand(msg.optString("pubUdpAddr", ""))
                                addHostCand(msg.optString("hostPubUdpAddr", ""))
                                msg.optJSONArray("pubUdpAddrs")?.let { arr ->
                                    for (i in 0 until arr.length()) addHostCand(arr.optString(i, ""))
                                }
                                msg.optJSONArray("hostPubUdpAddrs")?.let { arr ->
                                    for (i in 0 until arr.length()) addHostCand(arr.optString(i, ""))
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        sigEnded.set(true)
                    }
                }, "WarmPunchSigReader").apply { isDaemon = true; start() }

                val cancelled = AtomicBoolean(false)
                val udpWinner = AtomicReference<Triple<DatagramSocket, InetSocketAddress, StreamRoute>?>(null)
                val tcp6Winner = AtomicReference<Triple<String, Int, Int>?>(null) // (ip6, port, rttMs)
                val probeTcp6 = phoneV6.isNotEmpty() && pcV6List.isNotEmpty()
                val threadsCount = udp6Socks.size + (if (udp4Sock != null) 1 else 0) + (if (probeTcp6) 1 else 0)
                val latch = CountDownLatch(threadsCount)

                // Track 0: Direct TCP6 (:21128) probe (bypasses VPN + completely immune to cross-carrier UDP QoS!)
                val tTcp6 = if (probeTcp6) {
                    Thread({
                        try {
                            for (ip6 in pcV6List) {
                                if (cancelled.get()) break
                                val t0 = System.nanoTime()
                                val probed = runCatching {
                                    StreamNetworkUtils.dialTcpSocket(ip6, remoteListenPort, 1200, preferPhysicalBind = true)
                                }.getOrNull()
                                if (probed != null) {
                                    val rtt = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceIn(1, 2000)
                                    runCatching { probed.close() }
                                    if (tcp6Winner.compareAndSet(null, Triple(ip6, remoteListenPort, rtt))) {
                                        cancelled.set(true)
                                    }
                                    break
                                }
                            }
                        } finally {
                            latch.countDown()
                        }
                    }, "WarmPunchTcp6").apply { isDaemon = true; start() }
                } else null

                // Track 1: Multi-socket per-IPv6 concurrent UDP6 hole-punch (3.8s window, all dual-SIM IPv6s in parallel!)
                val orderedV6Socks = if (pcV6List.isNotEmpty() && udp6Socks.size > 1) {
                    val prefOrder = StreamNetworkUtils.prioritizeMatchingIpv6s(udp6Socks.map { it.first }, pcV6List)
                    val idxMap = prefOrder.withIndex().associate { it.value to it.index }
                    udp6Socks.sortedBy { idxMap[it.first] ?: Int.MAX_VALUE }
                } else udp6Socks

                val t6List = orderedV6Socks.mapIndexed { idx, (_, s6) ->
                    Thread({
                        try {
                            val peer = UdpPuncher.punch(
                                socket = s6,
                                sessionId = sessionId,
                                initialCandidates = liveV6.toList(),
                                liveCandidates = liveV6,
                                timeoutMs = 3800,
                                intervalMs = 50,
                                sprayRange = 0,
                                noMoreLiveCandidates = sigEnded,
                                cancelled = cancelled
                            )
                            if (peer != null && udpWinner.compareAndSet(null, Triple(s6, peer, StreamRoute.P2P_V6))) {
                                cancelled.set(true)
                            }
                        } finally {
                            latch.countDown()
                        }
                    }, "WarmPunchV6-$idx").apply { isDaemon = true; start() }
                }

                // Track 2: Tailscale-grade 128-socket Dual-Side Birthday-Paradox & Stride IPv4 UDP hole-punch
                val t4 = if (udp4Sock != null) {
                    Thread({
                        try {
                            val auxFactory = StreamNetworkUtils.newPhysicalUdp4BatchFactory()
                            val hit = UdpPuncher.punchMulti(
                                primarySocket = udp4Sock,
                                sessionId = sessionId,
                                role = "client",
                                initialCandidates = liveV4.toList(),
                                liveCandidates = liveV4,
                                auxSocketFactory = auxFactory,
                                auxSocketCount = 127,
                                timeoutMs = 4200,
                                linearSpan = 220,
                                randomBurst = 512,
                                noMoreLiveCandidates = sigEnded,
                                cancelled = cancelled
                            )
                            if (hit != null) {
                                runCatching {
                                    hit.socket.receiveBufferSize = 1024 * 1024
                                    hit.socket.sendBufferSize = 512 * 1024
                                }
                                if (udpWinner.compareAndSet(null, Triple(hit.socket, hit.peer, StreamRoute.P2P_UDP))) {
                                    cancelled.set(true)
                                } else if (hit.socket !== udp4Sock) {
                                    runCatching { hit.socket.close() }
                                }
                            }
                        } finally {
                            latch.countDown()
                        }
                    }, "WarmPunchV4").apply { isDaemon = true; start() }
                } else null

                try {
                    latch.await(4700L, TimeUnit.MILLISECONDS)
                } finally {
                    cancelled.set(true)
                    reading.set(false)
                    runCatching { s.close() }
                    runCatching { sigThread.interrupt() }
                    runCatching { tTcp6?.join(150) }
                    t6List.forEach { runCatching { it.join(150) } }
                    runCatching { t4?.join(150) }
                }

                // Prefer Direct TCP6 if it connected (zero cross-carrier UDP QoS throttling + zero signaling on click!)
                val wonTcp6 = tcp6Winner.get()
                if (wonTcp6 != null) {
                    val (ip6, port, tcpRtt) = wonTcp6
                    val ep = "[$ip6]:$port"
                    val nowMs = System.currentTimeMillis()
                    val expMs = nowMs + 10 * 60_000L
                    StreamNetworkUtils.rememberDirectIpv6Endpoint(pcId, ip6, port)
                    StreamNetworkUtils.rememberDirectIpv6Endpoint(deviceCode, ip6, port)
                    warmTcp6Slots[pcId] = WarmTcp6Slot(pcId, deviceCode, ip6, port, expMs)
                    activeSlots.remove(pcId)?.let { runCatching { it.tunnel.close() } }
                    val bypassTag = if (vpnActive) " · 已自动绕过 VPN" else ""
                    publish(
                        WarmPunchStatus(
                            pcId = pcId,
                            phase = WarmPunchPhase.WARM,
                            route = StreamRoute.P2P_V6,
                            endpoint = ep,
                            rttMs = tcpRtt,
                            phoneIpv6 = phoneV6,
                            pcIpv6 = ip6,
                            isTcpDirect = true,
                            summary = "🟢 IPv6 TCP 直连已就绪 · ${tcpRtt}ms（点远控 0.3s 秒开）",
                            detail = "免疫跨网 UDP 限速 · 0 中继流量$bypassTag · $ep",
                            updatedAtMs = nowMs,
                            expiresAtMs = expMs
                        )
                    )
                    return
                }

                val won = udpWinner.get()
                if (won != null) {
                    val (winSock, peer, route) = won
                    if (route == StreamRoute.P2P_V6) transferredV6Sock = winSock
                    else if (winSock === udp4Sock) transferV4 = true
                    val tunnel = Pds1UdpTunnel(winSock, peer)
                    val ep = if (route == StreamRoute.P2P_V6) "[${peer.address.hostAddress ?: peer.hostString}]:${peer.port}"
                    else "${peer.address.hostAddress ?: peer.hostString}:${peer.port}"
                    val nowMs = System.currentTimeMillis()
                    val expMs = nowMs + WARM_TTL_MS

                    warmTcp6Slots.remove(pcId)
                    activeSlots.put(
                        pcId,
                        ActiveSlot(pcId, deviceCode, tunnel, route, ep, expMs, phoneV6, pcV6)
                    )?.let { old -> runCatching { old.tunnel.close() } }

                    val label = if (route == StreamRoute.P2P_V6) "IPv6 双向打洞直连" else "IPv4 UDP 打洞直连"
                    val bypassTag = if (vpnActive) " · 已自动绕过 VPN" else ""
                    publish(
                        WarmPunchStatus(
                            pcId = pcId,
                            phase = WarmPunchPhase.WARM,
                            route = route,
                            endpoint = ep,
                            rttMs = tunnel.currentRttMs(), // -1 until first clean +150ms PONG arrives (zero spike pollution!)
                            phoneIpv6 = phoneV6,
                            pcIpv6 = pcV6,
                            isTcpDirect = false,
                            summary = "🟢 $label 已打通（点远控 0.3 秒直连秒开）",
                            detail = "热洞 3s 心跳测速保活中 · 0 中继流量$bypassTag · $ep",
                            updatedAtMs = nowMs,
                            expiresAtMs = expMs
                        )
                    )
                    return
                }

                // Neither TCP6, UDP6 nor IPv4 punched: crystal-clear diagnostic (highlighting VPN block if detected!)
                val vpnBlocked = StreamNetworkUtils.wasVpnBypassBlocked()
                val v6Hint = when {
                    vpnActive && vpnBlocked -> "手机 VPN 禁止了内核绕过（请在 VPN「分应用代理」中放行「胖嘟」或临时关闭 VPN）"
                    vpnActive && phoneV6.isNotEmpty() && pcV6.isNotEmpty() -> "双端均有 IPv6，但手机 VPN 正在拦截直连包（请在 VPN 分应用代理中放行「胖嘟」）"
                    phoneV6.isNotEmpty() && pcV6.isEmpty() -> "手机有公网 IPv6，电脑无公网 IPv6（建议开启家里路由器 IPv6）"
                    phoneV6.isEmpty() && pcV6.isNotEmpty() -> "电脑有公网 IPv6，手机当前无公网 IPv6（切 5G 可直连）"
                    phoneV6.isEmpty() && pcV6.isEmpty() -> if (phoneUla.isNotEmpty()) "双端仅内网 IPv6（无公网段）" else "双端均无公网 IPv6"
                    else -> "双端均有 IPv6 但运营商/防火墙阻断"
                }
                recordFail(
                    pcId = pcId,
                    phoneIpv6 = phoneV6,
                    pcIpv6 = pcV6,
                    summary = "未打通直连（保持默认通道）",
                    detail = "$v6Hint · 点远控将自动走中继兜底"
                )
            }
        } catch (e: Exception) {
            recordFail(pcId, phoneV6, "", "预打洞探测异常（保持原状）", e.message ?: "网络波动")
        } finally {
            if (!transferV4) runCatching { udp4Sock?.close() }
            udp6Socks.forEach { (_, s6) ->
                if (s6 !== transferredV6Sock) runCatching { s6.close() }
            }
        }
    }

    private fun tickKeepaliveAndExpiry() {
        val now = System.currentTimeMillis()
        for ((pcId, slot) in activeSlots.entries) {
            if (!slot.tunnel.isAlive || now >= slot.expiresAtMs) {
                activeSlots.remove(pcId)
                runCatching { slot.tunnel.close() }
                clearStatusIfWarm(pcId)
                continue
            }
            val liveRtt = slot.tunnel.currentRttMs()
            if (liveRtt > 0) {
                _statusByPc.update { map ->
                    val cur = map[pcId] ?: return@update map
                    if (cur.phase != WarmPunchPhase.WARM) return@update map
                    map + (pcId to cur.copy(rttMs = liveRtt, updatedAtMs = now))
                }
            }
        }
        for ((pcId, slot) in warmTcp6Slots.entries) {
            if (now >= slot.expiresAtMs) {
                warmTcp6Slots.remove(pcId)
                clearStatusIfWarm(pcId)
            }
        }
    }

    private fun recordFail(pcId: String, phoneIpv6: String, pcIpv6: String, summary: String, detail: String) {
        val now = System.currentTimeMillis()
        lastFailedAt[pcId] = now
        publish(
            WarmPunchStatus(
                pcId = pcId,
                phase = WarmPunchPhase.FAILED,
                phoneIpv6 = phoneIpv6,
                pcIpv6 = pcIpv6,
                summary = summary,
                detail = detail,
                updatedAtMs = now
            )
        )
    }

    private fun clearStatusIfWarm(pcId: String) {
        _statusByPc.update { map ->
            val cur = map[pcId] ?: return@update map
            if (cur.phase == WarmPunchPhase.WARM) map - pcId else map
        }
    }

    private fun publish(status: WarmPunchStatus) {
        _statusByPc.update { it + (status.pcId to status) }
    }
}
