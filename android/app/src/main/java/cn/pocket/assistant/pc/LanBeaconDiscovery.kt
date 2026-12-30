package cn.pocket.assistant.pc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatic zero-config LAN + Mobile Hotspot UDP discovery matching Windows LanBeacon.cs (UDP 21121).
 * Works across Wi-Fi, Ethernet, Windows Mobile Hotspot, AND Android Personal Hotspot (where
 * activeNetwork is cellular so ConnectivityManager.TRANSPORT_WIFI checks fail).
 */
internal data class DiscoveredPc(
    val name: String,
    val user: String,
    val host: String,
    val altHost: String,
    val port: Int,
    val fingerprint: String,
    val relay: String,
    val relayOnline: Boolean,
    val lastSeenMs: Long,
    val nativeP2pId: String = ""
) {
    val deviceCode: String? get() = DeviceCode.fromLabel(LanDiscovery.label(fingerprint))

    fun toComputer(allowLoopbackRelay: Boolean = false): Computer = Computer(
        name = name.ifBlank { host },
        host = host,
        altHost = altHost,
        user = user,
        port = port,
        fingerprint = fingerprint,
        mode = Computer.MODE_TUNNEL,
        relay = relay
    ).checked(allowLoopbackRelay = allowLoopbackRelay)
}

internal object LanBeaconDiscovery {
    const val DISCOVERY_PORT = 21121
    const val PROBE_PAYLOAD = "pangdu-probe-v1"
    private const val STALE_MS = 8_500L

    private val virtualPrefixes = listOf("tun", "tap", "utun", "wg", "tailscale", "clash", "mihomo", "singbox", "dummy", "lo")

