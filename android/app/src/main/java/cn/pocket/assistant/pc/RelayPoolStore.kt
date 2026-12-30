package cn.pocket.assistant.pc

import android.content.Context
import android.widget.Toast
import cn.pocket.assistant.BuildConfig
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

internal data class RelayProbeMetrics(
    val rttMs: Int,
    val speedMbps: Double
)

internal data class PcRelayNode(
    val id: String,
    val name: String,
    val region: String,
    val idServer: String = RelayPoolStore.DEFAULT_ID_SERVER,
    val relayServer: String,
    val publicKey: String = RelayPoolStore.DEFAULT_PUBLIC_KEY,
    val controlRelayUrl: String = RelayPoolStore.DEFAULT_CONTROL_RELAY,
    val enabled: Boolean = true,
    val isPrimary: Boolean = false,
    val builtIn: Boolean = false,
    val lastPingMs: Int = -1,
    val lastSpeedMbps: Double = -1.0,
    val lastStatus: String = "未测速"
)

internal data class RelayPoolState(
    val preferIpv4Direct: Boolean = true,
    val autoFailoverOnDial: Boolean = true,
    val nodes: List<PcRelayNode> = RelayPoolStore.defaultNodes()
) {
    fun activePrimaryOrNull(): PcRelayNode? =
        nodes.firstOrNull { it.enabled && it.isPrimary }
            ?: nodes.firstOrNull { it.enabled }
            ?: nodes.firstOrNull()

    fun activePrimary(): PcRelayNode =
        activePrimaryOrNull()
            ?: RelayPoolStore.defaultNodes().firstOrNull()
            ?: PcRelayNode(
                id = "unconfigured",
                name = "未配置自建服务器（仅局域网/Mesh直连）",
                region = "LOCAL",
                idServer = "",
                relayServer = "",
                publicKey = "",
                controlRelayUrl = "",
                enabled = false,
                isPrimary = false,
                builtIn = false,
                lastStatus = "请导入自建服务器配置"
            )
}

/**
 * Relay & P2P server pool.
 * Security hardening: ZERO private node IPs or legacy keys are hardcoded in client binaries.
 * Logged-in users receive authorized nodes dynamically from Portal (/api/v1/relay/ticket):
 * regular users see ONLY "官方中转"; admin/beta accounts dynamically receive their private pool.
 */
internal object RelayPoolStore {
    val DEFAULT_ID_SERVER: String = ""
    val DEFAULT_SG_ID_SERVER: String = ""
    val DEFAULT_MY_ID_SERVER: String = ""
    val DEFAULT_US_ID_SERVER: String = ""
    val DEFAULT_SG_RELAY: String = ""
    val DEFAULT_MY_RELAY: String = ""
    val DEFAULT_US_RELAY: String = ""
    val DEFAULT_PUBLIC_KEY: String = ""
    val DEFAULT_CONTROL_RELAY: String get() = BuildConfig.DEFAULT_CONTROL_RELAY

    private const val PREFS_NAME = "pangdu_relay_pool_v1"
    private const val KEY_JSON = "pool_json"

    private val _state = MutableStateFlow(RelayPoolState())
    val state: StateFlow<RelayPoolState> = _state.asStateFlow()
    @Volatile private var loaded = false

    fun defaultNodes(): List<PcRelayNode> = if (BuildConfig.OPEN_SOURCE_MODE) emptyList() else listOf(
        PcRelayNode(
            id = "official",
            name = "官方中转",
            region = "OFFICIAL",
            idServer = "",
            relayServer = "",
            publicKey = "",
            controlRelayUrl = DEFAULT_CONTROL_RELAY,
            enabled = true,
            isPrimary = true,
            builtIn = true,
            lastStatus = "请先登录邮箱账号以启用官方中转"
        )
    )

