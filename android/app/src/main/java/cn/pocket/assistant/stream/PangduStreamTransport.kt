package cn.pocket.assistant.stream

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class StreamConnectConfig(
    val deviceCode: String = "",
    val warmKey: String = "",
    val password: String = "",
    val targetLanIp: String = "",
    val targetMeshIp: String = "",
    val streamPort: Int = PangduStreamProtocol.DEFAULT_STREAM_PORT,
    val signalServer: String = "",
    val fallbackSignalServers: List<String> = emptyList(),
    val relayServer: String = "",
    val clientName: String = "Android-Phone",
    val wantAudio: Boolean = true,
    val forceRelay: Boolean = false,
    val skipLanProbe: Boolean = false,
    val allowLoopback: Boolean = false,
    val connectTimeoutMs: Int = 8_000,
    val lanTimeoutMs: Int = 750,
    val meshTimeoutMs: Int = 1_500,
    val pingIntervalMs: Long = 1_500L
)

sealed class StreamConnectionState {
    data object Idle : StreamConnectionState()
    data class Connecting(val stage: String) : StreamConnectionState()
    data class Connected(
        val route: StreamRoute,
        val endpoint: String,
        val hostName: String,
        val deviceCode: String,
        val initialPreset: QualityPreset,
        val width: Int,
        val height: Int,
        val fps: Int,
        val monitors: List<StreamMonitorInfo>
    ) : StreamConnectionState()

    data class AuthFailed(val code: String, val message: String) : StreamConnectionState()
    data class Disconnected(val reason: String, val recoverable: Boolean) : StreamConnectionState()
}

data class StreamTelemetry(
    val route: StreamRoute = StreamRoute.RELAY,
    val endpoint: String = "",
    val rttMs: Int = -1,
    val receiveFps: Int = 0,
    val hostFps: Double = 0.0,
    val receiveMbps: Double = 0.0,
    val hostBitrateKbps: Int = 0,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val encoder: String = "",
    val preset: QualityPreset = QualityPreset.BALANCED,
    val activeMonitorIndex: Int = 0,
    val monitors: List<StreamMonitorInfo> = emptyList()
)

class StreamAuthException(val code: String, message: String) : IOException(message)
class StreamSignalException(val code: String, message: String) : IOException(message)

interface PangduStreamListener {
    fun onVideoFrame(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean)
    fun onAudioPacket(payload: ByteArray, timestampUs: Long)
    fun onControlEvent(event: StreamControlEvent)
    fun onStateChanged(state: StreamConnectionState) {}
}

data class Ipv6PunchDiagResult(
    val ready: Boolean,
    val phoneIpv6: String,
    val phoneUlaOnly: String,
    val phoneInternetMs: Int,
    val pcIpv6: String,
    val punchRttMs: Int,
    val method: String,
    val summary: String,
    val tip: String
)

/**
 * Network interface & IPv4/IPv6 classification helpers implementing `PROTOCOL.md` Section 5:
 * - Physical-NIC binding (excludes virtual proxy adapters and `198.18.0.0/15` synthetic ranges)
 * - Tailscale/Headscale `100.64.0.0/10` CGNAT mesh detection
 * - Blind relay endpoint resolution matching `pangdu-stream-server`.
 */
object StreamNetworkUtils {
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val EXCLUDED_IFACE_KEYWORDS = listOf(
        "clash", "wintun", "mihomo", "tun", "tap", "utun", "wg",
        "tailscale", "headscale", "v2ray", "sing-box", "dummy", "lo"
    )

    private const val DIRECT_V6_CACHE_TTL_MS = 10 * 60_000L

    private data class CachedDirectIpv6(
        val ip6: String,
        val port: Int,
        val expiresAtMs: Long
    )

    @Volatile
    private var appContext: android.content.Context? = null
    private val lastVpnBypassBlockedFlag = AtomicBoolean(false)
    private val lastVpnBypassSucceededFlag = AtomicBoolean(false)
    private val directIpv6Cache = ConcurrentHashMap<String, CachedDirectIpv6>()

    /** Initializes kernel-level physical network binding (bypasses Android VPN TUN when allowed by OS). */
    fun init(context: android.content.Context) {
        appContext = context.applicationContext
    }

    fun wasVpnBypassBlocked(): Boolean = lastVpnBypassBlockedFlag.get()
    fun wasVpnBypassSucceeded(): Boolean = lastVpnBypassSucceededFlag.get()

    fun resetVpnBypassTelemetry() {
        lastVpnBypassBlockedFlag.set(false)
        lastVpnBypassSucceededFlag.set(false)
    }