    internal fun isUsableLanIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val a = nums[0]
        val b = nums[1]
        if (a == 0 || a == 127 || a >= 224) return false
        if (a == 169 && b == 254) return false
        // Exclude Clash / fake-IP benchmark range 198.18.0.0/15
        if (a == 198 && (b == 18 || b == 19)) return false
        return true
    }

    internal fun parseBeacon(
        raw: String,
        sourceAddress: String = "",
        nowMs: Long = System.currentTimeMillis(),
        allowLoopbackRelay: Boolean = false
    ): DiscoveredPc? {
        if (raw.isBlank() || raw.length > 1400) return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (json.optString("type") != "pangdu-beacon-v1") return null
        if (json.optString("mode") != Computer.MODE_TUNNEL) return null
        val fp = json.optString("fingerprint").trim()
        if (!fp.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) return null
        val port = json.optInt("port", 0)
        if (port !in 1..65535) return null

        val advertisedHost = json.optString("host").trim()
        val advertisedAlt = json.optString("altHost").trim()
        val cleanSource = sourceAddress.substringBefore('%').trim()

        // Prefer the actual UDP packet source IP when it's a valid LAN/hotspot IPv4, because on
        // dual-NIC PCs (e.g. office Ethernet + phone hotspot Wi-Fi) the packet source IP is the
        // exact subnet reachable from this phone right now.
        val candidates = linkedSetOf<String>()
        if (isUsableLanIpv4(cleanSource)) candidates.add(cleanSource)
        if (advertisedHost.isNotEmpty() && isUsableLanIpv4(advertisedHost)) candidates.add(advertisedHost)
        if (advertisedAlt.isNotEmpty() && isUsableLanIpv4(advertisedAlt)) candidates.add(advertisedAlt)
        val primaryHost = candidates.firstOrNull() ?: advertisedHost
        if (primaryHost.isEmpty()) return null
        val secondaryHost = candidates.drop(1).firstOrNull().orEmpty()

        val rawRelay = json.optString("relay").trim()
        val validRelay = if (rawRelay.isEmpty()) "" else runCatching {
            TunnelClient.normalizeRelayUrl(rawRelay, allowLoopback = allowLoopbackRelay)
        }.getOrDefault("")

        val name = json.optString("name").trim().take(60).ifBlank { primaryHost }
        val user = json.optString("user").trim().take(100)
        val nativeP2pId = json.optString("nativeP2pId").filter(Char::isDigit).takeIf { it.length in 6..10 }.orEmpty()
        val item = DiscoveredPc(
            name = name,
            user = user,
            host = primaryHost,
            altHost = secondaryHost,
            port = port,
            fingerprint = fp,
            relay = validRelay,
            relayOnline = json.optBoolean("relayOnline", false) && validRelay.isNotEmpty(),
            lastSeenMs = nowMs,
            nativeP2pId = nativeP2pId
        )
        return runCatching {
            item.toComputer(allowLoopbackRelay = allowLoopbackRelay)
            item
        }.getOrNull()
    }

    internal fun broadcastTargets(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)) continue
                val lower = iface.name.orEmpty().lowercase()
                if (virtualPrefixes.any { lower.startsWith(it) }) continue
                for (addr in iface.interfaceAddresses) {
                    val ip = addr.address as? Inet4Address ?: continue
                    val hostStr = ip.hostAddress.orEmpty()
                    if (!isUsableLanIpv4(hostStr)) continue
                    addr.broadcast?.let { targets.add(it) }
                }
            }
        }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        return targets.toList()
    }

    internal fun probeOnce(
        port: Int = DISCOVERY_PORT,
        targets: List<InetAddress> = broadcastTargets(),
        timeoutMs: Int = 1400,
        allowLoopbackRelay: Boolean = false
    ): List<DiscoveredPc> {
        val found = LinkedHashMap<String, DiscoveredPc>()
        DatagramSocket(null).use { sock ->
            sock.reuseAddress = true
            sock.broadcast = true
            sock.bind(InetSocketAddress(0))
            sock.soTimeout = 350
            val probeBytes = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            for (target in targets) {
                runCatching { sock.send(DatagramPacket(probeBytes, probeBytes.size, target, port)) }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(1600)
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val parsed = parseBeacon(
                        raw = text,
                        sourceAddress = pkt.address?.hostAddress.orEmpty(),
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    if (parsed != null) found[parsed.fingerprint] = parsed
                } catch (_: SocketTimeoutException) {
                    // keep waiting until deadline
                } catch (_: Exception) {
                    break
                }
            }
        }
        return found.values.sortedBy { it.name.lowercase() }
    }

    fun observeNearbyPcs(port: Int = DISCOVERY_PORT): Flow<List<DiscoveredPc>> = flow {
        val discovered = ConcurrentHashMap<String, DiscoveredPc>()
        val socket = openDiscoverySocket(port) ?: run {
            emit(emptyList())
            return@flow
        }
        try {
            val probeBytes = PROBE_PAYLOAD.toByteArray(Charsets.UTF_8)
            val buf = ByteArray(1600)
            var lastProbeMs = 0L
            var lastEmittedSignature = ""
            emit(emptyList())
            while (currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                if (now - lastProbeMs >= 1600L) {
                    lastProbeMs = now
                    val targets = broadcastTargets()
                    for (target in targets) {
                        runCatching {
                            socket.send(DatagramPacket(probeBytes, probeBytes.size, target, port))
                        }
                    }
                }
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val parsed = parseBeacon(text, pkt.address?.hostAddress.orEmpty(), System.currentTimeMillis())
                    if (parsed != null) {
                        discovered[parsed.fingerprint] = parsed
                    }
                } catch (_: SocketTimeoutException) {
                    // periodic wakeup for probing and stale cleanup
                } catch (_: Exception) {
                    if (!currentCoroutineContext().isActive) break
                    delay(400)
                }

                val cutoff = System.currentTimeMillis() - STALE_MS
                discovered.entries.removeIf { it.value.lastSeenMs < cutoff }
                val snapshot = discovered.values.sortedBy { it.name.lowercase() }
                val signature = snapshot.joinToString("|") {
                    "${it.fingerprint}@${it.host}:${it.port}:${it.relayOnline}:${it.name}"
                }
                if (signature != lastEmittedSignature) {
                    lastEmittedSignature = signature
                    emit(snapshot)
                }
            }
        } finally {
            runCatching { socket.close() }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun findByDeviceCode(code: String, port: Int = DISCOVERY_PORT, timeoutMs: Long = 2600L): DiscoveredPc? =
        withContext(Dispatchers.IO) {
            val digits = DeviceCode.digits(code) ?: return@withContext null
            val targets = broadcastTargets()
            val results = probeOnce(port = port, targets = targets, timeoutMs = timeoutMs.toInt().coerceAtLeast(800))
            results.singleOrNull { it.deviceCode == digits }
        }

    private fun openDiscoverySocket(port: Int): DatagramSocket? {
        // Try binding the beacon port so unsolicited broadcasts from Windows are also received;
        // if another app holds the port, fall back to an ephemeral port (probe replies still arrive).
        val bound = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(port))
                soTimeout = 500
            }
        }.getOrNull()
        if (bound != null) return bound
        return runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(0))
                soTimeout = 500
            }
        }.getOrNull()
    }
}