    fun applyAuthorizedNodes(context: Context, authorized: List<PcRelayNode>) {
        if (authorized.isEmpty()) return
        val cur = load(context)
        val customs = cur.nodes.filter { !it.builtIn }
        val prevPrimaryId = cur.activePrimaryOrNull()?.id.orEmpty()
        val merged = authorized.map { n ->
            n.copy(
                builtIn = true,
                enabled = true,
                isPrimary = n.id.equals(prevPrimaryId, ignoreCase = true)
            )
        } + customs.map { c ->
            c.copy(isPrimary = c.id.equals(prevPrimaryId, ignoreCase = true))
        }
        val fixed = if (merged.any { it.isPrimary && it.enabled }) merged else merged.mapIndexed { idx, n ->
            n.copy(isPrimary = idx == 0, enabled = if (idx == 0) true else n.enabled)
        }
        save(context, cur.copy(nodes = fixed))
    }

    fun resetToDefault(context: Context) {
        val cur = load(context)
        val customs = cur.nodes.filter { !it.builtIn }
        save(context, cur.copy(nodes = defaultNodes() + customs))
    }

    fun load(context: Context): RelayPoolState {
        if (loaded) return _state.value
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null)
        val parsed = if (!raw.isNullOrBlank()) runCatching { parseJson(JSONObject(raw)) }.getOrNull() else null
        val effective = parsed ?: RelayPoolState()
        _state.value = effective
        loaded = true
        return effective
    }

    fun save(context: Context, next: RelayPoolState) {
        val normalized = normalize(next)
        _state.value = normalized
        loaded = true
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_JSON, toJson(normalized).toString()).apply()
    }

    fun mapToSignalEndpoint(raw: String): String {
        val s = raw.trim()
        if (s.isBlank()) return ""
        val host = s.substringBeforeLast(':', s).trim()
        if (host.isBlank()) return ""
        val port = s.substringAfterLast(':', "").trim()
        return if (port.isBlank() || port == "32116" || port == "21116" || port == "32117" || port == "21117") {
            "$host:21126"
        } else s
    }

    fun isBuiltInEndpoint(context: Context, raw: String): Boolean {
        val host = raw.trim().substringBeforeLast(':', raw.trim()).trim().removePrefix("[").removeSuffix("]")
        if (host.isBlank()) return false
        val pool = load(context)
        return pool.nodes.any { n ->
            n.builtIn && (
                n.idServer.substringBeforeLast(':', n.idServer).trim().equals(host, ignoreCase = true) ||
                n.relayServer.substringBeforeLast(':', n.relayServer).trim().equals(host, ignoreCase = true)
            )
        }
    }

    fun orderedSignalServers(context: Context, preferred: String = ""): List<String> {
        val pool = load(context)
        val out = LinkedHashSet<String>()
        val prefMapped = mapToSignalEndpoint(preferred)
        if (prefMapped.isNotBlank()) out.add(prefMapped)
        val sorted = pool.nodes.filter { it.enabled }.sortedWith(
            compareBy<PcRelayNode>(
                { if (it.lastPingMs > 0) 0 else 1 },
                { if (it.lastPingMs > 0) it.lastPingMs else Int.MAX_VALUE },
                { if (it.isPrimary) 0 else 1 }
            )
        )
        for (n in sorted) {
            val ep = mapToSignalEndpoint(n.idServer.ifBlank { n.relayServer })
            if (ep.isNotBlank()) out.add(ep)
        }
        return out.toList()
    }

    fun mergeFromDesktop(context: Context, obj: JSONObject?) {
        if (obj == null) return
        val incoming = runCatching { parseJson(obj) }.getOrNull() ?: return
        if (incoming.nodes.isEmpty()) return
        val cur = load(context)
        val curHasValidBuiltIn = cur.nodes.any { it.builtIn && it.idServer.isNotBlank() && it.relayServer.isNotBlank() }
        val incHasValidBuiltIn = incoming.nodes.any { it.builtIn && it.idServer.isNotBlank() && it.relayServer.isNotBlank() }
        if (curHasValidBuiltIn && !incHasValidBuiltIn) {
            // Never let an unauthenticated/blank desktop placeholder wipe out valid phone official nodes!
            val incCustoms = incoming.nodes.filter { !it.builtIn && it.idServer.isNotBlank() }
            if (incCustoms.isEmpty()) return
            val existingIds = cur.nodes.map { it.id }.toSet()
            val added = incCustoms.filter { it.id !in existingIds }
            if (added.isNotEmpty()) save(context, cur.copy(nodes = cur.nodes + added))
            return
        }
        save(context, incoming)
    }

    fun setPrimary(context: Context, nodeId: String) {
        val cur = load(context)
        val next = cur.copy(nodes = cur.nodes.map {
            if (it.id == nodeId) it.copy(isPrimary = true, enabled = true) else it.copy(isPrimary = false)
        })
        save(context, next)
    }

    fun addCustom(
        context: Context,
        name: String,
        region: String,
        idServer: String,
        relayServer: String,
        publicKey: String,
        controlRelayUrl: String
    ): PcRelayNode {
        val cleanId = idServer.trim()
        val cleanRelay = relayServer.trim()
        val cleanKey = publicKey.trim()
        require(validEndpoint(cleanId)) { "P2P 信令地址格式应为 host:port" }
        require(validEndpoint(cleanRelay)) { "视频中继地址格式应为 host:port" }
        require(cleanKey.isEmpty() || validKey(cleanKey)) { "服务器公钥需留空或为 44 位 Base64" }
        val node = PcRelayNode(
            id = "custom-${UUID.randomUUID().toString().take(6)}",
            name = name.trim().ifBlank { cleanRelay },
            region = region.trim().ifBlank { "自建" }.uppercase(),
            idServer = cleanId,
            relayServer = cleanRelay,
            publicKey = cleanKey,
            controlRelayUrl = controlRelayUrl.trim().ifBlank { DEFAULT_CONTROL_RELAY },
            enabled = true,
            isPrimary = false,
            builtIn = false,
            lastStatus = "已添加（下次连接可用）"
        )
        val cur = load(context)
        save(context, cur.copy(nodes = cur.nodes + node))
        return node
    }

    fun remove(context: Context, nodeId: String) {
        val cur = load(context)
        if (cur.nodes.size <= 1) return
        val left = cur.nodes.filterNot { it.id == nodeId }
        save(context, cur.copy(nodes = left))
    }

    suspend fun probeAll(context: Context): RelayPoolState = withContext(Dispatchers.IO) {
        val cur = load(context)
        val updated = coroutineScope {
            cur.nodes.map { node ->
                async {
                    val m = probeRealRelayMetrics(node.relayServer, node.publicKey)
                    val ms = m.rttMs
                    val mbps = m.speedMbps
                    val speedTag = if (mbps > 0.05) " · ${String.format(java.util.Locale.US, "%.1f", mbps)} Mbps" else ""
                    node.copy(
                        lastPingMs = ms,
                        lastSpeedMbps = mbps,
                        lastStatus = when {
                            ms <= 0 -> "暂不可达（转发超时）"
                            ms < 160 -> "极速直通 · 实测 ${ms}ms$speedTag"
                            ms < 360 -> "可用 · 实测 ${ms}ms$speedTag"
                            else -> "跨洋中继 · 实测 ${ms}ms$speedTag"
                        }
                    )
                }
            }.awaitAll()
        }
        val next = cur.copy(nodes = updated)
        save(context, next)
        next
    }

    /** Measures median TCP connect RTT over [samples] tries (for concrete LAN 21118/21120 checks). */
    fun probeTcpMedianMs(host: String, port: Int, samples: Int = 3, timeoutMs: Int = 750): Int {
        if (host.isBlank() || host.startsWith("127.")) return -1
        val times = mutableListOf<Int>()
        repeat(samples.coerceIn(1, 5)) {
            val t0 = System.nanoTime()
            val ok = runCatching {
                Socket().use { s ->
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host.trim(), port), timeoutMs)
                }
                true
            }.getOrDefault(false)
            if (ok) {
                times.add(((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1))
            } else if (times.isEmpty()) {
                return -1
            }
        }
        if (times.isEmpty()) return -1
        times.sort()
        return times[times.size / 2]
    }

    private fun readExact(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun probePangduStreamSignalPing(host: String, port: Int, timeoutMs: Int = 4500): RelayProbeMetrics {
        val sigPort = if (port == 21127) 21126 else port
        return try {
            Socket().use { s ->
                s.tcpNoDelay = true
                s.soTimeout = timeoutMs
                s.connect(InetSocketAddress(host, sigPort), timeoutMs)
                val out = s.getOutputStream()
                val reader = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                out.write("{\"type\":\"ping\",\"ts\":0}\n".toByteArray(Charsets.UTF_8))
                out.flush()
                val warm = reader.readLine() ?: return RelayProbeMetrics(-1, -1.0)
                if (!warm.contains("pong", ignoreCase = true)) return RelayProbeMetrics(-1, -1.0)
                val samples = IntArray(3)
                for (i in 0 until 3) {
                    val t0 = System.nanoTime()
                    out.write("{\"type\":\"ping\",\"ts\":${i + 1}}\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    val line = reader.readLine() ?: return RelayProbeMetrics(-1, -1.0)
                    if (!line.contains("pong", ignoreCase = true)) return RelayProbeMetrics(-1, -1.0)
                    samples[i] = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                }
                samples.sort()
                RelayProbeMetrics(samples[1], -1.0)
            }
        } catch (_: Exception) {
            RelayProbeMetrics(-1, -1.0)
        }
    }

    /**
     * Real application-layer RTT probe.
     * Uses PangduStream v1 JSON ping/pong for :21126/:21127 (or key-less) nodes,
     * and legacy 2-peer relay echo + burst throughput otherwise.
     * Immune to local VPN/TUN 1ms fake TCP SYN ACKs!
     */
    fun probeRealRelayMetrics(hostPort: String, publicKey: String = DEFAULT_PUBLIC_KEY, timeoutMs: Int = 4500): RelayProbeMetrics {
        val idx = hostPort.lastIndexOf(':')
        if (idx <= 0 || idx >= hostPort.length - 1) return RelayProbeMetrics(-1, -1.0)
        val host = hostPort.substring(0, idx).trim()
        val port = hostPort.substring(idx + 1).trim().toIntOrNull() ?: return RelayProbeMetrics(-1, -1.0)
        if (port == 21126 || port == 21127 || publicKey.isBlank()) {
            return probePangduStreamSignalPing(host, port, timeoutMs)
        }
        val keyBytes = (if (validKey(publicKey)) publicKey else DEFAULT_PUBLIC_KEY).toByteArray(Charsets.US_ASCII)
        val uidBytes = UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII)
        val rr = ByteArray(2 + uidBytes.size + 2 + keyBytes.size)
        rr[0] = 18; rr[1] = uidBytes.size.toByte()
        System.arraycopy(uidBytes, 0, rr, 2, uidBytes.size)
        rr[2 + uidBytes.size] = 50; rr[3 + uidBytes.size] = keyBytes.size.toByte()
        System.arraycopy(keyBytes, 0, rr, 4 + uidBytes.size, keyBytes.size)
        val msg = ByteArray(3 + rr.size)
        msg[0] = 146.toByte(); msg[1] = 1; msg[2] = rr.size.toByte()
        System.arraycopy(rr, 0, msg, 3, rr.size)
        val hdr = msg.size * 4 + 1
        val hello = ByteArray(2 + msg.size)
        hello[0] = (hdr and 0xFF).toByte()
        hello[1] = ((hdr ushr 8) and 0xFF).toByte()
        System.arraycopy(msg, 0, hello, 2, msg.size)

        return try {
            Socket().use { a ->
                Socket().use { b ->
                    a.tcpNoDelay = true; b.tcpNoDelay = true
                    a.soTimeout = timeoutMs; b.soTimeout = timeoutMs
                    a.connect(InetSocketAddress(host, port), timeoutMs)
                    b.connect(InetSocketAddress(host, port), timeoutMs)
                    val outA = a.getOutputStream(); val inA = a.getInputStream()
                    val outB = b.getOutputStream(); val inB = b.getInputStream()
                    outA.write(hello); outA.flush()
                    outB.write(hello); outB.flush()

                    // Pairing sync (16B)
                    val sync = ByteArray(16).apply { this[0] = 0x5A; this[15] = 0xA5.toByte() }
                    val syncIn = ByteArray(16)
                    outA.write(sync); outA.flush()
                    if (!readExact(inB, syncIn, 16) || syncIn[0] != sync[0] || syncIn[15] != sync[15]) {
                        return RelayProbeMetrics(-1, -1.0)
                    }

                    // Real steady-state 64B round-trip A -> relay -> B -> relay -> A
                    val ping = ByteArray(64) { (it * 3 + 7).toByte() }
                    val recvB = ByteArray(64)
                    val recvA = ByteArray(64)
                    val t0 = System.nanoTime()
                    outA.write(ping); outA.flush()
                    if (!readExact(inB, recvB, 64)) return RelayProbeMetrics(-1, -1.0)
                    outB.write(recvB); outB.flush()
                    if (!readExact(inA, recvA, 64)) return RelayProbeMetrics(-1, -1.0)
                    if (recvA[0] != ping[0] || recvA[63] != ping[63]) return RelayProbeMetrics(-1, -1.0)
                    val rttMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)

                    // Warm up TCP cwnd (32KB) before measuring throughput so overseas links don't report cold-cwnd 0.2 Mbps!
                    val warmSize = 32768
                    val warm = ByteArray(warmSize) { (it and 0xFF).toByte() }
                    val warmRx = ByteArray(warmSize)
                    val warmWriter = Thread {
                        runCatching {
                            outA.write(warm)
                            outA.flush()
                        }
                    }
                    warmWriter.start()
                    val warmOk = readExact(inB, warmRx, warmSize)
                    warmWriter.join(2000)

                    // Real 128KB steady-state burst throughput A -> relay -> B
                    val burstSize = 131072
                    val burst = ByteArray(burstSize) { ((it * 5) and 0xFF).toByte() }
                    val rxBuf = ByteArray(burstSize)
                    val tb0 = System.nanoTime()
                    val writer = Thread {
                        runCatching {
                            outA.write(burst)
                            outA.flush()
                        }
                    }
                    writer.start()
                    val rxOk = warmOk && readExact(inB, rxBuf, burstSize)
                    writer.join(2500)
                    val burstSec = ((System.nanoTime() - tb0).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                    val mbps = if (rxOk) {
                        ((burstSize * 8.0) / (burstSec * 1_000_000.0)).coerceIn(0.1, 999.0)
                    } else -1.0
                    RelayProbeMetrics(rttMs, mbps)
                }
            }
        } catch (_: Exception) {
            RelayProbeMetrics(-1, -1.0)
        }
    }

    fun probeRealRelayRtt(hostPort: String, publicKey: String = DEFAULT_PUBLIC_KEY, timeoutMs: Int = 4500): Int =
        probeRealRelayMetrics(hostPort, publicKey, timeoutMs).rttMs

    fun validEndpoint(value: String): Boolean {
        if (value.isBlank() || value.length > 260) return false
        val idx = value.lastIndexOf(':')
        if (idx <= 0 || idx >= value.length - 1) return false
        val host = value.substring(0, idx)
        val port = value.substring(idx + 1).toIntOrNull() ?: return false
        return port in 1..65535 && host.matches(Regex("[A-Za-z0-9._-]+"))
    }

    fun validKey(value: String): Boolean =
        value.length == 44 && value.matches(Regex("[A-Za-z0-9+/]{43}="))

    /** RFC 6598 100.64.0.0/10 virtual overlay address used by Tailscale & Headscale Mesh. */
    fun isCgnatMeshIpv4(host: String): Boolean {
        val m = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(host.trim()) ?: return false
        val a = m.groupValues[1].toIntOrNull() ?: return false
        val b = m.groupValues[2].toIntOrNull() ?: return false
        val c = m.groupValues[3].toIntOrNull() ?: return false
        val d = m.groupValues[4].toIntOrNull() ?: return false
        return a == 100 && (b and 0xC0) == 64 && c in 0..255 && d in 0..255
    }

    /**
     * Parses a one-click `pangdu://setup?name=...&region=...&id=host:port&relay=host:port&key=...&control=https://...`
     * URI produced by `server/install.sh` (zero personal defaults required).
     */
    fun parseSetupUri(rawUri: String): PcRelayNode {
        val trimmed = rawUri.trim()
        require(trimmed.startsWith("pangdu://setup?", ignoreCase = true)) {
            "无效的配置链接，请粘贴服务器生成的 pangdu://setup?... 链接"
        }
        val query = trimmed.substringAfter("pangdu://setup?")
        val params = linkedMapOf<String, String>()
        query.split('&').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = java.net.URLDecoder.decode(part.substring(0, idx), "UTF-8").lowercase()
                val v = java.net.URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                params[k] = v
            }
        }
        val name = params["name"].orEmpty().trim().ifBlank { "自建服务器" }
        val region = params["region"].orEmpty().trim().uppercase().ifBlank { "SELF" }
        val idServer = params["id"].orEmpty().trim()
        val relayServer = params["relay"].orEmpty().trim()
        val pubKey = params["key"].orEmpty().trim()
        val controlUrl = params["control"].orEmpty().trim()
        require(validEndpoint(idServer)) { "自建 P2P 信令地址无效（需 host:port）" }
        require(validEndpoint(relayServer)) { "自建视频中继地址无效（需 host:port）" }
        require(validKey(pubKey)) { "自建服务器公钥无效（需 44 位 Base64）" }
        val normalizedControl = if (controlUrl.isBlank()) "" else TunnelClient.normalizeRelayUrl(controlUrl)
        return PcRelayNode(
            id = "self-${UUID.randomUUID().toString().take(6)}",
            name = name,
            region = region,
            idServer = idServer,
            relayServer = relayServer,
            publicKey = pubKey,
            controlRelayUrl = normalizedControl,
            enabled = true,
            isPrimary = true,
            builtIn = false,
            lastStatus = "已一键导入（待测速）"
        )
    }

    fun importSetupUri(context: Context, rawUri: String): PcRelayNode {
        val node = parseSetupUri(rawUri)
        val cur = load(context)
        val nextNodes = cur.nodes.map { it.copy(isPrimary = false) } + node
        save(context, cur.copy(nodes = nextNodes))
        return node
    }

    private fun normalize(s: RelayPoolState): RelayPoolState {
        val list = if (s.nodes.isEmpty()) defaultNodes() else s.nodes
        if (list.isEmpty()) return s.copy(nodes = emptyList())
        val hasPri = list.any { it.isPrimary && it.enabled }
        val fixed = if (hasPri) list else list.mapIndexed { i, n -> if (i == 0) n.copy(isPrimary = true, enabled = true) else n }
        return s.copy(nodes = fixed)
    }

    fun toJson(s: RelayPoolState): JSONObject = JSONObject()
        .put("preferIpv4Direct", s.preferIpv4Direct)
        .put("autoFailoverOnDial", s.autoFailoverOnDial)
        .put("neverSwitchMidSession", true)
        .put("primaryId", s.activePrimary().id)
        .put("nodes", JSONArray().apply {
            s.nodes.forEach { n ->
                put(
                    JSONObject()
                        .put("id", n.id)
                        .put("name", n.name)
                        .put("region", n.region)
                        .put("idServer", n.idServer)
                        .put("relayServer", n.relayServer)
                        .put("publicKey", n.publicKey)
                        .put("controlRelayUrl", n.controlRelayUrl)
                        .put("enabled", n.enabled)
                        .put("isPrimary", n.isPrimary)
                        .put("builtIn", n.builtIn)
                        .put("lastPingMs", n.lastPingMs)
                        .put("lastSpeedMbps", n.lastSpeedMbps)
                        .put("lastStatus", n.lastStatus)
                )
            }
        })

    fun parseJson(obj: JSONObject): RelayPoolState {
        val list = mutableListOf<PcRelayNode>()
        obj.optJSONArray("nodes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val nodeId = o.optString("id").ifBlank { "node-$i" }
                val isBuiltIn = o.optBoolean("builtIn", false)
                // Strip legacy pre-hardening built-in private nodes (sg3/my1/us2) unless re-issued by server
                if (isBuiltIn && nodeId.lowercase() in setOf("sg3", "my1", "us2")) continue
                val idSrv = o.optString("idServer", "")
                val relSrv = o.optString("relayServer", "")
                val isOfficial = nodeId.equals("official", ignoreCase = true)
                if (!isOfficial && (!validEndpoint(idSrv) || !validEndpoint(relSrv))) continue
                val pk = o.optString("publicKey", "").takeIf(::validKey) ?: ""
                val rawPing = o.optInt("lastPingMs", -1)
                val rawSpeed = o.optDouble("lastSpeedMbps", -1.0)
                val rawStatus = o.optString("lastStatus", "待测速")
                val isPrivateHost = relSrv.startsWith("127.") || relSrv.startsWith("192.168.") || relSrv.startsWith("10.")
                // Discard stale fake <=20ms Clash-TUN TCP-SYN cached pings from pre-Batch-64 installs
                val cleanPing = if (rawPing in 1..20 && !isPrivateHost && !rawStatus.contains("实测")) -1 else rawPing
                val cleanSpeed = if (cleanPing <= 0) -1.0 else rawSpeed
                val cleanStatus = if (cleanPing == -1 && rawPing in 1..20 && !isPrivateHost) "待测速" else rawStatus
                list.add(
                    PcRelayNode(
                        id = nodeId,
                        name = o.optString("name").ifBlank { relSrv },
                        region = o.optString("region"),
                        idServer = idSrv,
                        relayServer = relSrv,
                        publicKey = pk,
                        controlRelayUrl = o.optString("controlRelayUrl", DEFAULT_CONTROL_RELAY).ifBlank { DEFAULT_CONTROL_RELAY },
                        enabled = o.optBoolean("enabled", true),
                        isPrimary = o.optBoolean("isPrimary", false),
                        builtIn = o.optBoolean("builtIn", false),
                        lastPingMs = cleanPing,
                        lastSpeedMbps = cleanSpeed,
                        lastStatus = cleanStatus
                    )
                )
            }
        }
        return normalize(
            RelayPoolState(
                preferIpv4Direct = obj.optBoolean("preferIpv4Direct", true),
                autoFailoverOnDial = obj.optBoolean("autoFailoverOnDial", true),
                nodes = if (list.isEmpty()) defaultNodes() else list
            )
        )
    }
}