    /**
     * Returns true ONLY when THIS app's active default route is captured by an Android VPN (`TRANSPORT_VPN`).
     * When the user excludes 胖嘟 in Clash/v2ray Access Control, `cm.activeNetwork` is the real 5G/Wi-Fi
     * network (NO TRANSPORT_VPN), even though other apps still use VPN in `cm.allNetworks`!
     */
    fun isVpnActive(): Boolean {
        val ctx = appContext ?: return false
        return runCatching {
            val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNet) ?: return false
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
        }.getOrDefault(false)
    }

    /**
     * Resolves VPN state, underlying physical Android Networks, and local physical IPv4 ONCE
     * and returns a lightweight closure for opening 127+ auxiliary UDP4 hole-punch sockets in <10ms
     * (zero repeated ConnectivityManager Binder IPCs or NetworkInterface enumerations, and compact
     * socket buffers until a winning socket is promoted!).
     */
    fun newPhysicalUdp4BatchFactory(): () -> DatagramSocket? {
        val vpnCaptured = isVpnActive()
        val physNets = if (vpnCaptured) findPhysicalNetworks(preferIpv6 = false) else emptyList()
        val localIp = if (!vpnCaptured || physNets.isEmpty()) findPhysicalLocalIpv4() else null
        return {
            var created: DatagramSocket? = null
            if (vpnCaptured && physNets.isNotEmpty()) {
                for (net in physNets) {
                    val sock = runCatching {
                        DatagramSocket(null).apply {
                            reuseAddress = true
                            net.bindSocket(this)
                            bind(null)
                        }
                    }.getOrNull()
                    if (sock != null) {
                        lastVpnBypassSucceededFlag.set(true)
                        created = sock
                        break
                    }
                }
            }
            if (created == null) {
                created = (if (localIp != null) runCatching { DatagramSocket(0, localIp) }.getOrNull() else null)
                    ?: runCatching { DatagramSocket(0) }.getOrNull()
            }
            created
        }
    }

    /**
     * Opens a physical-NIC IPv4 DatagramSocket.
     * - When app is NOT routed through VPN: binds directly to physical local IPv4 (zero cross-NIC interference).
     * - When app IS routed through VPN: creates an UNBOUND `DatagramSocket(null)`, calls `net.bindSocket()` BEFORE
     *   `bind(null)` so Android `fwmarkd` routes straight out of the physical 5G/Wi-Fi NIC when VPN allows bypass!
     */
    fun openPhysicalUdp4Socket(): DatagramSocket? {
        val vpnCaptured = isVpnActive()
        if (vpnCaptured) {
            val nets = findPhysicalNetworks(preferIpv6 = false)
            for (net in nets) {
                val sock = runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        net.bindSocket(this)
                        bind(null)
                        runCatching { receiveBufferSize = 1024 * 1024 }
                        runCatching { sendBufferSize = 512 * 1024 }
                    }
                }.getOrNull()
                if (sock != null) {
                    lastVpnBypassSucceededFlag.set(true)
                    return sock
                }
            }
            if (nets.isNotEmpty()) lastVpnBypassBlockedFlag.set(true)
        }
        val localIp = findPhysicalLocalIpv4()
        val s = (if (localIp != null) runCatching { DatagramSocket(0, localIp) }.getOrNull() else null)
            ?: runCatching { DatagramSocket(0) }.getOrNull()
        if (s != null) {
            runCatching { s.receiveBufferSize = 1024 * 1024 }
            runCatching { s.sendBufferSize = 512 * 1024 }
        }
        return s
    }

    /**
     * Resolves an IPv4 hostname directly via physical-NIC UDP/53 (`223.5.5.5` / `119.29.29.29`),
     * rejecting Clash/Mihomo TUN Fake-IP (`198.18.0.0/15`) answers!
     */
    fun resolveIpv4Physical(host: String, timeoutMs: Int = 900): InetAddress? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return null
        if (IPV4_REGEX.matches(clean)) {
            return if (isProxyFakeIpv4(clean)) null else runCatching { InetAddress.getByName(clean) }.getOrNull()
        }
        if (clean.equals("localhost", ignoreCase = true)) {
            return runCatching { InetAddress.getByName("127.0.0.1") }.getOrNull()
        }
        // Fast path: if system DNS already returns a real non-Fake-IP IPv4 and app isn't VPN-captured, accept it.
        if (!isVpnActive()) {
            val sys = runCatching {
                InetAddress.getAllByName(clean).firstOrNull { a ->
                    a is Inet4Address && !a.isLoopbackAddress && !isProxyFakeIpv4(a.hostAddress.orEmpty())
                }
            }.getOrNull()
            if (sys != null) return sys
        }
        // Physical UDP/53 RFC 1035 query (immune to Clash Fake-IP DNS hijack!)
        val sock = openPhysicalUdp4Socket()
        if (sock != null) {
            try {
                val txId = ((System.nanoTime() xor clean.hashCode().toLong()) and 0xFFFFL).toInt()
                val query = buildDnsQueryA(txId, clean)
                if (query != null) {
                    sock.soTimeout = timeoutMs.coerceIn(250, 400)
                    for (dnsIp in listOf("223.5.5.5", "119.29.29.29")) {
                        runCatching {
                            sock.send(java.net.DatagramPacket(query, query.size, InetAddress.getByName(dnsIp), 53))
                        }
                    }
                    val buf = ByteArray(1500)
                    val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(250, 400)
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = java.net.DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(pkt)
                        } catch (_: Exception) {
                            break
                        }
                        val ans = parseDnsResponseA(buf, pkt.length, txId)
                        if (ans != null) return ans
                    }
                }
            } finally {
                runCatching { sock.close() }
            }
        }
        // Physical DoH TCP/443 fallback (immune to Clash/Mihomo TUN dns-hijack: any:53!)
        resolveIpv4ViaPhysicalDoH(clean, timeoutMs.coerceIn(1000, 2200))?.let { return it }
        return runCatching {
            InetAddress.getAllByName(clean).firstOrNull { a ->
                a is Inet4Address && !a.isLoopbackAddress && !isProxyFakeIpv4(a.hostAddress.orEmpty())
            }
        }.getOrNull()
    }

    private fun resolveIpv4ViaPhysicalDoH(host: String, timeoutMs: Int): InetAddress? {
        val safeHost = java.net.URLEncoder.encode(host, "UTF-8")
        for (dohIp in listOf("223.5.5.5", "1.12.12.12")) {
            var rawSock: Socket? = null
            var sslSock: javax.net.ssl.SSLSocket? = null
            try {
                rawSock = dialTcpSocket(dohIp, 443, timeoutMs, preferPhysicalBind = true)
                rawSock.soTimeout = timeoutMs
                val sf = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
                sslSock = sf.createSocket(rawSock, dohIp, 443, true) as javax.net.ssl.SSLSocket
                sslSock.soTimeout = timeoutMs
                sslSock.startHandshake()
                val req = "GET /resolve?name=$safeHost&type=1 HTTP/1.1\r\n" +
                    "Host: $dohIp\r\nAccept: application/dns-json\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
                sslSock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
                sslSock.outputStream.flush()
                val respText = sslSock.inputStream.bufferedReader(Charsets.UTF_8).readText()
                val body = respText.substringAfter("\r\n\r\n", "")
                if (body.isBlank()) continue
                val obj = runCatching { org.json.JSONObject(body) }.getOrNull() ?: continue
                val arr = obj.optJSONArray("Answer") ?: continue
                for (i in 0 until arr.length()) {
                    val data = arr.optJSONObject(i)?.optString("data", "")?.trim().orEmpty()
                    if (IPV4_REGEX.matches(data) && !isProxyFakeIpv4(data)) {
                        val addr = runCatching { InetAddress.getByName(data) }.getOrNull()
                        if (addr != null && !addr.isLoopbackAddress) return addr
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sslSock?.close() }
                runCatching { rawSock?.close() }
            }
        }
        return null
    }

    private fun buildDnsQueryA(txId: Int, host: String): ByteArray? {
        val labels = host.trimEnd('.').split('.')
        if (labels.isEmpty()) return null
        val out = java.io.ByteArrayOutputStream(64)
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01); out.write(0x00) // RD=1
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        for (lbl in labels) {
            if (lbl.isEmpty() || lbl.length > 63) return null
            val bytes = lbl.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        out.write(0); out.write(1) // QTYPE=A
        out.write(0); out.write(1) // QCLASS=IN
        return out.toByteArray()
    }

    private fun skipDnsName(pkt: ByteArray, len: Int, start: Int): Int {
        var off = start
        while (off < len) {
            val l = pkt[off].toInt() and 0xFF
            if (l == 0) return off + 1
            if ((l and 0xC0) == 0xC0) return if (off + 2 <= len) off + 2 else -1
            if ((l and 0xC0) != 0) return -1
            off += 1 + l
        }
        return -1
    }

    private fun parseDnsResponseA(pkt: ByteArray, len: Int, expectedTx: Int): InetAddress? {
        if (len < 12) return null
        val tx = ((pkt[0].toInt() and 0xFF) shl 8) or (pkt[1].toInt() and 0xFF)
        if (tx != expectedTx) return null
        val flags = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        if ((flags and 0x8000) == 0 || (flags and 0x000F) != 0) return null
        val qd = ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)
        val an = ((pkt[6].toInt() and 0xFF) shl 8) or (pkt[7].toInt() and 0xFF)
        var off = 12
        repeat(qd) {
            off = skipDnsName(pkt, len, off)
            if (off < 0 || off + 4 > len) return null
            off += 4
        }
        repeat(an) {
            off = skipDnsName(pkt, len, off)
            if (off < 0 || off + 10 > len) return null
            val rrType = ((pkt[off].toInt() and 0xFF) shl 8) or (pkt[off + 1].toInt() and 0xFF)
            val rrClass = ((pkt[off + 2].toInt() and 0xFF) shl 8) or (pkt[off + 3].toInt() and 0xFF)
            val rdLen = ((pkt[off + 8].toInt() and 0xFF) shl 8) or (pkt[off + 9].toInt() and 0xFF)
            off += 10
            if (off + rdLen > len) return null
            if (rrType == 1 && rrClass == 1 && rdLen == 4) {
                val raw = pkt.copyOfRange(off, off + 4)
                val ip = runCatching { InetAddress.getByAddress(raw) }.getOrNull()
                if (ip != null && !ip.isLoopbackAddress && !isProxyFakeIpv4(ip.hostAddress.orEmpty())) {
                    return ip
                }
            }
            off += rdLen
        }
        return null
    }

    private fun findPhysicalNetworks(preferIpv6: Boolean, matchingIp: String = ""): List<android.net.Network> {
        val ctx = appContext ?: return emptyList()
        val cleanMatch = matchingIp.trim().removePrefix("[").removeSuffix("]").substringBefore('%').lowercase()
        return runCatching {
            val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return emptyList()
            val scored = ArrayList<Pair<Int, android.net.Network>>()
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val lp = cm.getLinkProperties(net)
                var hasGlobalV6 = false
                var exactIpMatch = false
                lp?.linkAddresses?.forEach { la ->
                    val a = la.address
                    val host = a.hostAddress.orEmpty().substringBefore('%').lowercase()
                    if (a is Inet6Address && isGlobalUnicastIpv6(host)) hasGlobalV6 = true
                    if (cleanMatch.isNotEmpty() && host == cleanMatch) exactIpMatch = true
                }
                val isWifiOrEth = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                val isCell = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                var score = 0
                if (exactIpMatch) score += 500
                if (preferIpv6 && hasGlobalV6) score += 120
                if (isWifiOrEth) score += 40
                else if (isCell) score += 30
                if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
                scored.add(score to net)
            }
            scored.sortedByDescending { it.first }.map { it.second }
        }.getOrDefault(emptyList())
    }

    /**
     * Binds [socket] directly to an underlying physical Android Network (5G / Wi-Fi) so packets bypass
     * Android VPN TUN (`Clash / v2ray / Shadowrocket`) at the kernel routing layer (`SO_MARK`).
     */
    fun bindDatagramToPhysicalNetwork(
        socket: DatagramSocket,
        preferIpv6: Boolean = false,
        matchingIp: String = ""
    ): Boolean {
        val nets = findPhysicalNetworks(preferIpv6, matchingIp)
        if (nets.isEmpty()) return false
        for (net in nets) {
            val ok = runCatching {
                net.bindSocket(socket)
                true
            }.getOrDefault(false)
            if (ok) {
                lastVpnBypassSucceededFlag.set(true)
                return true
            }
        }
        if (isVpnActive()) {
            lastVpnBypassBlockedFlag.set(true)
        }
        return false
    }

    fun bindTcpToPhysicalNetwork(
        socket: Socket,
        preferIpv6: Boolean = false,
        matchingIp: String = ""
    ): Boolean {
        val nets = findPhysicalNetworks(preferIpv6, matchingIp)
        if (nets.isEmpty()) return false
        for (net in nets) {
            val ok = runCatching {
                net.bindSocket(socket)
                true
            }.getOrDefault(false)
            if (ok) {
                lastVpnBypassSucceededFlag.set(true)
                return true
            }
        }
        if (isVpnActive()) {
            lastVpnBypassBlockedFlag.set(true)
        }
        return false
    }

    /**
     * Opens one IPv6 DatagramSocket per local global unicast IPv6 (up to [maxCount]):
     * - When app is NOT captured by VPN (including when excluded in Clash Access Control!):
     *   binds `DatagramSocket(0, inet6)` directly without calling `net.bindSocket()` across mismatched SIMs!
     * - When app IS captured by VPN: creates UNBOUND `DatagramSocket(null)`, calls `net.bindSocket()` BEFORE
     *   `bind()` ONLY on the exact physical `Network` whose LinkProperties owns that IPv6 address!
     */
    fun openPhysicalUdp6Sockets(
        localV6s: List<String>,
        maxCount: Int = 3
    ): List<Pair<String, DatagramSocket>> {
        val out = ArrayList<Pair<String, DatagramSocket>>(maxCount)
        val seen = HashSet<String>()
        val vpnCaptured = isVpnActive()

        // Always bind each global IPv6 socket to the exact physical Network that owns that IPv6 address
        // (both when VPN is active AND on Dual-SIM 5G phones where SIM 2's IPv6 would otherwise be
        // misrouted out SIM 1's default table and dropped by carrier uRPF!).
        run {
            val ctx = appContext
            val cm = ctx?.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val physNets = findPhysicalNetworks(preferIpv6 = true)
            var anyBindAttempted = false
            var anyBindOk = false
            for (net in physNets) {
                if (out.size >= maxCount) break
                val lp = runCatching { cm?.getLinkProperties(net) }.getOrNull() ?: continue
                val netV6s = lp.linkAddresses.mapNotNull { la ->
                    val a = la.address as? Inet6Address ?: return@mapNotNull null
                    val h = a.hostAddress.orEmpty().substringBefore('%')
                    if (isGlobalUnicastIpv6(h)) h else null
                }
                for (ip6 in netV6s) {
                    if (out.size >= maxCount) break
                    if (!seen.add(ip6.lowercase())) continue
                    anyBindAttempted = true
                    val sock = runCatching {
                        DatagramSocket(null).apply {
                            reuseAddress = true
                            net.bindSocket(this)
                            bind(InetSocketAddress(InetAddress.getByName(ip6), 0))
                            runCatching { receiveBufferSize = 1024 * 1024 }
                            runCatching { sendBufferSize = 512 * 1024 }
                        }
                    }.getOrNull()
                    if (sock != null) {
                        anyBindOk = true
                        if (vpnCaptured) lastVpnBypassSucceededFlag.set(true)
                        out.add(ip6 to sock)
                    }
                }
            }
            if (vpnCaptured && anyBindAttempted && !anyBindOk) {
                lastVpnBypassBlockedFlag.set(true)
            }
            if (out.isNotEmpty()) return out
        }

        // Direct per-IPv6 bind (used when app is not routed through VPN, or as fallback)
        for (raw in localV6s) {
            if (out.size >= maxCount) break
            val clean = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
            if (!isGlobalUnicastIpv6(clean) || !seen.add(clean.lowercase())) continue
            val sock = runCatching {
                val inet = InetAddress.getByName(clean)
                DatagramSocket(0, inet).apply {
                    runCatching { receiveBufferSize = 1024 * 1024 }
                    runCatching { sendBufferSize = 512 * 1024 }
                }
            }.getOrNull()
            if (sock != null) {
                out.add(clean to sock)
            }
        }
        if (out.isEmpty() && localV6s.isNotEmpty()) {
            val fallback = runCatching {
                DatagramSocket(0).apply {
                    runCatching { receiveBufferSize = 1024 * 1024 }
                    runCatching { sendBufferSize = 512 * 1024 }
                }
            }.getOrNull()
            if (fallback != null) {
                out.add(localV6s.first() to fallback)
            }
        }
        return out
    }

    /** Orders local IPv6 candidates so any matching carrier /16 prefix comes first (free bonus when dual-SIM), while keeping all cross-carrier candidates active! */
    fun prioritizeMatchingIpv6s(localV6s: List<String>, peerV6s: List<String>): List<String> {
        if (localV6s.size <= 1 || peerV6s.isEmpty()) return localV6s
        val peerPrefixes = peerV6s.mapNotNull { it.substringBefore(':').lowercase().takeIf { p -> p.length == 4 } }.toSet()
        if (peerPrefixes.isEmpty()) return localV6s
        return localV6s.sortedByDescending { v6 ->
            val p = v6.substringBefore(':').lowercase()
            if (p in peerPrefixes) 1 else 0
        }
    }

    fun rememberDirectIpv6Endpoint(pcKey: String, ip6: String, port: Int) {
        val cleanKey = pcKey.trim()
        val cleanIp = ip6.trim().removePrefix("[").removeSuffix("]")
        if (cleanKey.isEmpty() || !isGlobalUnicastIpv6(cleanIp) || port !in 1..65535) return
        directIpv6Cache[cleanKey] = CachedDirectIpv6(cleanIp, port, System.currentTimeMillis() + DIRECT_V6_CACHE_TTL_MS)
    }

    fun getCachedDirectIpv6(pcKey: String): Pair<String, Int>? {
        val cleanKey = pcKey.trim()
        if (cleanKey.isEmpty()) return null
        val entry = directIpv6Cache[cleanKey] ?: return null
        if (System.currentTimeMillis() >= entry.expiresAtMs) {
            directIpv6Cache.remove(cleanKey)
            return null
        }
        return entry.ip6 to entry.port
    }

    fun clearCachedDirectIpv6(pcKey: String) {
        if (pcKey.isNotBlank()) directIpv6Cache.remove(pcKey.trim())
    }

    fun parseIpv4Octets(ip: String): IntArray? {
        val m = IPV4_REGEX.matchEntire(ip.trim()) ?: return null
        val a = m.groupValues[1].toIntOrNull() ?: return null
        val b = m.groupValues[2].toIntOrNull() ?: return null
        val c = m.groupValues[3].toIntOrNull() ?: return null
        val d = m.groupValues[4].toIntOrNull() ?: return null
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return null
        return intArrayOf(a, b, c, d)
    }

    /** Fake-IP range `198.18.0.0/15` used by local transparent proxy TUN adapters. */
    fun isProxyFakeIpv4(ip: String): Boolean {
        val o = parseIpv4Octets(ip) ?: return false
        return o[0] == 198 && (o[1] == 18 || o[1] == 19)
    }

    /** RFC 6598 `100.64.0.0/10` CGNAT mesh range used by Tailscale / Headscale. */
    fun isCgnatMeshIpv4(ip: String): Boolean {
        val o = parseIpv4Octets(ip) ?: return false
        return o[0] == 100 && (o[1] and 0xC0) == 64
    }

    /** Direct LAN / unicast IPv4 eligible for Tier-1 direct `:21128` connection. */
    fun isDirectLanIpv4(ip: String, allowLoopback: Boolean = false): Boolean {
        val o = parseIpv4Octets(ip) ?: return false
        val a = o[0]
        val b = o[1]
        if (a == 127) return allowLoopback
        if (a !in 1..223) return false
        if (a == 169 && b == 254) return false // APIPA link-local
        if (a == 198 && (b == 18 || b == 19)) return false // proxy fake-IP
        if (a == 100 && (b and 0xC0) == 64) return false // CGNAT mesh (handled in Tier 2)
        return true
    }

    fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val idx = trimmed.lastIndexOf(':')
        return if (idx > 0 && idx < trimmed.length - 1 && trimmed.indexOf(':') == idx) {
            val host = trimmed.substring(0, idx).trim()
            val port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65535) null else host to port
        } else {
            val host = trimmed.removePrefix("[").removeSuffix("]")
            if (host.isEmpty()) null else host to defaultPort
        }
    }

    fun isGlobalUnicastIpv6(raw: String): Boolean {
        val clean = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (!clean.contains(':')) return false
        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
        val bytes = addr.address
        if (bytes.size != 16) return false
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) return false
        // 2000::/3 global unicast only; exclude Teredo (2001:0::/32), doc (2001:db8::/32), 6to4 (2002::/16)
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        if ((b0 and 0xE0) != 0x20) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && b3 == 0xb8) return false
        if (b0 == 0x20 && b1 == 0x02) return false
        return true
    }

    fun isUlaIpv6(raw: String): Boolean {
        val clean = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (!clean.contains(':')) return false
        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
        val bytes = addr.address
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        return (b0 and 0xFE) == 0xFC // fc00::/7
    }

    /** Enumerates active non-virtual Global Unicast IPv6 (`2000::/3`) addresses on this Android device (5G / Wi-Fi). */
    fun findGlobalUnicastIpv6s(): List<String> = runCatching {
        val out = LinkedHashSet<String>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val name = (iface.name ?: "").lowercase()
            val display = (iface.displayName ?: "").lowercase()
            if (EXCLUDED_IFACE_KEYWORDS.any { name.contains(it) || display.contains(it) }) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement() as? Inet6Address ?: continue
                val clean = (a.hostAddress ?: "").substringBefore('%')
                if (isGlobalUnicastIpv6(clean)) out.add(clean)
            }
        }
        out.toList()
    }.getOrDefault(emptyList())

    fun findUlaIpv6s(): List<String> = runCatching {
        val out = LinkedHashSet<String>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val a = addrs.nextElement() as? Inet6Address ?: continue
                val clean = (a.hostAddress ?: "").substringBefore('%')
                if (isUlaIpv6(clean)) out.add(clean)
            }
        }
        out.toList()
    }.getOrDefault(emptyList())

    /**
     * Real end-to-end IPv6 Direct & Two-Way UDP Hole-Punch diagnostic:
     * 1. Checks phone's Global Unicast IPv6 (`2000::/3`) vs intranet ULA (`fd00::`)
     * 2. Probes public IPv6 internet latency (`[2400:3200::1]:53` AliDNS IPv6)
     * 3. Queries signaling server for target PC's live Global IPv6 addresses (`lanIpv6s`)
     * 4. When both ends have Global IPv6, executes a REAL direct IPv6 TCP `:21128` + simultaneous IPv6 UDP hole-punch!
     */
    fun testIpv6DirectPunch(
        signalServer: String,
        deviceCode: String,
        pcName: String = "目标电脑"
    ): Ipv6PunchDiagResult {
        val phoneV6s = findGlobalUnicastIpv6s()
        val phoneUlas = findUlaIpv6s()
        val phoneV6 = phoneV6s.firstOrNull().orEmpty()
        val phoneUla = phoneUlas.firstOrNull().orEmpty()

        // Probe phone public IPv6 internet RTT (AliDNS IPv6 TCP/53)
        val internetMs = if (phoneV6.isNotEmpty()) {
            val t0 = System.nanoTime()
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(InetAddress.getByName("2400:3200::1"), 53), 1500)
                }
                true
            }.getOrDefault(false)
            if (ok) ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1) else -1
        } else -1

        // Query signaling server for PC's live IPv6 addresses & optionally run a real two-way IPv6 UDP punch!
        val sigEp = parseHostPort(signalServer, PangduStreamProtocol.DEFAULT_SIGNAL_PORT)
        if (sigEp == null || deviceCode.isBlank()) {
            return Ipv6PunchDiagResult(
                ready = false,
                phoneIpv6 = phoneV6,
                phoneUlaOnly = phoneUla,
                phoneInternetMs = internetMs,
                pcIpv6 = "",
                punchRttMs = -1,
                method = "缺少信令节点或设备码",
                summary = if (phoneV6.isNotEmpty()) "手机已有公网 IPv6（$phoneV6）" else "手机当前无公网 IPv6",
                tip = "请先配对电脑并确保三地信令节点在线后再测 IPv6 打洞。"
            )
        }

        val udp6Sock = if (phoneV6.isNotEmpty()) runCatching { DatagramSocket(0) }.getOrNull() else null
        val clientV6Cands = if (udp6Sock != null && phoneV6.isNotEmpty()) {
            phoneV6s.map { "[$it]:${udp6Sock.localPort}" }
        } else emptyList()

        try {
            val sigSock = dialTcpSocket(sigEp.first, sigEp.second, 4500, preferPhysicalBind = true)
            sigSock.use { s ->
                s.soTimeout = 4500
                val authToken = cn.pocket.assistant.updates.PortalRelayTicketManager.getTicketBlocking()
                val req = JSONObject()
                    .put("type", "dial_peer")
                    .put("deviceCode", deviceCode.trim())
                    .put("clientName", "IPv6-Punch-Probe")
                    .put("preferRelay", false)
                    .apply { if (authToken.isNotBlank()) put("authToken", authToken) }
                if (clientV6Cands.isNotEmpty()) {
                    req.put("clientPubUdpAddr", clientV6Cands.first())
                    val arr = JSONArray()
                    clientV6Cands.forEach { arr.put(it) }
                    req.put("clientPubUdpAddrs", arr)
                }
                s.getOutputStream().write((req.toString() + "\n").toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()

                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val firstLine = reader.readLine() ?: throw EOFException("信令无响应")
                val resp = JSONObject(firstLine.trim())
                if (!resp.optBoolean("ok", false)) {
                    val msg = resp.optString("message", "$pcName 当前未在线")
                    return Ipv6PunchDiagResult(
                        ready = false,
                        phoneIpv6 = phoneV6,
                        phoneUlaOnly = phoneUla,
                        phoneInternetMs = internetMs,
                        pcIpv6 = "",
                        punchRttMs = -1,
                        method = "电脑离线",
                        summary = msg,
                        tip = "请先在电脑启动胖嘟桌面版后再测 IPv6 直连打洞。"
                    )
                }

                val remotePort = resp.optInt("listenPort", PangduStreamProtocol.DEFAULT_STREAM_PORT)
                    .takeIf { it in 1..65535 } ?: PangduStreamProtocol.DEFAULT_STREAM_PORT
                val sessionId = resp.optString("sessionId", "").trim()
                val pcV6List = ArrayList<String>()
                resp.optJSONArray("lanIpv6s")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i, "").trim()
                        if (isGlobalUnicastIpv6(v)) pcV6List.add(v)
                    }
                }
                val pcV6 = pcV6List.firstOrNull().orEmpty()

                if (phoneV6.isEmpty() && pcV6.isEmpty()) {
                    return Ipv6PunchDiagResult(
                        ready = false,
                        phoneIpv6 = "",
                        phoneUlaOnly = phoneUla,
                        phoneInternetMs = -1,
                        pcIpv6 = "",
                        punchRttMs = -1,
                        method = "双端均无公网 IPv6",
                        summary = "手机与 $pcName 当前均无公网 IPv6（2000::/3）",
                        tip = "手机切 5G 流量、电脑切家里开启 IPv6 的宽带/路由器后，再点一次即可直连打洞。"
                    )
                }
                if (phoneV6.isEmpty()) {
                    return Ipv6PunchDiagResult(
                        ready = false,
                        phoneIpv6 = "",
                        phoneUlaOnly = phoneUla,
                        phoneInternetMs = -1,
                        pcIpv6 = pcV6,
                        punchRttMs = -1,
                        method = "手机侧缺公网 IPv6",
                        summary = "$pcName 已有公网 IPv6，但手机当前仅内网/无 IPv6",
                        tip = "把手机切到 5G/4G 移动网络（三大运营商默认自带公网 IPv6），再点此按键即可免中继直连！"
                    )
                }
                if (pcV6.isEmpty()) {
                    return Ipv6PunchDiagResult(
                        ready = false,
                        phoneIpv6 = phoneV6,
                        phoneUlaOnly = phoneUla,
                        phoneInternetMs = internetMs,
                        pcIpv6 = "",
                        punchRttMs = -1,
                        method = "电脑侧缺公网 IPv6",
                        summary = "手机已有公网 IPv6（外网 ${if (internetMs > 0) "${internetMs}ms" else "已通"}），但 $pcName 当前无公网 IPv6",
                        tip = "电脑当前网络仅分内网地址（如企业网 fd00:/仅 IPv4）。回到支持 IPv6 的宽带或路由器开启 IPv6 后，一键即可免中继直连打洞！"
                    )
                }

                // BOTH ends have Global Unicast IPv6! Test 1: direct TCP :21128 first
                val tcpStart = System.nanoTime()
                val tcpOk = runCatching {
                    dialTcpSocket(pcV6, remotePort, 1000, preferPhysicalBind = false).use { }
                    true
                }.getOrDefault(false)
                if (tcpOk) {
                    val rtt = ((System.nanoTime() - tcpStart) / 1_000_000L).toInt().coerceAtLeast(1)
                    return Ipv6PunchDiagResult(
                        ready = true,
                        phoneIpv6 = phoneV6,
                        phoneUlaOnly = phoneUla,
                        phoneInternetMs = internetMs,
                        pcIpv6 = pcV6,
                        punchRttMs = rtt,
                        method = "IPv6 公网直连（0 中继）",
                        summary = "🎉 IPv6 直连已通！实测延迟 ${rtt}ms（零 NAT、零中继）",
                        tip = "点击下方「60FPS 远控」会自动优先走 IPv6 公网直连！"
                    )
                }

                // Test 2: Simultaneous Two-Way IPv6 UDP Hole-Punch (punches right through home SPI IPv6 firewall!)
                if (udp6Sock != null && sessionId.isNotEmpty()) {
                    val liveV6 = CopyOnWriteArrayList<String>()
                    val sigEnded = AtomicBoolean(false)
                    val punchRunning = AtomicBoolean(true)
                    val rThread = Thread({
                        try {
                            s.soTimeout = 2400
                            while (punchRunning.get()) {
                                val next = reader.readLine() ?: break
                                val msg = runCatching { JSONObject(next.trim()) }.getOrNull() ?: continue
                                if (msg.optString("type") == "punch_info") {
                                    listOf(msg.optString("pubUdpAddr", ""), msg.optString("hostPubUdpAddr", ""))
                                        .filter { it.startsWith("[") }
                                        .forEach { if (!liveV6.contains(it)) liveV6.add(it) }
                                    msg.optJSONArray("pubUdpAddrs")?.let { arr ->
                                        for (i in 0 until arr.length()) {
                                            val v = arr.optString(i, "").trim()
                                            if (v.startsWith("[") && !liveV6.contains(v)) liveV6.add(v)
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            sigEnded.set(true)
                        }
                    }, "Ipv6DiagPunchReader").apply { isDaemon = true; start() }

                    val punchStart = System.nanoTime()
                    val peer = try {
                        UdpPuncher.punch(
                            socket = udp6Sock,
                            sessionId = sessionId,
                            initialCandidates = emptyList(),
                            liveCandidates = liveV6,
                            timeoutMs = 2400,
                            intervalMs = 50,
                            sprayRange = 0, // IPv6 zero NAT: exact port only!
                            noMoreLiveCandidates = sigEnded
                        )
                    } finally {
                        punchRunning.set(false)
                        runCatching { rThread.interrupt() }
                    }

                    if (peer != null) {
                        val rtt = ((System.nanoTime() - punchStart) / 1_000_000L).toInt().coerceAtLeast(1)
                        return Ipv6PunchDiagResult(
                            ready = true,
                            phoneIpv6 = phoneV6,
                            phoneUlaOnly = phoneUla,
                            phoneInternetMs = internetMs,
                            pcIpv6 = pcV6,
                            punchRttMs = rtt,
                            method = "IPv6 双向 UDP 打洞直连（0 中继）",
                            summary = "🎉 IPv6 双向 UDP 打洞穿透成功！（耗时 ${rtt}ms，已穿通 IPv6 防火墙）",
                            tip = "直接点「60FPS 远控」，将自动走 IPv6 UDP 双向打洞直连，完全不绕海外中继！"
                        )
                    }
                }

                return Ipv6PunchDiagResult(
                    ready = false,
                    phoneIpv6 = phoneV6,
                    phoneUlaOnly = phoneUla,
                    phoneInternetMs = internetMs,
                    pcIpv6 = pcV6,
                    punchRttMs = -1,
                    method = "IPv6 被防火墙拦截",
                    summary = "双端均有公网 IPv6，但直连与打洞均超时",
                    tip = "请确认电脑已升级最新桌面版并放行 Windows 防火墙 UDP 端口，或检查电脑光猫是否丢弃入站 IPv6 UDP。"
                )
            }
        } catch (e: Exception) {
            return Ipv6PunchDiagResult(
                ready = false,
                phoneIpv6 = phoneV6,
                phoneUlaOnly = phoneUla,
                phoneInternetMs = internetMs,
                pcIpv6 = "",
                punchRttMs = -1,
                method = "探测异常",
                summary = "无法连接信令节点：${e.message ?: "网络异常"}",
                tip = "手机当前 IPv6：${phoneV6.ifBlank { "无" }}；请检查网络后重试。"
            )
        } finally {
            runCatching { udp6Sock?.close() }
        }
    }

    fun resolveUdpRelayEndpoint(
        explicitRelay: String,
        signalServer: String,
        serverRelayAddr: String,
        serverUdpRelayPort: Int
    ): Pair<String, Int>? {
        val host = parseHostPort(explicitRelay, PangduStreamProtocol.DEFAULT_RELAY_PORT)?.first
            ?: parseHostPort(serverRelayAddr, PangduStreamProtocol.DEFAULT_RELAY_PORT)?.first?.takeIf { it != "0.0.0.0" && it != "::" }
            ?: parseHostPort(signalServer, PangduStreamProtocol.DEFAULT_SIGNAL_PORT)?.first
            ?: return null
        val port = if (serverUdpRelayPort in 1..65535) serverUdpRelayPort else StunClient.DEFAULT_STUN_ALT_PORT
        return host to port
    }

    fun resolveRelayEndpoint(
        explicitRelay: String,
        signalServer: String,
        serverRelayAddr: String,
        serverRelayPort: Int
    ): Pair<String, Int>? {
        parseHostPort(explicitRelay, PangduStreamProtocol.DEFAULT_RELAY_PORT)?.let { return it }
        parseHostPort(serverRelayAddr, PangduStreamProtocol.DEFAULT_RELAY_PORT)?.let { (h, p) ->
            if (h != "0.0.0.0" && h != "::" && p > 0) return h to p
        }
        val sigHost = parseHostPort(signalServer, PangduStreamProtocol.DEFAULT_SIGNAL_PORT)?.first ?: return null
        val port = if (serverRelayPort in 1..65535) serverRelayPort else PangduStreamProtocol.DEFAULT_RELAY_PORT
        return sigHost to port
    }

    fun initialPresetForRoute(route: StreamRoute): QualityPreset = route.defaultInitialPreset()

    /**
     * Enumerates active physical network interfaces (Wi-Fi / Ethernet / Cellular) while excluding
     * virtual proxy TUN interfaces (`clash`, `wintun`, `mihomo`, `198.18.0.0/15`, etc.).
     */
    fun findPhysicalLocalIpv4(): Inet4Address? {
        return runCatching {
            val candidates = mutableListOf<Pair<Int, Inet4Address>>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = (iface.name ?: "").lowercase()
                val display = (iface.displayName ?: "").lowercase()
                if (EXCLUDED_IFACE_KEYWORDS.any { kw -> name.contains(kw) || display.contains(kw) }) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isProxyFakeIpv4(ip) || isCgnatMeshIpv4(ip)) continue
                        val priority = when {
                            name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en") -> 0
                            name.startsWith("ap") || name.startsWith("swlan") -> 1
                            else -> 2
                        }
                        candidates.add(priority to addr)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        }.getOrNull()
    }

    fun dialTcpSocket(
        host: String,
        port: Int,
        timeoutMs: Int,
        preferPhysicalBind: Boolean
    ): Socket {
        val isLoopback = host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true)
        val isMesh = isCgnatMeshIpv4(host)
        val isIpv6Target = host.contains(':')
        val resolvedHost = if (!isLoopback && !isMesh && !isIpv6Target && !IPV4_REGEX.matches(host)) {
            resolveIpv4Physical(host, minOf(950, timeoutMs))?.hostAddress ?: host
        } else {
            host
        }
        if (preferPhysicalBind && !isLoopback && !isMesh) {
            val vpnCaptured = isVpnActive()
            if (vpnCaptured) {
                val netBound = runCatching {
                    Socket().apply {
                        configureStreamSocket(this)
                        bindTcpToPhysicalNetwork(this, preferIpv6 = isIpv6Target)
                        connect(InetSocketAddress(resolvedHost, port), timeoutMs)
                    }
                }.getOrNull()
                if (netBound != null) return netBound
            } else if (!isIpv6Target) {
                val localIp = findPhysicalLocalIpv4()
                if (localIp != null) {
                    val bound = runCatching {
                        Socket().apply {
                            configureStreamSocket(this)
                            bind(InetSocketAddress(localIp, 0))
                            connect(InetSocketAddress(resolvedHost, port), timeoutMs)
                        }
                    }.getOrNull()
                    if (bound != null) return bound
                }
            }
        }
        return Socket().apply {
            configureStreamSocket(this)
            connect(InetSocketAddress(resolvedHost, port), timeoutMs)
        }
    }

    private fun configureStreamSocket(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.receiveBufferSize = 512 * 1024 }
        runCatching { socket.sendBufferSize = 256 * 1024 }
    }
}