@Composable
internal fun RelayServersScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var probing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val loaded = RelayPoolStore.load(context)
        if (!probing && loaded.nodes.any { it.builtIn && it.lastPingMs <= 0 }) {
            probing = true
            RelayPoolStore.probeAll(context)
            probing = false
        }
    }
    val pool by RelayPoolStore.state.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var addName by remember { mutableStateOf("") }
    var addId by remember { mutableStateOf(RelayPoolStore.DEFAULT_ID_SERVER) }
    var addRelay by remember { mutableStateOf("") }
    var addKey by remember { mutableStateOf(RelayPoolStore.DEFAULT_PUBLIC_KEY) }
    var addError by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("官方中转 · 局域网 / IPv6 直连优先", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
                Text(
                    "登录胖嘟邮箱账号后自动启用官方中转（仅做信令协调与盲密文转发）。同网或双端支持 IPv6 时自动直连打洞；也支持添加自建服务器。",
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 16.sp
                )
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { showAdd = true; addError = null },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("添加自定义服务器", fontSize = 12.5.sp)
            }
            FilledTonalButton(
                onClick = {
                    if (probing) return@FilledTonalButton
                    probing = true
                    scope.launch {
                        RelayPoolStore.probeAll(context)
                        probing = false
                        Toast.makeText(context, "服务器测速完成", Toast.LENGTH_SHORT).show()
                    }
                },
                enabled = !probing,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (probing) "测速中…" else "⚡ 全部测速", fontSize = 12.5.sp)
            }
        }

        pool.nodes.forEach { node ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    if (node.isPrimary) 1.3.dp else 0.8.dp,
                    if (node.isPrimary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(
                                    if (node.lastPingMs > 0 || node.builtIn) Color(0xFF16A34A) else Color(0xFF9CA3AF),
                                    CircleShape
                                )
                        )
                        Text(node.name, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Surface(
                            color = if (node.isPrimary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            val spd = if (node.lastSpeedMbps > 0.05) " · ${String.format(java.util.Locale.US, "%.1f", node.lastSpeedMbps)}Mbps" else ""
                            Text(
                                when {
                                    node.isPrimary && node.lastPingMs > 0 -> "首选 · ${node.lastPingMs}ms$spd"
                                    node.isPrimary -> "首选主节点"
                                    node.lastPingMs > 0 -> "${node.lastPingMs}ms$spd"
                                    else -> node.lastStatus
                                },
                                fontSize = 10.5.sp,
                                color = if (node.isPrimary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        if (node.builtIn || node.id.equals("official", ignoreCase = true) || node.region.equals("OFFICIAL", ignoreCase = true)) {
                            if (node.idServer.isBlank()) "需先登录胖嘟邮箱账号后自动启用官方中转"
                            else "官方加密通道（隐藏节点地址 · 优先 IPv6/局域网直连）"
                        } else {
                            "P2P 信令: ${node.idServer}  ·  60FPS中继: ${node.relayServer}"
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!node.isPrimary) {
                            FilledTonalButton(
                                onClick = {
                                    RelayPoolStore.setPrimary(context, node.id)
                                    Toast.makeText(context, "已设「${node.name}」为下次连接首选", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.height(30.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                shape = RoundedCornerShape(9.dp)
                            ) { Text("设为下次首选", fontSize = 11.5.sp) }
                        } else {
                            Text("● 下次发起 60FPS 远控将优先走此节点", fontSize = 11.sp, color = Color(0xFF15803D), modifier = Modifier.weight(1f))
                        }
                        if (pool.nodes.size > 1 && !node.builtIn) {
                            TextButton(
                                onClick = { RelayPoolStore.remove(context, node.id) },
                                modifier = Modifier.height(30.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("移除", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("添加自定义中继与 P2P 服务器") },
            text = {
                var setupUri by remember { mutableStateOf("") }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        setupUri,
                        { setupUri = it },
                        label = { Text("一键导入链接（pangdu://setup?... 可选）") },
                        placeholder = { Text("服务器运行 install.sh 后生成的配置串") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (setupUri.trim().startsWith("pangdu://setup?", ignoreCase = true)) {
                        FilledTonalButton(
                            onClick = {
                                runCatching { RelayPoolStore.importSetupUri(context, setupUri) }.onSuccess {
                                    setupUri = ""; addError = null; showAdd = false
                                    Toast.makeText(context, "已一键导入自建节点「${it.name}」并设为首选", Toast.LENGTH_SHORT).show()
                                }.onFailure { addError = it.message ?: "导入链接无效" }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("⚡ 立即解析并导入该服务器") }
                    }
                    HorizontalDivider()
                    OutlinedTextField(addName, { addName = it }, label = { Text("节点名称（如 自建国内节点）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(addId, { addId = it }, label = { Text("P2P ID 地址 (host:21116)") }, placeholder = { Text("relay.example.com:21116") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(addRelay, { addRelay = it }, label = { Text("视频中继地址 (host:21117)") }, placeholder = { Text("relay.example.com:21117") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(addKey, { addKey = it }, label = { Text("服务器公钥 Key (44位Base64)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (addError != null) Text(addError.orEmpty(), color = MaterialTheme.colorScheme.error, fontSize = 11.5.sp)
                }
            },
            confirmButton = {
                Button(onClick = {
                    runCatching {
                        RelayPoolStore.addCustom(context, addName, "自建", addId, addRelay, addKey, RelayPoolStore.DEFAULT_CONTROL_RELAY)
                    }.onSuccess {
                        addName = ""; addRelay = ""; addError = null; showAdd = false
                        Toast.makeText(context, "已添加自定义服务器节点", Toast.LENGTH_SHORT).show()
                    }.onFailure { addError = it.message ?: "格式错误" }
                }) { Text("保存节点") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("取消") } }
        )
    }
}