/**
 * Full-duplex E2EE PangduStream v1 transport client:
 * - Smart 4-tier connector (`LAN IPv4 :21128` -> `Tailscale/Headscale Mesh 100.64.x.x :21128` ->
 *   `Signaling Server :21126` + discovered LAN/Mesh -> `Blind E2EE Relay :21127`)
 * - Automatic initial quality preset (`balanced` on LAN/Mesh/P2P, `ultra_smooth` on WAN Relay)
 * - Cleartext `HELLO` -> X25519 + HKDF-SHA256 -> E2EE `AUTH`
 * - Concurrent reader loop + bounded coalescing writer queue + 1.5s periodic `PING` telemetry!
 */
class PangduStreamTransport(
    private val listener: PangduStreamListener
) : Closeable {
    private val _state = MutableStateFlow<StreamConnectionState>(StreamConnectionState.Idle)
    val state: StateFlow<StreamConnectionState> = _state.asStateFlow()

    private val _telemetry = MutableStateFlow(StreamTelemetry())
    val telemetry: StateFlow<StreamTelemetry> = _telemetry.asStateFlow()

    private val active = AtomicBoolean(false)
    private val writeQueue = LinkedBlockingQueue<Pds1Frame>(MAX_WRITE_QUEUE)
    private val pendingMouseMoveAbs = AtomicReference<Pds1Frame?>(null)
    private val pendingMouseMoveRelDx = AtomicInteger(0)
    private val pendingMouseMoveRelDy = AtomicInteger(0)
    private val hasPendingMouseRel = AtomicBoolean(false)

    private val windowVideoFrames = AtomicInteger(0)
    private val windowRxBytes = AtomicLong(0L)
    private val lastPingSentUs = AtomicLong(0L)

    // Cross-carrier RTT-sensitive anti-bufferbloat auto-quality state (disabled once user manually picks a preset)
    private val userLockedPreset = AtomicBoolean(false)
    private val consecutiveLowRtt = AtomicInteger(0)
    private val consecutiveHighRtt = AtomicInteger(0)
    private val lastAutoQualityMs = AtomicLong(0L)
    @Volatile
    private var activeSessionRoute: StreamRoute = StreamRoute.RELAY
    @Volatile
    private var activeIsUdpTransport: Boolean = false

    @Volatile
    private var activeConnection: Closeable? = null
    @Volatile
    private var crypto: Pds1CryptoSession? = null
    @Volatile
    private var connectThread: Thread? = null
    @Volatile
    private var readThread: Thread? = null
    @Volatile
    private var writeThread: Thread? = null
    @Volatile
    private var pingThread: Thread? = null

    val isConnected: Boolean
        get() = active.get() && _state.value is StreamConnectionState.Connected

    fun connect(config: StreamConnectConfig) {
        disconnect(reason = "reconnecting", notify = false)
        active.set(true)
        publishState(StreamConnectionState.Connecting("正在探测最佳传输链路…"))
        val t = Thread({ runSession(config) }, "PangduStreamConnect").apply {
            isDaemon = true
            start()
        }
        connectThread = t
    }

    fun disconnect(reason: String = "用户断开连接", notify: Boolean = true) {
        val wasActive = active.getAndSet(false)
        closeResources()
        connectThread?.interrupt()
        readThread?.interrupt()
        writeThread?.interrupt()
        pingThread?.interrupt()
        connectThread = null
        readThread = null
        writeThread = null
        pingThread = null
        writeQueue.clear()
        pendingMouseMoveAbs.set(null)
        hasPendingMouseRel.set(false)
        pendingMouseMoveRelDx.set(0)
        pendingMouseMoveRelDy.set(0)
        if (notify && wasActive) {
            publishState(StreamConnectionState.Disconnected(reason, recoverable = false))
        }
    }

    override fun close() = disconnect(reason = "closed", notify = false)

    // --- Input & Control Senders (non-blocking, safe from UI thread) ---

    fun sendMouseMoveAbs(x: Double, y: Double) {
        if (!isConnected) return
        val frame = Pds1Messages.mouseMoveAbs(x, y)
        val wasEmpty = pendingMouseMoveAbs.getAndSet(frame) == null
        if (wasEmpty) {
            enqueueFrame(COALESCE_MOUSE_ABS_SENTINEL)
        }
    }

    fun sendMouseMoveRel(dx: Int, dy: Int) {
        if (!isConnected || (dx == 0 && dy == 0)) return
        pendingMouseMoveRelDx.addAndGet(dx)
        pendingMouseMoveRelDy.addAndGet(dy)
        if (hasPendingMouseRel.compareAndSet(false, true)) {
            enqueueFrame(COALESCE_MOUSE_REL_SENTINEL)
        }
    }

    fun sendMouseButton(button: String, down: Boolean, x: Double, y: Double) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.mouseButton(button, down, x, y))
    }

    fun sendMouseButtonRelative(button: String, down: Boolean) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.mouseButtonRelative(button, down))
    }

    fun sendMouseWheel(dx: Int, dy: Int) {
        if (!isConnected || (dx == 0 && dy == 0)) return
        enqueueFrame(Pds1Messages.mouseWheel(dx, dy))
    }

    fun sendVirtualKey(
        code: String,
        down: Boolean,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        win: Boolean = false
    ) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.virtualKey(code, down, ctrl, alt, shift, win))
    }

    fun sendVirtualKeyTap(
        code: String,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        win: Boolean = false
    ) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.virtualKey(code, true, ctrl, alt, shift, win))
        enqueueFrame(Pds1Messages.virtualKey(code, false, ctrl, alt, shift, win))
    }

    fun sendUnicodeText(text: String) {
        if (!isConnected || text.isEmpty()) return
        enqueueFrame(Pds1Messages.unicodeText(text))
    }

    fun sendSetQuality(preset: QualityPreset, userInitiated: Boolean = true) {
        if (!isConnected) return
        if (userInitiated) userLockedPreset.set(true)
        _telemetry.update { it.copy(preset = preset) }
        enqueueFrame(Pds1Messages.setQuality(preset))
    }

    fun sendRequestIdr() {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.requestIdr())
    }

    fun sendListMonitors() {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.listMonitors())
    }

    fun sendSelectMonitor(index: Int) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.selectMonitor(index))
    }

    fun sendAudioMute(muted: Boolean) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.audioMute(muted))
    }

    fun sendClipboardGet() {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.clipboardGet())
    }

    fun sendClipboardSet(text: String) {
        if (!isConnected) return
        enqueueFrame(Pds1Messages.clipboardSet(text))
    }

    fun sendPingNow() {
        if (!isConnected) return
        val nowUs = PangduStreamProtocol.monotonicUs()
        lastPingSentUs.set(nowUs)
        enqueueFrame(PongPayload.encodePing(nowUs))
    }

    private fun enqueueFrame(frame: Pds1Frame) {
        if (!active.get()) return
        if (!writeQueue.offer(frame)) {
            // Queue full: drop oldest frame to keep interactive control responsive.
            writeQueue.poll()
            writeQueue.offer(frame)
        }
    }

    // --- Core Connection Lifecycle ---

    private data class DialResult(
        val input: InputStream,
        val output: OutputStream,
        val setTimeout: (Int) -> Unit,
        val closer: Closeable,
        val route: StreamRoute,
        val endpoint: String,
        val isUdpTransport: Boolean = false
    )

    private fun socketDialResult(sock: Socket, route: StreamRoute, endpoint: String): DialResult =
        DialResult(
            input = sock.getInputStream(),
            output = sock.getOutputStream(),
            setTimeout = { ms -> sock.soTimeout = ms },
            closer = sock,
            route = route,
            endpoint = endpoint,
            isUdpTransport = false
        )

    private fun udpDialResult(
        tunnel: Pds1UdpTunnel,
        endpoint: String,
        route: StreamRoute = StreamRoute.P2P_UDP
    ): DialResult =
        DialResult(
            input = tunnel.inputStream,
            output = tunnel.outputStream,
            setTimeout = { ms -> tunnel.setSoTimeout(ms) },
            closer = tunnel,
            route = route,
            endpoint = endpoint,
            isUdpTransport = true
        )

    private fun openPhysicalUdpSocket(signalHost: String): DatagramSocket? {
        val isLoopback = signalHost == "127.0.0.1" || signalHost.equals("localhost", ignoreCase = true)
        return if (isLoopback) {
            runCatching {
                DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
                    runCatching { receiveBufferSize = 1024 * 1024 }
                    runCatching { sendBufferSize = 512 * 1024 }
                }
            }.getOrNull()
        } else {
            StreamNetworkUtils.openPhysicalUdp4Socket()
        }
    }

    private fun runSession(config: StreamConnectConfig) {
        var dialed: DialResult? = null
        var sessionCrypto: Pds1CryptoSession? = null
        try {
            dialed = dialBestRoute(config)
            if (!active.get()) {
                runCatching { dialed.closer.close() }
                return
            }
            activeConnection = dialed.closer
            userLockedPreset.set(false)
            consecutiveLowRtt.set(0)
            consecutiveHighRtt.set(0)
            lastAutoQualityMs.set(System.currentTimeMillis())
            activeIsUdpTransport = dialed.isUdpTransport

            // Cross-carrier anti-bufferbloat startup: UDP6 starts at ECO (1.5Mbps) and ramps smoothly to 60FPS BALANCED
            // within ~3s once real RTT < 95ms is verified, preventing 5G/cross-ISP UDP QoS queue blowups!
            // Direct TCP6 (:21128) is immune to cross-carrier UDP QoS so it starts straight at BALANCED 60FPS.
            val initialPreset = if (dialed.route == StreamRoute.P2P_V6 && dialed.isUdpTransport) {
                QualityPreset.ECO
            } else {
                StreamNetworkUtils.initialPresetForRoute(dialed.route)
            }
            publishState(StreamConnectionState.Connecting("${dialed.route.displayLabel}已连通，正在 X25519 端到端加密认证…"))

            val rawInput = BufferedInputStream(dialed.input, 65536)
            val rawOutput = BufferedOutputStream(dialed.output, 32768)
            dialed.setTimeout(config.connectTimeoutMs)

            // 1. Client -> Host cleartext HELLO (0x01)
            val keyPair = Pds1CryptoSession.generateKeyPair()
            val clientHello = ClientHelloMessage(
                version = PangduStreamProtocol.PROTOCOL_VERSION,
                clientPubBase64 = keyPair.publicKeyBase64,
                clientName = config.clientName.ifBlank { "Android-Phone" },
                wantAudio = config.wantAudio,
                initialPreset = initialPreset.id
            )
            Pds1FrameCodec.writeFrame(rawOutput, clientHello.toFrame())

            // 2. Host -> Client cleartext HELLO (0x01)
            val hostHelloFrame = Pds1FrameCodec.readFrame(rawInput)
                ?: throw EOFException("主机在握手阶段断开连接")
            if (hostHelloFrame.type != PangduStreamProtocol.FRAME_HELLO) {
                throw IOException("握手帧类型异常: 0x%02X".format(hostHelloFrame.type))
            }
            val hostHello = HostHelloMessage.parse(hostHelloFrame.payload)

            // 3. Shared key derivation & E2EE session activation
            sessionCrypto = Pds1CryptoSession.createClient(
                clientKeyPair = keyPair,
                hostPubRaw = hostHello.hostPubRaw,
                challenge = hostHello.challenge
            )
            crypto = sessionCrypto

            // 4. Client -> Host encrypted AUTH (0x02)
            val effectiveDeviceCode = hostHello.deviceCode.ifBlank { config.deviceCode }
            val proof = Pds1CryptoSession.computeAuthProof(
                accessPassword = config.password,
                challenge = hostHello.challenge,
                deviceCode = effectiveDeviceCode
            )
            val authOuter = sessionCrypto.encryptFrame(Pds1Messages.authPasswordFrame(proof))
            Pds1FrameCodec.writeFrame(rawOutput, authOuter)

            // 5. Host -> Client encrypted AUTH response (0x02)
            val authRespRaw = Pds1FrameCodec.readRawFrame(rawInput)
                ?: throw EOFException("主机在认证阶段断开连接")
            val authRespInner = sessionCrypto.decryptRawFrame(authRespRaw)
            if (authRespInner.type != PangduStreamProtocol.FRAME_AUTH) {
                throw IOException("认证响应帧类型异常: 0x%02X".format(authRespInner.type))
            }
            val authResp = AuthResponseMessage.parse(authRespInner.payload)
            if (!authResp.ok) {
                val code = authResp.code.ifBlank { "auth_failed" }
                val msg = authResp.message.ifBlank { "连接密码不正确或被主机拒绝" }
                throw StreamAuthException(code, msg)
            }

            // Clear handshake deadline for steady-state streaming
            dialed.setTimeout(0)

            val finalRoute = when {
                dialed.route == StreamRoute.P2P_V6 &&
                    (authResp.route.isBlank() || authResp.route.equals("p2p", ignoreCase = true)) ->
                    StreamRoute.P2P_V6
                dialed.route == StreamRoute.P2P_UDP &&
                    (authResp.route.isBlank() || authResp.route.equals("p2p", ignoreCase = true)) ->
                    StreamRoute.P2P_UDP
                authResp.route.isNotBlank() -> StreamRoute.fromWire(authResp.route)
                else -> dialed.route
            }
            activeSessionRoute = finalRoute
            val initialActiveMonitor = hostHello.monitors.firstOrNull { it.primary }?.index
                ?: hostHello.monitors.firstOrNull()?.index ?: 0

            _telemetry.value = StreamTelemetry(
                route = finalRoute,
                endpoint = dialed.endpoint,
                rttMs = -1,
                receiveFps = 0,
                hostFps = authResp.fps.toDouble(),
                receiveMbps = 0.0,
                hostBitrateKbps = initialPreset.targetBitrateKbps,
                videoWidth = authResp.width,
                videoHeight = authResp.height,
                encoder = "",
                preset = initialPreset,
                activeMonitorIndex = initialActiveMonitor,
                monitors = hostHello.monitors
            )

            publishState(
                StreamConnectionState.Connected(
                    route = finalRoute,
                    endpoint = dialed.endpoint,
                    hostName = hostHello.hostName,
                    deviceCode = effectiveDeviceCode,
                    initialPreset = initialPreset,
                    width = authResp.width,
                    height = authResp.height,
                    fps = authResp.fps,
                    monitors = hostHello.monitors
                )
            )

            // Launch concurrent writer, reader, and 1.5s periodic PING / throughput loop
            val writer = Thread({ writeLoop(rawOutput, sessionCrypto) }, "PangduStreamWriter").apply {
                isDaemon = true
                start()
            }
            val pinger = Thread({ pingAndStatsLoop(config.pingIntervalMs) }, "PangduStreamPing").apply {
                isDaemon = true
                start()
            }
            val reader = Thread({ readLoop(rawInput, sessionCrypto) }, "PangduStreamReader").apply {
                isDaemon = true
                start()
            }
            writeThread = writer
            pingThread = pinger
            readThread = reader

            // Trigger an immediate initial PING for instant RTT display
            sendPingNow()
        } catch (e: StreamAuthException) {
            active.set(false)
            closeResources()
            publishState(StreamConnectionState.AuthFailed(e.code, e.message ?: "连接密码不正确"))
        } catch (e: Exception) {
            if (active.getAndSet(false)) {
                closeResources()
                publishState(
                    StreamConnectionState.Disconnected(
                        reason = e.message ?: "连接失败，请检查网络或主机状态",
                        recoverable = true
                    )
                )
            } else {
                runCatching { dialed?.closer?.close() }
                runCatching { sessionCrypto?.close() }
            }
        }
    }

    /**
     * 4-Tier Smart Route Dialer:
     * 1. LAN IPv4 direct (`:21128`)
     * 2. Tailscale/Headscale Mesh `100.64.0.0/10` direct (`:21128`)
     * 3. Signaling Server (`:21126`) -> discovered LAN / Mesh endpoints -> Direct UDP P2P Hole Punch (`PDU1`)
     * 4. Blind E2EE Relay (`:21127`) paired via signaling `relayToken`.
     */
    private fun dialBestRoute(config: StreamConnectConfig): DialResult {
        val port = if (config.streamPort in 1..65535) config.streamPort else PangduStreamProtocol.DEFAULT_STREAM_PORT
        var lastError: Exception? = null

        if (!config.forceRelay) {
            // Tier 0a: Instant 0ms takeover of a verified Direct TCP6 (:21128) endpoint (immune to UDP QoS, 0 signaling!)
            val warmTcp6 = WarmPunchPool.takeWarmTcp6Endpoint(config.warmKey, config.deviceCode)
                ?: StreamNetworkUtils.getCachedDirectIpv6(config.warmKey.ifBlank { config.deviceCode })
            if (warmTcp6 != null) {
                publishState(StreamConnectionState.Connecting("命中 IPv6 TCP 直连缓存，正在 0 信令秒连…"))
                val sock = runCatching {
                    StreamNetworkUtils.dialTcpSocket(warmTcp6.first, warmTcp6.second, 1100, preferPhysicalBind = true)
                }.getOrNull()
                if (sock != null) {
                    return socketDialResult(sock, StreamRoute.P2P_V6, "[${warmTcp6.first}]:${warmTcp6.second}")
                } else {
                    StreamNetworkUtils.clearCachedDirectIpv6(config.warmKey.ifBlank { config.deviceCode })
                }
            }

            // Tier 0b: Instant 0ms takeover of an already-punched, keepalive-warm IPv6/IPv4 UDP hole!
            val warm = WarmPunchPool.takeWarmTunnel(config.warmKey, config.deviceCode)
            if (warm != null && warm.tunnel.isAlive) {
                publishState(StreamConnectionState.Connecting("命中预打洞热通道（${warm.route.displayLabel}），正在 0 等待直连…"))
                return udpDialResult(warm.tunnel, warm.endpoint, warm.route)
            }

            // Tier 1: Direct LAN IPv4
            val lanIp = config.targetLanIp.trim()
            if (!config.skipLanProbe && StreamNetworkUtils.isDirectLanIpv4(lanIp, config.allowLoopback)) {
                publishState(StreamConnectionState.Connecting("正在探测局域网直连 $lanIp:$port…"))
                val sock = runCatching {
                    StreamNetworkUtils.dialTcpSocket(lanIp, port, config.lanTimeoutMs, preferPhysicalBind = true)
                }.onFailure { lastError = it as? Exception }.getOrNull()
                if (sock != null) {
                    return socketDialResult(sock, StreamRoute.LAN, "$lanIp:$port")
                }
            }

            // Tier 2: Tailscale / Headscale Mesh 100.64.0.0/10 direct
            val meshIp = config.targetMeshIp.trim()
            if (!config.skipLanProbe && StreamNetworkUtils.isCgnatMeshIpv4(meshIp) && meshIp != lanIp) {
                publishState(StreamConnectionState.Connecting("正在探测 Mesh 虚拟内网直连 $meshIp:$port…"))
                val sock = runCatching {
                    StreamNetworkUtils.dialTcpSocket(meshIp, port, config.meshTimeoutMs, preferPhysicalBind = false)
                }.onFailure { lastError = it as? Exception }.getOrNull()
                if (sock != null) {
                    return socketDialResult(sock, StreamRoute.MESH, "$meshIp:$port")
                }
            }
        }

        // Tier 3 & 4: Signaling Server (:21126) -> LAN/Mesh -> Direct UDP P2P -> Blind E2EE Relay (:21127)
        // Multi-node fallthrough: if the preferred signaling server reports host_offline (e.g. phone is
        // on Malaysia 109ms while PC registered on Singapore Official), seamlessly try the remaining
        // authorized signaling servers in priority order before giving up.
        val rawSignals = LinkedHashSet<String>()
        if (config.signalServer.isNotBlank()) rawSignals.add(config.signalServer.trim())
        config.fallbackSignalServers.forEach { s ->
            val t = s.trim()
            if (t.isNotBlank()) rawSignals.add(t)
        }
        if (rawSignals.isEmpty() && config.deviceCode.isNotBlank()) {
            val authSig = cn.pocket.assistant.updates.PortalRelayTicketManager.resolveAuthorizedSignalServerBlocking()
            if (authSig.isNotBlank()) rawSignals.add(authSig)
        }
        val sigEndpoints = rawSignals.mapNotNull {
            StreamNetworkUtils.parseHostPort(it, PangduStreamProtocol.DEFAULT_SIGNAL_PORT)
        }.distinct()
        if (sigEndpoints.isNotEmpty() && config.deviceCode.isNotBlank()) {
            var lastSigError: Exception? = null
            for ((idx, sigEp) in sigEndpoints.withIndex()) {
                try {
                    if (idx > 0) {
                        publishState(StreamConnectionState.Connecting("首选节点未找到主机，正在切换备用信令节点 (${idx + 1}/${sigEndpoints.size})…"))
                    }
                    return dialViaSignalingAndRelay(config, sigEp.first, sigEp.second)
                } catch (e: StreamSignalException) {
                    lastSigError = e
                    val retryable = e.code.equals("host_offline", ignoreCase = true) ||
                        e.code.equals("signal_error", ignoreCase = true) ||
                        idx < sigEndpoints.lastIndex
                    if (!retryable || idx >= sigEndpoints.lastIndex) throw e
                } catch (e: Exception) {
                    lastSigError = e
                    if (idx >= sigEndpoints.lastIndex) throw e
                }
            }
            if (lastSigError != null) throw lastSigError
        }

        throw lastError ?: IOException("未找到可用的直连 IP 或信令中继服务器，请检查目标地址")
    }

    private fun dialViaSignalingAndRelay(
        config: StreamConnectConfig,
        signalHost: String,
        signalPort: Int
    ): DialResult {
        var udpSock: DatagramSocket? = null
        var udp6Socks: List<Pair<String, DatagramSocket>> = emptyList()
        var clientPubUdpAddrs: List<String> = emptyList()
        if (!config.forceRelay) {
            publishState(StreamConnectionState.Connecting("正在绕过代理探测公网 IPv6 / IPv4 映射…"))
            udpSock = openPhysicalUdpSocket(signalHost)
            val v4Cands = if (udpSock != null) {
                val stunServers = StunClient.defaultStunServers(signalHost, signalPort)
                runCatching {
                    StunClient.probeMulti(udpSock, stunServers, timeoutMs = 850)
                }.getOrDefault(emptyList())
            } else emptyList()
            val phoneV6s = StreamNetworkUtils.findGlobalUnicastIpv6s()
            val v6Cands = if (phoneV6s.isNotEmpty()) {
                udp6Socks = StreamNetworkUtils.openPhysicalUdp6Sockets(phoneV6s, maxCount = 3)
                udp6Socks.map { (ip6, s6) -> "[$ip6]:${s6.localPort}" }
            } else emptyList()
            clientPubUdpAddrs = v6Cands + v4Cands
        }

        publishState(StreamConnectionState.Connecting("正在连接加密信令节点…"))
        val sigSocket = try {
            StreamNetworkUtils.dialTcpSocket(
                host = signalHost,
                port = signalPort,
                timeoutMs = config.connectTimeoutMs,
                preferPhysicalBind = true
            )
        } catch (e: Exception) {
            runCatching { udpSock?.close() }
            udp6Socks.forEach { runCatching { it.second.close() } }
            throw e
        }

        var transferUdpOwnership = false
        var transferredUdp6Sock: DatagramSocket? = null
        val respJson: JSONObject
        val discoveredHostUdpTargets = ArrayList<String>()
        var discoveredSessionId = ""
        try {
            sigSocket.soTimeout = config.connectTimeoutMs
            val authToken = cn.pocket.assistant.updates.PortalRelayTicketManager.getTicketBlocking()
            val req = JSONObject()
                .put("type", "dial_peer")
                .put("deviceCode", config.deviceCode.trim())
                .put("clientName", config.clientName.ifBlank { "Android-Phone" })
                .put("preferRelay", config.forceRelay)
                .apply { if (authToken.isNotBlank()) put("authToken", authToken) }
            if (clientPubUdpAddrs.isNotEmpty()) {
                req.put("clientPubUdpAddr", clientPubUdpAddrs.first())
                val arr = JSONArray()
                clientPubUdpAddrs.forEach { arr.put(it) }
                req.put("clientPubUdpAddrs", arr)
            }
            val out = sigSocket.getOutputStream()
            out.write((req.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()

            val sigReader = BufferedReader(InputStreamReader(sigSocket.getInputStream(), Charsets.UTF_8))
            val line = sigReader.readLine() ?: throw EOFException("信令服务器未返回响应")
            respJson = JSONObject(line.trim())

            if (!respJson.optBoolean("ok", false)) {
                val code = respJson.optString("code", "signal_error")
                val message = respJson.optString("message", "目标电脑当前不在线或信令拒绝")
                throw StreamSignalException(code, message)
            }

            val remoteListenPort = respJson.optInt("listenPort", PangduStreamProtocol.DEFAULT_STREAM_PORT)
                .takeIf { it in 1..65535 } ?: PangduStreamProtocol.DEFAULT_STREAM_PORT
            discoveredSessionId = respJson.optString("sessionId", "").trim()

            if (!config.forceRelay) {
                // Tier 1: Signaling-discovered LAN IPv4
                val lanArr = respJson.optJSONArray("lanIps")
                if (lanArr != null) {
                    for (i in 0 until lanArr.length()) {
                        val candidateIp = lanArr.optString(i, "").trim()
                        if (StreamNetworkUtils.isDirectLanIpv4(candidateIp, config.allowLoopback)) {
                            val directSock = runCatching {
                                StreamNetworkUtils.dialTcpSocket(
                                    candidateIp, remoteListenPort, config.lanTimeoutMs, preferPhysicalBind = true
                                )
                            }.getOrNull()
                            if (directSock != null) {
                                return socketDialResult(directSock, StreamRoute.LAN, "$candidateIp:$remoteListenPort")
                            }
                        }
                    }
                }
                // Tier 2: Signaling-discovered Mesh IP
                val discoveredMesh = respJson.optString("meshIp", "").trim()
                if (StreamNetworkUtils.isCgnatMeshIpv4(discoveredMesh)) {
                    val meshSock = runCatching {
                        StreamNetworkUtils.dialTcpSocket(
                            discoveredMesh, remoteListenPort, config.meshTimeoutMs, preferPhysicalBind = false
                        )
                    }.getOrNull()
                    if (meshSock != null) {
                        return socketDialResult(meshSock, StreamRoute.MESH, "$discoveredMesh:$remoteListenPort")
                    }
                }
                // Tier 2.5: Global Unicast IPv6 Direct TCP (:21128, bypassing phone VPN + immune to cross-carrier UDP QoS!)
                val ipv6Arr = respJson.optJSONArray("lanIpv6s")
                if (ipv6Arr != null && ipv6Arr.length() > 0) {
                    publishState(StreamConnectionState.Connecting("正在尝试 IPv6 TCP 直连（免跨网 UDP 限速）…"))
                    for (i in 0 until ipv6Arr.length()) {
                        val ip6 = ipv6Arr.optString(i, "").trim()
                        if (StreamNetworkUtils.isGlobalUnicastIpv6(ip6)) {
                            val v6Sock = runCatching {
                                StreamNetworkUtils.dialTcpSocket(ip6, remoteListenPort, 1200, preferPhysicalBind = true)
                            }.getOrNull()
                            if (v6Sock != null) {
                                StreamNetworkUtils.rememberDirectIpv6Endpoint(
                                    config.warmKey.ifBlank { config.deviceCode }, ip6, remoteListenPort
                                )
                                return socketDialResult(v6Sock, StreamRoute.P2P_V6, "[$ip6]:$remoteListenPort")
                            }
                        }
                    }
                }

                // Tier 3: Concurrent Multi-IPv6 + 48-Socket IPv4 Direct UDP P2P Hole Punch Race
                val activeUdp = udpSock
                if ((activeUdp != null || udp6Socks.isNotEmpty()) && discoveredSessionId.isNotEmpty() && active.get()) {
                    val liveV4Targets = CopyOnWriteArrayList<String>()
                    val liveV6Targets = CopyOnWriteArrayList<String>()
                    fun addTarget(addr: String) {
                        val cleaned = addr.trim()
                        if (cleaned.isEmpty()) return
                        if (cleaned.startsWith("[")) {
                            if (!liveV6Targets.contains(cleaned)) liveV6Targets.add(cleaned)
                        } else {
                            if (!liveV4Targets.contains(cleaned)) liveV4Targets.add(cleaned)
                        }
                    }
                    addTarget(respJson.optString("hostPubUdpAddr", ""))
                    respJson.optJSONArray("hostPubUdpAddrs")?.let { arr ->
                        for (i in 0 until arr.length()) addTarget(arr.optString(i, ""))
                    }

                    publishState(
                        StreamConnectionState.Connecting(
                            if (udp6Socks.isNotEmpty()) "正在并发多路 IPv6 / IPv4 双向 UDP 直连打洞…"
                            else "正在尝试 UDP P2P 直连打洞…"
                        )
                    )
                    val punchRunning = AtomicBoolean(true)
                    val sigEnded = AtomicBoolean(false)
                    val punchReader = Thread({
                        try {
                            sigSocket.soTimeout = 3600
                            while (punchRunning.get() && active.get()) {
                                val nextLine = sigReader.readLine() ?: break
                                val trimmed = nextLine.trim()
                                if (trimmed.isEmpty()) continue
                                val msg = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                                if (msg.optString("type") == "punch_info") {
                                    addTarget(msg.optString("pubUdpAddr", ""))
                                    msg.optJSONArray("pubUdpAddrs")?.let { arr ->
                                        for (i in 0 until arr.length()) addTarget(arr.optString(i, ""))
                                    }
                                    addTarget(msg.optString("hostPubUdpAddr", ""))
                                    msg.optJSONArray("hostPubUdpAddrs")?.let { arr ->
                                        for (i in 0 until arr.length()) addTarget(arr.optString(i, ""))
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Timeout or socket closed when punch ends.
                        } finally {
                            sigEnded.set(true)
                        }
                    }, "PangduPunchInfoReader").apply {
                        isDaemon = true
                        start()
                    }

                    val cancelled = AtomicBoolean(false)
                    val winner = AtomicReference<Triple<DatagramSocket, InetSocketAddress, StreamRoute>?>(null)
                    val doneLatch = java.util.concurrent.CountDownLatch(
                        udp6Socks.size + (if (activeUdp != null) 1 else 0)
                    )

                    val v6Threads = udp6Socks.mapIndexed { idx, (_, s6) ->
                        Thread({
                            try {
                                val peer = UdpPuncher.punch(
                                    socket = s6,
                                    sessionId = discoveredSessionId,
                                    initialCandidates = liveV6Targets.toList(),
                                    liveCandidates = liveV6Targets,
                                    timeoutMs = 3800,
                                    intervalMs = 50,
                                    sprayRange = 0, // IPv6 zero NAT: punch exact ports
                                    noMoreLiveCandidates = sigEnded,
                                    cancelled = cancelled
                                )
                                if (peer != null && winner.compareAndSet(null, Triple(s6, peer, StreamRoute.P2P_V6))) {
                                    cancelled.set(true)
                                }
                            } finally {
                                doneLatch.countDown()
                            }
                        }, "PangduPunchV6-$idx").apply { isDaemon = true; start() }
                    }

                    val v4Thread = if (activeUdp != null) {
                        Thread({
                            try {
                                val isLoopbackSig = signalHost == "127.0.0.1" || signalHost == "::1" || signalHost.equals("localhost", ignoreCase = true)
                                val auxFactory: () -> DatagramSocket? = if (isLoopbackSig) {
                                    { openPhysicalUdpSocket(signalHost) }
                                } else {
                                    StreamNetworkUtils.newPhysicalUdp4BatchFactory()
                                }
                                val hit = UdpPuncher.punchMulti(
                                    primarySocket = activeUdp,
                                    sessionId = discoveredSessionId,
                                    role = "client",
                                    initialCandidates = liveV4Targets.toList(),
                                    liveCandidates = liveV4Targets,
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
                                    if (winner.compareAndSet(null, Triple(hit.socket, hit.peer, StreamRoute.P2P_UDP))) {
                                        cancelled.set(true)
                                    } else if (hit.socket !== activeUdp) {
                                        runCatching { hit.socket.close() }
                                    }
                                }
                            } finally {
                                doneLatch.countDown()
                            }
                        }, "PangduPunchV4").apply { isDaemon = true; start() }
                    } else null

                    try {
                        doneLatch.await(4700L, TimeUnit.MILLISECONDS)
                    } finally {
                        cancelled.set(true)
                        punchRunning.set(false)
                        runCatching { sigSocket.close() }
                        runCatching { punchReader.interrupt() }
                        v6Threads.forEach { runCatching { it.join(150) } }
                        runCatching { v4Thread?.join(150) }
                    }

                    discoveredHostUdpTargets.addAll(liveV4Targets)
                    val won = winner.get()
                    if (won != null) {
                        val (winSock, peer, winRoute) = won
                        val tunnel = Pds1UdpTunnel(winSock, peer)
                        if (winRoute == StreamRoute.P2P_V6) transferredUdp6Sock = winSock
                        else if (winSock === activeUdp) transferUdpOwnership = true
                        // Note: if an auxiliary IPv4 socket won, activeUdp was already closed by punchMulti!
                        val ep = if (winRoute == StreamRoute.P2P_V6) "[${peer.address.hostAddress ?: peer.hostString}]:${peer.port}"
                        else "${peer.hostString}:${peer.port}"
                        return udpDialResult(tunnel, ep, winRoute)
                    }
                }
            }

            // Tier 4: Stateless PDUR UDP Blind Relay (:21129) with XOR-FEC + seamless background P2P hot-upgrade!
            val relayTokenEarly = respJson.optString("relayToken", "").trim()
            val udpRelayPort = respJson.optInt("udpRelayPort", 0)
            if (relayTokenEarly.length >= 32 && udpRelayPort in 1..65535 && active.get()) {
                val udpRelayTarget = StreamNetworkUtils.resolveUdpRelayEndpoint(
                    explicitRelay = config.relayServer,
                    signalServer = "$signalHost:$signalPort",
                    serverRelayAddr = respJson.optString("relayAddr", ""),
                    serverUdpRelayPort = udpRelayPort
                )
                if (udpRelayTarget != null) {
                    val relaySock = udpSock ?: openPhysicalUdpSocket(udpRelayTarget.first)
                    if (relaySock != null) {
                        publishState(StreamConnectionState.Connecting("正在建立 UDP 高速盲中继通道…"))
                        val relayIsa = runCatching {
                            InetSocketAddress(InetAddress.getByName(udpRelayTarget.first), udpRelayTarget.second)
                        }.getOrNull()
                        if (relayIsa != null) {
                            val tunnel = PdurRelayCodec.dialRelay(
                                socket = relaySock,
                                relayAddr = relayIsa,
                                hexToken = relayTokenEarly,
                                role = PdurRelayCodec.ROLE_CLIENT,
                                waitTimeoutMs = 3500,
                                upgradeSessionId = if (config.forceRelay) "" else discoveredSessionId,
                                upgradePeers = if (config.forceRelay) emptyList() else discoveredHostUdpTargets,
                                onRouteUpgraded = { directPeer ->
                                    val ep = "${directPeer.address.hostAddress ?: directPeer.hostString}:${directPeer.port}"
                                    _telemetry.update { it.copy(route = StreamRoute.P2P_UDP, endpoint = ep) }
                                }
                            )
                            if (tunnel != null) {
                                if (relaySock === udpSock) transferUdpOwnership = true
                                return udpDialResult(tunnel, "官方加密中继", StreamRoute.RELAY_UDP)
                            }
                        }
                        if (relaySock !== udpSock) runCatching { relaySock.close() }
                    }
                }
            }
        } finally {
            runCatching { sigSocket.close() }
            if (!transferUdpOwnership) {
                runCatching { udpSock?.close() }
            }
            udp6Socks.forEach { (_, s6) ->
                if (s6 !== transferredUdp6Sock) runCatching { s6.close() }
            }
        }

        // Tier 5: Last-resort TCP Blind E2EE Relay (:21127) when outbound UDP is blocked by firewall.
        val relayToken = respJson.optString("relayToken", "").trim()
        if (relayToken.isEmpty()) {
            throw StreamSignalException("no_relay_token", "信令服务器未下发中继配对令牌")
        }
        val relayTarget = StreamNetworkUtils.resolveRelayEndpoint(
            explicitRelay = config.relayServer,
            signalServer = "$signalHost:$signalPort",
            serverRelayAddr = respJson.optString("relayAddr", ""),
            serverRelayPort = respJson.optInt("relayPort", PangduStreamProtocol.DEFAULT_RELAY_PORT)
        ) ?: throw StreamSignalException("no_relay_addr", "无法解析中继服务器地址")

        publishState(StreamConnectionState.Connecting("正在通过官方加密中继建立通道…"))
        val relaySocket = StreamNetworkUtils.dialTcpSocket(
            host = relayTarget.first,
            port = relayTarget.second,
            timeoutMs = config.connectTimeoutMs,
            preferPhysicalBind = true
        )
        try {
            val relayHelloLine = (JSONObject().put("token", relayToken).toString() + "\n").toByteArray(Charsets.UTF_8)
            val out = relaySocket.getOutputStream()
            out.write(relayHelloLine)
            out.flush()
            return socketDialResult(relaySocket, StreamRoute.RELAY, "官方加密中继")
        } catch (e: Exception) {
            runCatching { relaySocket.close() }
            throw e
        }
    }

    private fun readLoop(input: BufferedInputStream, sessionCrypto: Pds1CryptoSession) {
        try {
            while (active.get()) {
                val raw = Pds1FrameCodec.readRawFrame(input) ?: break
                windowRxBytes.addAndGet((PangduStreamProtocol.HEADER_SIZE + raw.frame.payload.size).toLong())
                val inner = sessionCrypto.decryptRawFrame(raw)
                when (inner.type) {
                    PangduStreamProtocol.FRAME_VIDEO_H264 -> {
                        windowVideoFrames.incrementAndGet()
                        listener.onVideoFrame(inner.payload, inner.timestampUs, inner.isKeyframe)
                    }
                    PangduStreamProtocol.FRAME_AUDIO_ADPCM -> {
                        listener.onAudioPacket(inner.payload, inner.timestampUs)
                    }
                    PangduStreamProtocol.FRAME_CONTROL_EVENT -> {
                        val ev = runCatching { StreamControlEvent.parse(inner.payload) }.getOrNull() ?: continue
                        handleControlEventTelemetry(ev)
                        listener.onControlEvent(ev)
                    }
                    PangduStreamProtocol.FRAME_PONG -> {
                        val pong = runCatching { PongPayload.decodePong(inner.payload) }.getOrNull() ?: continue
                        val nowUs = PangduStreamProtocol.monotonicUs()
                        val rtt = ((nowUs - pong.sendTimeUs) / 1_000L).toInt().coerceIn(0, 60_000)
                        _telemetry.update { cur ->
                            cur.copy(
                                rttMs = rtt,
                                hostFps = pong.hostFps,
                                hostBitrateKbps = pong.hostBitrateKbps
                            )
                        }
                        maybeAdaptQualityForCrossCarrierRtt(rtt)
                    }
                    PangduStreamProtocol.FRAME_PING -> {
                        val sendTs = runCatching { PongPayload.decodePing(inner.payload) }.getOrNull() ?: continue
                        val currentFpsX10 = (_telemetry.value.receiveFps * 10).coerceAtLeast(0)
                        val currentKbps = (_telemetry.value.receiveMbps * 1000.0).toInt().coerceAtLeast(0)
                        enqueueFrame(PongPayload.encodePong(sendTs, currentFpsX10, currentKbps))
                    }
                }
            }
            if (active.getAndSet(false)) {
                closeResources()
                publishState(StreamConnectionState.Disconnected("远端主机已关闭连接", recoverable = true))
            }
        } catch (e: Exception) {
            if (active.getAndSet(false)) {
                closeResources()
                publishState(
                    StreamConnectionState.Disconnected(
                        reason = e.message ?: "网络传输中断",
                        recoverable = true
                    )
                )
            }
        }
    }

    private fun writeLoop(output: BufferedOutputStream, sessionCrypto: Pds1CryptoSession) {
        try {
            while (active.get()) {
                val queued = writeQueue.poll(500L, TimeUnit.MILLISECONDS) ?: continue
                val frameToSend = when {
                    queued === COALESCE_MOUSE_ABS_SENTINEL -> pendingMouseMoveAbs.getAndSet(null) ?: continue
                    queued === COALESCE_MOUSE_REL_SENTINEL -> {
                        hasPendingMouseRel.set(false)
                        val dx = pendingMouseMoveRelDx.getAndSet(0)
                        val dy = pendingMouseMoveRelDy.getAndSet(0)
                        if (dx == 0 && dy == 0) continue
                        Pds1Messages.mouseMoveRel(dx, dy)
                    }
                    else -> queued
                }
                val outer = sessionCrypto.encryptFrame(frameToSend)
                Pds1FrameCodec.writeFrame(output, outer, flush = true)
            }
        } catch (_: InterruptedException) {
            // Expected on disconnect
        } catch (e: Exception) {
            if (active.getAndSet(false)) {
                closeResources()
                publishState(
                    StreamConnectionState.Disconnected(
                        reason = e.message ?: "发送通道中断",
                        recoverable = true
                    )
                )
            }
        }
    }

    private fun pingAndStatsLoop(pingIntervalMs: Long) {
        val interval = pingIntervalMs.coerceIn(250L, 10_000L)
        var lastStatsNs = System.nanoTime()
        try {
            while (active.get()) {
                Thread.sleep(interval)
                if (!active.get()) break

                val nowNs = System.nanoTime()
                val elapsedSec = ((nowNs - lastStatsNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                lastStatsNs = nowNs

                val frames = windowVideoFrames.getAndSet(0)
                val rxBytes = windowRxBytes.getAndSet(0L)
                val fps = (frames / elapsedSec).toInt().coerceIn(0, 240)
                val mbps = (rxBytes * 8.0) / (elapsedSec * 1_000_000.0)

                _telemetry.update { cur ->
                    cur.copy(receiveFps = fps, receiveMbps = mbps)
                }

                sendPingNow()
            }
        } catch (_: InterruptedException) {
            // Expected on disconnect
        }
    }

    private fun maybeAdaptQualityForCrossCarrierRtt(rttMs: Int) {
        if (userLockedPreset.get() || rttMs <= 0) return
        val route = activeSessionRoute
        if (route == StreamRoute.LAN || route == StreamRoute.MESH) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastAutoQualityMs.get() < 4_500L) return

        val curPreset = _telemetry.value.preset
        if (rttMs >= 160) {
            consecutiveLowRtt.set(0)
            val highs = consecutiveHighRtt.incrementAndGet()
            if (highs >= 2) {
                val target = when {
                    curPreset == QualityPreset.ORIGINAL || curPreset == QualityPreset.BALANCED -> QualityPreset.ECO
                    curPreset == QualityPreset.ECO && rttMs >= 290 -> QualityPreset.ULTRA_SMOOTH
                    else -> null
                }
                if (target != null) {
                    consecutiveHighRtt.set(0)
                    lastAutoQualityMs.set(nowMs)
                    sendSetQuality(target, userInitiated = false)
                }
            }
        } else if (rttMs <= 95) {
            consecutiveHighRtt.set(0)
            val lows = consecutiveLowRtt.incrementAndGet()
            val target = when {
                curPreset == QualityPreset.ECO && lows >= 2 && (route == StreamRoute.P2P_V6 || route == StreamRoute.P2P_UDP) ->
                    QualityPreset.BALANCED
                curPreset == QualityPreset.ULTRA_SMOOTH && lows >= 3 && route.isDirect ->
                    QualityPreset.ECO
                else -> null
            }
            if (target != null) {
                consecutiveLowRtt.set(0)
                lastAutoQualityMs.set(nowMs)
                sendSetQuality(target, userInitiated = false)
            }
        } else {
            consecutiveLowRtt.set(0)
            consecutiveHighRtt.set(0)
        }
    }

    private fun handleControlEventTelemetry(event: StreamControlEvent) {
        when (event) {
            is StreamControlEvent.VideoMeta -> _telemetry.update { cur ->
                cur.copy(
                    videoWidth = if (event.width > 0) event.width else cur.videoWidth,
                    videoHeight = if (event.height > 0) event.height else cur.videoHeight,
                    activeMonitorIndex = event.monitorIndex,
                    encoder = event.encoder.ifBlank { cur.encoder },
                    preset = if (event.preset.isNotBlank()) QualityPreset.fromId(event.preset) else cur.preset
                )
            }
            is StreamControlEvent.Monitors -> _telemetry.update { cur ->
                cur.copy(monitors = event.list)
            }
            is StreamControlEvent.RouteInfo -> _telemetry.update { cur ->
                cur.copy(
                    route = if (event.route.isNotBlank()) StreamRoute.fromWire(event.route) else cur.route,
                    endpoint = event.endpoint.ifBlank { cur.endpoint }
                )
            }
            else -> Unit
        }
    }

    private fun publishState(next: StreamConnectionState) {
        _state.value = next
        runCatching { listener.onStateChanged(next) }
    }

    private fun closeResources() {
        val conn = activeConnection
        activeConnection = null
        runCatching { conn?.close() }
        val c = crypto
        crypto = null
        runCatching { c?.close() }
    }

    companion object {
        private const val MAX_WRITE_QUEUE = 256
        private val COALESCE_MOUSE_ABS_SENTINEL = Pds1Frame(type = 0x7E)
        private val COALESCE_MOUSE_REL_SENTINEL = Pds1Frame(type = 0x7F)
    }
}
