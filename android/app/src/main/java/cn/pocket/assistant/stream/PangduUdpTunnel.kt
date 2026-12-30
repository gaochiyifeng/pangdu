package cn.pocket.assistant.stream

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin RFC 5389 STUN Binding Request/Response codec and parallel multi-STUN prober.
 * Wire-compatible with `pangdu-stream-host` / `pangdu-stream-server` (`pkg/netutil/stun.go`).
 */
object StunClient {
    const val MAGIC_COOKIE: Int = 0x2112A442
    const val HEADER_SIZE: Int = 20

    const val MSG_BINDING_REQUEST: Int = 0x0001
    const val MSG_BINDING_RESPONSE: Int = 0x0101

    const val ATTR_MAPPED_ADDRESS: Int = 0x0001
    const val ATTR_XOR_MAPPED_ADDRESS: Int = 0x0020

    const val FAMILY_IPV4: Int = 0x01
    const val FAMILY_IPV6: Int = 0x02

    const val DEFAULT_STUN_ALT_PORT: Int = 21129

    private val defaultRandom = SecureRandom()

    data class BindingResult(
        val txId: ByteArray,
        val host: String,
        val port: Int
    ) {
        val addressString: String
            get() = if (host.contains(':')) "[$host]:$port" else "$host:$port"

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is BindingResult) return false
            return txId.contentEquals(other.txId) && host == other.host && port == other.port
        }

        override fun hashCode(): Int {
            var r = txId.contentHashCode()
            r = 31 * r + host.hashCode()
            r = 31 * r + port
            return r
        }
    }

    fun defaultStunServers(
        signalHost: String,
        signalPort: Int = PangduStreamProtocol.DEFAULT_SIGNAL_PORT
    ): List<Pair<String, Int>> {
        val out = LinkedHashSet<Pair<String, Int>>()
        val trimmed = signalHost.trim()
        val isLoopback = trimmed == "127.0.0.1" || trimmed.equals("localhost", ignoreCase = true)
        if (!isLoopback) {
            out.add("180.76.162.88" to 3478)
            out.add("106.12.71.140" to 3478)
            out.add("162.159.207.0" to 3478)
            out.add("stun.chat.bilibili.com" to 3478)
            out.add("stun.cloudflare.com" to 3478)
        }
        if (trimmed.isNotEmpty()) {
            if (!isLoopback) {
                out.add(trimmed to 31126)
                out.add(trimmed to 31129)
            }
            out.add(trimmed to signalPort.takeIf { it in 1..65535 }.let { it ?: PangduStreamProtocol.DEFAULT_SIGNAL_PORT })
            if (!isLoopback && signalPort != DEFAULT_STUN_ALT_PORT) {
                out.add(trimmed to DEFAULT_STUN_ALT_PORT)
            }
        }
        return out.toList()
    }

    fun newBindingRequest(random: SecureRandom = defaultRandom): Pair<ByteArray, ByteArray> {
        val txId = ByteArray(12)
        random.nextBytes(txId)
        return buildBindingRequest(txId) to txId
    }

    fun buildBindingRequest(txId: ByteArray): ByteArray {
        require(txId.size == 12) { "STUN transaction ID must be 12 bytes, got ${txId.size}" }
        val pkt = ByteArray(HEADER_SIZE)
        writeU16BE(pkt, 0, MSG_BINDING_REQUEST)
        writeU16BE(pkt, 2, 0)
        writeU32BE(pkt, 4, MAGIC_COOKIE)
        System.arraycopy(txId, 0, pkt, 8, 12)
        return pkt
    }

    /**
     * Encodes an RFC 5389 STUN Binding Response containing `XOR-MAPPED-ADDRESS (0x0020)`
     * for IPv4 or IPv6 (also used by unit tests to verify wire parity).
     */
    fun buildBindingResponse(txId: ByteArray, addr: InetAddress, port: Int): ByteArray {
        require(txId.size == 12) { "STUN transaction ID must be 12 bytes" }
        require(port in 0..65535) { "Invalid UDP port: $port" }
        val rawIp = addr.address
        val magicBytes = magicCookieBytes()
        val attrVal = if (rawIp.size == 4) {
            ByteArray(8).apply {
                this[0] = 0x00
                this[1] = FAMILY_IPV4.toByte()
                val xPort = port xor (MAGIC_COOKIE ushr 16)
                writeU16BE(this, 2, xPort)
                for (i in 0 until 4) {
                    this[4 + i] = (rawIp[i].toInt() xor magicBytes[i].toInt()).toByte()
                }
            }
        } else {
            require(rawIp.size == 16) { "Unsupported IP address length: ${rawIp.size}" }
            ByteArray(20).apply {
                this[0] = 0x00
                this[1] = FAMILY_IPV6.toByte()
                val xPort = port xor (MAGIC_COOKIE ushr 16)
                writeU16BE(this, 2, xPort)
                val xorKey = ByteArray(16)
                System.arraycopy(magicBytes, 0, xorKey, 0, 4)
                System.arraycopy(txId, 0, xorKey, 4, 12)
                for (i in 0 until 16) {
                    this[4 + i] = (rawIp[i].toInt() xor xorKey[i].toInt()).toByte()
                }
            }
        }
        val bodyLen = 4 + attrVal.size
        val pkt = ByteArray(HEADER_SIZE + bodyLen)
        writeU16BE(pkt, 0, MSG_BINDING_RESPONSE)
        writeU16BE(pkt, 2, bodyLen)
        writeU32BE(pkt, 4, MAGIC_COOKIE)
        System.arraycopy(txId, 0, pkt, 8, 12)
        writeU16BE(pkt, HEADER_SIZE, ATTR_XOR_MAPPED_ADDRESS)
        writeU16BE(pkt, HEADER_SIZE + 2, attrVal.size)
        System.arraycopy(attrVal, 0, pkt, HEADER_SIZE + 4, attrVal.size)
        return pkt
    }

    fun isStunPacket(pkt: ByteArray, length: Int = pkt.size): Boolean {
        if (length < HEADER_SIZE || length > pkt.size) return false
        if ((pkt[0].toInt() and 0xC0) != 0) return false
        return readU32BEInt(pkt, 4) == MAGIC_COOKIE
    }

    /**
     * Parses an RFC 5389 STUN Binding Response (`0x0101`), extracting `XOR-MAPPED-ADDRESS (0x0020)`
     * with fallback to `MAPPED-ADDRESS (0x0001)`. Returns `null` if invalid or mismatched.
     */
    fun parseBindingResponse(
        pkt: ByteArray,
        length: Int = pkt.size,
        expectedTxId: ByteArray? = null
    ): BindingResult? {
        if (!isStunPacket(pkt, length)) return null
        val msgType = readU16BE(pkt, 0)
        if (msgType != MSG_BINDING_RESPONSE) return null
        val msgLen = readU16BE(pkt, 2)
        if ((msgLen and 3) != 0 || HEADER_SIZE + msgLen > length) return null

        val txId = pkt.copyOfRange(8, 20)
        if (expectedTxId != null && !txId.contentEquals(expectedTxId)) return null

        val magicBytes = magicCookieBytes()
        var xorAddr: Pair<String, Int>? = null
        var mappedAddr: Pair<String, Int>? = null

        var off = HEADER_SIZE
        val end = HEADER_SIZE + msgLen
        while (off + 4 <= end) {
            val attrType = readU16BE(pkt, off)
            val attrLen = readU16BE(pkt, off + 2)
            off += 4
            if (off + attrLen > end) return null

            when (attrType) {
                ATTR_XOR_MAPPED_ADDRESS -> {
                    parseXorMappedAddress(pkt, off, attrLen, magicBytes, txId)?.let { xorAddr = it }
                }
                ATTR_MAPPED_ADDRESS -> {
                    parseMappedAddress(pkt, off, attrLen)?.let { mappedAddr = it }
                }
            }
            val paddedLen = (attrLen + 3) and 3.inv()
            off += paddedLen
        }

        val chosen = xorAddr ?: mappedAddr ?: return null
        return BindingResult(txId = txId, host = chosen.first, port = chosen.second)
    }

    /**
     * Sends RFC 5389 Binding Requests in parallel on the SAME [socket] to all [servers]
     * and returns the deduplicated list of observed `"ip:port"` strings within [timeoutMs].
     */
    fun probeMulti(
        socket: DatagramSocket,
        servers: List<Pair<String, Int>>,
        timeoutMs: Int = 420
    ): List<String> {
        if (servers.isEmpty()) return emptyList()
        val effectiveTimeout = timeoutMs.coerceIn(100, 10_000)
        val deadlineMs = System.nanoTime() / 1_000_000L + effectiveTimeout

        val pendingByTx = ConcurrentHashMap<String, Boolean>()
        val resolvedTargets = CopyOnWriteArrayList<Pair<ByteArray, InetSocketAddress>>()
        val senderThreads = ArrayList<Thread>(servers.size)
        val finished = AtomicBoolean(false)

        for ((host, port) in servers) {
            if (host.isBlank() || port !in 1..65535) continue
            val (req, txId) = newBindingRequest()
            val txKey = bytesToHex(txId)
            pendingByTx[txKey] = true

            val t = Thread({
                try {
                    val addr = StreamNetworkUtils.resolveIpv4Physical(host, timeoutMs = 400)
                        ?: InetAddress.getByName(host)
                    if (StreamNetworkUtils.isProxyFakeIpv4(addr.hostAddress.orEmpty())) return@Thread
                    val target = InetSocketAddress(addr, port)
                    resolvedTargets.add(req to target)
                    if (!finished.get() && !socket.isClosed) {
                        socket.send(DatagramPacket(req, req.size, target))
                    }
                } catch (_: Exception) {
                    // Unreachable / DNS failure for one STUN server does not block others.
                }
            }, "PangduStunSend").apply {
                isDaemon = true
                start()
            }
            senderThreads.add(t)
        }

        val totalExpected = pendingByTx.size
        if (totalExpected == 0) return emptyList()

        val observed = LinkedHashSet<String>()
        val respondedTx = HashSet<String>()
        val buf = ByteArray(1500)
        var resent = false
        val resendAtMs = System.nanoTime() / 1_000_000L + (effectiveTimeout / 2).coerceAtLeast(150)

        try {
            // Early-return once >=2 distinct STUN servers respond (~60ms domestic RTT) instead of stalling on blocked ports!
            while (respondedTx.size < totalExpected && respondedTx.size < 2) {
                val now = System.nanoTime() / 1_000_000L
                val remaining = deadlineMs - now
                if (remaining <= 0L) break

                if (!resent && now >= resendAtMs) {
                    resent = true
                    for ((req, target) in resolvedTargets) {
                        runCatching {
                            if (!socket.isClosed) socket.send(DatagramPacket(req, req.size, target))
                        }
                    }
                }

                socket.soTimeout = remaining.coerceIn(1L, 80L).toInt()
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }

                val parsed = parseBindingResponse(buf, pkt.length) ?: continue
                val txKey = bytesToHex(parsed.txId)
                if (pendingByTx.containsKey(txKey)) {
                    respondedTx.add(txKey)
                    if (parsed.port in 1..65535) {
                        observed.add(parsed.addressString)
                    }
                }
            }
        } finally {
            finished.set(true)
            runCatching { if (!socket.isClosed) socket.soTimeout = 0 }
        }
        // Sort same-IP observed ports DESCENDING so the freshest/highest Symmetric-NAT port is always anchor #1!
        return observed.sortedWith { a, b ->
            val pa = UdpPuncher.parseEndpoint(a)
            val pb = UdpPuncher.parseEndpoint(b)
            if (pa != null && pb != null && pa.first == pb.first) pb.second.compareTo(pa.second) else 0
        }
    }

    private fun parseXorMappedAddress(
        buf: ByteArray,
        offset: Int,
        len: Int,
        magicBytes: ByteArray,
        txId: ByteArray
    ): Pair<String, Int>? {
        if (len < 4) return null
        val family = buf[offset + 1].toInt() and 0xFF
        val xPort = readU16BE(buf, offset + 2)
        val port = xPort xor (MAGIC_COOKIE ushr 16)
        return when (family) {
            FAMILY_IPV4 -> {
                if (len < 8) return null
                val ip = ByteArray(4)
                for (i in 0 until 4) {
                    ip[i] = (buf[offset + 4 + i].toInt() xor magicBytes[i].toInt()).toByte()
                }
                val host = "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
                host to port
            }
            FAMILY_IPV6 -> {
                if (len < 20) return null
                val xorKey = ByteArray(16)
                System.arraycopy(magicBytes, 0, xorKey, 0, 4)
                System.arraycopy(txId, 0, xorKey, 4, 12)
                val ip = ByteArray(16)
                for (i in 0 until 16) {
                    ip[i] = (buf[offset + 4 + i].toInt() xor xorKey[i].toInt()).toByte()
                }
                val host = runCatching { InetAddress.getByAddress(ip).hostAddress }.getOrNull() ?: return null
                host to port
            }
            else -> null
        }
    }

    private fun parseMappedAddress(buf: ByteArray, offset: Int, len: Int): Pair<String, Int>? {
        if (len < 4) return null
        val family = buf[offset + 1].toInt() and 0xFF
        val port = readU16BE(buf, offset + 2)
        return when (family) {
            FAMILY_IPV4 -> {
                if (len < 8) return null
                val host = "${buf[offset + 4].toInt() and 0xFF}.${buf[offset + 5].toInt() and 0xFF}." +
                    "${buf[offset + 6].toInt() and 0xFF}.${buf[offset + 7].toInt() and 0xFF}"
                host to port
            }
            FAMILY_IPV6 -> {
                if (len < 20) return null
                val ip = buf.copyOfRange(offset + 4, offset + 20)
                val host = runCatching { InetAddress.getByAddress(ip).hostAddress }.getOrNull() ?: return null
                host to port
            }
            else -> null
        }
    }

    private fun magicCookieBytes(): ByteArray = byteArrayOf(
        ((MAGIC_COOKIE ushr 24) and 0xFF).toByte(),
        ((MAGIC_COOKIE ushr 16) and 0xFF).toByte(),
        ((MAGIC_COOKIE ushr 8) and 0xFF).toByte(),
        (MAGIC_COOKIE and 0xFF).toByte()
    )

    private fun writeU16BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun readU16BE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun writeU32BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readU32BEInt(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

/**
 * Simultaneous UDP hole puncher matching `pangdu-stream-host` (`PDSP1|<sessionId>` / `PDSP1-ACK|<sessionId>`).
 * Supports `±12` linear port spray and dynamically arriving host `pubUdpAddrs` during the punch window.
 */
object UdpPuncher {
    const val PROBE_PREFIX: String = "PDSP1|"
    const val ACK_PREFIX: String = "PDSP1-ACK|"
    const val DEFAULT_SPRAY_RANGE: Int = 48
    private const val MAX_BACKWARD_SPRAY: Int = 8
    const val DEFAULT_INTERVAL_MS: Int = 60
    const val DEFAULT_TIMEOUT_MS: Int = 2200

    fun probePacket(sessionId: String): ByteArray =
        (PROBE_PREFIX + sessionId).toByteArray(Charsets.UTF_8)

    fun ackPacket(sessionId: String): ByteArray =
        (ACK_PREFIX + sessionId).toByteArray(Charsets.UTF_8)

    fun isPunchControlPacket(buf: ByteArray, length: Int = buf.size): Boolean {
        if (length < PROBE_PREFIX.length) return false
        return startsWithAscii(buf, length, PROBE_PREFIX) || startsWithAscii(buf, length, ACK_PREFIX)
    }

    /**
     * Expands each `"ip:port"` candidate with linear `±[sprayRange]` port spray (exact port first, deduplicated).
     */
    fun expandTargets(
        candidates: Collection<String>,
        sprayRange: Int = DEFAULT_SPRAY_RANGE
    ): List<InetSocketAddress> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<InetSocketAddress>()
        val clampedSpray = sprayRange.coerceIn(0, 64)

        fun addTarget(addr: InetAddress, hostKey: String, port: Int) {
            if (port !in 1..65535) return
            val key = "$hostKey:$port"
            if (seen.add(key)) {
                out.add(InetSocketAddress(addr, port))
            }
        }

        for (raw in candidates) {
            val parsed = parseEndpoint(raw) ?: continue
            val inet = runCatching { InetAddress.getByName(parsed.first) }.getOrNull() ?: continue
            val hostKey = inet.hostAddress ?: parsed.first
            val basePort = parsed.second
            addTarget(inet, hostKey, basePort)
            val backMax = minOf(clampedSpray, MAX_BACKWARD_SPRAY)
            for (d in 1..clampedSpray) {
                addTarget(inet, hostKey, basePort + d)
                if (d <= backMax) {
                    addTarget(inet, hostKey, basePort - d)
                }
            }
        }
        return out
    }

    /**
     * Runs simultaneous bidirectional UDP hole punching on [socket].
     *
     * New candidate strings added to [liveCandidates] (e.g. from signaling `punch_info`) are
     * automatically expanded with `±[sprayRange]` and sprayed on the very next round.
     * Returns the first verified peer [InetSocketAddress], or `null` on timeout/cancellation.
     */
    fun punch(
        socket: DatagramSocket,
        sessionId: String,
        initialCandidates: Collection<String> = emptyList(),
        liveCandidates: CopyOnWriteArrayList<String>? = null,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        intervalMs: Int = DEFAULT_INTERVAL_MS,
        sprayRange: Int = DEFAULT_SPRAY_RANGE,
        noMoreLiveCandidates: AtomicBoolean? = null,
        cancelled: AtomicBoolean? = null
    ): InetSocketAddress? {
        val trimmedSession = sessionId.trim()
        if (trimmedSession.isEmpty()) return null

        val probeBytes = probePacket(trimmedSession)
        val ackBytes = ackPacket(trimmedSession)
        val processedRaw = HashSet<String>()
        val seenExpanded = HashSet<String>()
        val targets = ArrayList<InetSocketAddress>()

        fun absorbCandidate(raw: String) {
            val cleaned = raw.trim()
            if (cleaned.isEmpty() || !processedRaw.add(cleaned)) return
            for (expanded in expandTargets(listOf(cleaned), sprayRange)) {
                val key = "${expanded.address.hostAddress}:${expanded.port}"
                if (seenExpanded.add(key)) {
                    targets.add(expanded)
                }
            }
        }

        initialCandidates.forEach(::absorbCandidate)

        val effectiveTimeout = timeoutMs.coerceIn(200, 15_000)
        val effectiveInterval = intervalMs.coerceIn(20, 500)
        val deadlineMs = monotonicMs() + effectiveTimeout
        var nextSendMs = 0L
        val rxBuf = ByteArray(512)

        try {
            while (cancelled?.get() != true && !socket.isClosed) {
                liveCandidates?.forEach(::absorbCandidate)

                val now = monotonicMs()
                val remaining = deadlineMs - now
                if (remaining <= 0L) return null

                // Fast exit when signaling has ended and neither side supplied any UDP endpoints.
                if (targets.isEmpty() && noMoreLiveCandidates?.get() == true && liveCandidates.isNullOrEmpty()) {
                    return null
                }

                if (now >= nextSendMs) {
                    if (targets.isNotEmpty()) {
                        for (dst in targets) {
                            runCatching {
                                socket.send(DatagramPacket(probeBytes, probeBytes.size, dst))
                            }
                        }
                    }
                    nextSendMs = now + effectiveInterval
                }

                val waitMs = minOf(remaining, (nextSendMs - monotonicMs()).coerceAtLeast(1L))
                    .coerceIn(1L, effectiveInterval.toLong())
                socket.soTimeout = waitMs.toInt()
                val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                try {
                    socket.receive(rxPkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    return null
                }

                val len = rxPkt.length
                val isProbe = bytesEqualRange(rxBuf, len, probeBytes)
                val isAck = !isProbe && bytesEqualRange(rxBuf, len, ackBytes)
                if (isProbe || isAck) {
                    val peer = InetSocketAddress(rxPkt.address, rxPkt.port)
                    // Send 4 redundant ACKs so peer exits immediately even under packet loss.
                    repeat(4) {
                        runCatching {
                            socket.send(DatagramPacket(ackBytes, ackBytes.size, peer))
                        }
                    }
                    return peer
                }
            }
            return null
        } finally {
            runCatching { if (!socket.isClosed) socket.soTimeout = 0 }
        }
    }

    data class MultiPunchResult(
        val socket: DatagramSocket,
        val peer: InetSocketAddress
    )

    /**
     * Pangdu Asymmetric Cross-Trajectory + Multi-Socket Birthday-Paradox IPv4 UDP Hole-Puncher
     * (wire-identical counterpart to Go `netutil.PunchUDPMulti`).
     *
     * - Client (`role = "client"`) sweeps DESCENDING while Host (`role = "host"`) sweeps ASCENDING
     *   with a 2-pass parity-flip (+1), mathematically forcing crossing collisions on linear upward
     *   Symmetric <-> Symmetric NATs (where two ascending sprayers can never intersect).
     * - Opens up to [auxSocketCount] additional local UDP sockets (default 47 -> 48 total) probing
     *   the peer's exact anchor + random high-port probes (Birthday Paradox for Cone <-> Random-Symmetric).
     * - On success: returns `MultiPunchResult(winningSocket, peer)` and closes all losing sockets cleanly.
     * - On failure/timeout: closes ONLY auxiliary sockets; caller retains ownership of [primarySocket].
     */
    fun punchMulti(
        primarySocket: DatagramSocket,
        sessionId: String,
        role: String = "client",
        initialCandidates: Collection<String> = emptyList(),
        liveCandidates: CopyOnWriteArrayList<String>? = null,
        auxSocketFactory: (() -> DatagramSocket?)? = null,
        auxSocketCount: Int = 127,
        timeoutMs: Int = 4200,
        linearSpan: Int = 220,
        randomBurst: Int = 512,
        noMoreLiveCandidates: AtomicBoolean? = null,
        cancelled: AtomicBoolean? = null
    ): MultiPunchResult? {
        val trimmedSession = sessionId.trim()
        if (trimmedSession.isEmpty()) return null

        val probeBytes = probePacket(trimmedSession)
        val ackBytes = ackPacket(trimmedSession)
        val isHost = !role.equals("client", ignoreCase = true)
        val effectiveAux = auxSocketCount.coerceIn(0, 255)
        val effectiveSpan = linearSpan.coerceIn(16, 320)
        val effectiveRand = randomBurst.coerceIn(0, 1024)
        val effectiveTimeout = timeoutMs.coerceIn(300, 15_000)

        val sockets = ArrayList<DatagramSocket>(1 + effectiveAux)
        sockets.add(primarySocket)
        val factory = auxSocketFactory ?: {
            val localAddr = primarySocket.localAddress
            if (localAddr != null && !localAddr.isAnyLocalAddress) {
                runCatching { DatagramSocket(0, localAddr) }.getOrNull() ?: runCatching { DatagramSocket(0) }.getOrNull()
            } else {
                runCatching { DatagramSocket(0) }.getOrNull()
            }
        }
        for (i in 0 until effectiveAux) {
            val s = runCatching { factory() }.getOrNull() ?: break
            sockets.add(s)
        }

        // Guard against self-punching on loopback / hairpin NAT (never send to or accept packets from our own sockets!).
        val ownPorts = HashSet<Int>(sockets.size * 2)
        val ownAddrs = HashSet<String>(sockets.size * 2)
        for (s in sockets) {
            val lp = s.localPort
            if (lp > 0) ownPorts.add(lp)
            val la = s.localAddress?.hostAddress
            if (la != null && lp > 0) ownAddrs.add("$la:$lp")
        }
        fun isOwnEndpoint(addr: InetAddress?, port: Int): Boolean {
            if (addr == null || port !in ownPorts) return false
            if (addr.isLoopbackAddress) return true
            val h = addr.hostAddress ?: return false
            return ownAddrs.contains("$h:$port")
        }

        val won = AtomicBoolean(false)
        val stopAll = AtomicBoolean(false)
        val winnerRef = java.util.concurrent.atomic.AtomicReference<Pair<Int, InetSocketAddress>?>(null)
        val winLatch = java.util.concurrent.CountDownLatch(1)

        // Spawn a lightweight reader per socket so whichever socket gets the first hit wins immediately!
        val readerThreads = ArrayList<Thread>(sockets.size)
        for (idx in sockets.indices) {
            val sock = sockets[idx]
            val t = Thread({
                val rxBuf = ByteArray(256)
                val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                try {
                    while (!stopAll.get() && !won.get() && cancelled?.get() != true && !sock.isClosed) {
                        sock.soTimeout = 80
                        // CRITICAL: Java DatagramSocket.receive() mutates rxPkt.length to the previous packet's length!
                        // Always reset to full buffer size so a 22-byte PROBE never truncates a 26-byte ACK!
                        rxPkt.setLength(rxBuf.size)
                        try {
                            sock.receive(rxPkt)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (_: IOException) {
                            break
                        }
                        if (isOwnEndpoint(rxPkt.address, rxPkt.port)) {
                            continue
                        }
                        val len = rxPkt.length
                        val isProbe = bytesEqualRange(rxBuf, len, probeBytes)
                        val isAck = !isProbe && bytesEqualRange(rxBuf, len, ackBytes)
                        if (isProbe || isAck) {
                            val peer = InetSocketAddress(rxPkt.address, rxPkt.port)
                            if (isHost && isProbe && sockets.size > 1) {
                                // Host advertises this exact socket via ACK without closing other sockets yet,
                                // letting Client confirm the exact winning (HostSock, ClientSock) pair!
                                repeat(4) {
                                    runCatching { sock.send(DatagramPacket(ackBytes, ackBytes.size, peer)) }
                                }
                                continue
                            }
                            val ackCount = if (isHost) 2 else 6
                            if (winnerRef.compareAndSet(null, idx to peer)) {
                                repeat(ackCount) {
                                    runCatching { sock.send(DatagramPacket(ackBytes, ackBytes.size, peer)) }
                                }
                                won.set(true)
                                stopAll.set(true)
                                winLatch.countDown()
                                return@Thread
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }, "PangduMultiPunchRx-$idx").apply {
                isDaemon = true
                start()
            }
            readerThreads.add(t)
        }

        // Sender thread: absorbs live candidates (recording ALL observed ports per IPv4 + symmetric-NAT stride)
        // and executes Tailscale-grade Waves 0..3 (UPnP exact -> stride-aligned -> cross-sweep -> Birthday Matrix).
        val senderThread = Thread({
            val rng = java.util.Random()
            class PeerTrack(val ip: InetAddress, val ports: LinkedHashSet<Int>, var maxPort: Int, var stride: Int = 0)
            val trackByIp = LinkedHashMap<String, PeerTrack>()
            val builtFor = HashMap<String, List<Pair<Int, InetSocketAddress>>>()

            fun absorb(raw: String) {
                val ep = parseEndpoint(raw) ?: return
                if (ep.first.contains(':')) return // IPv4 only for multi-socket symmetric punch
                val inet = runCatching { InetAddress.getByName(ep.first) }.getOrNull() ?: return
                val ipKey = inet.hostAddress ?: ep.first
                val tr = trackByIp[ipKey]
                if (tr == null) {
                    trackByIp[ipKey] = PeerTrack(inet, linkedSetOf(ep.second), ep.second)
                } else {
                    if (tr.ports.add(ep.second)) {
                        var minDiff = 0
                        for (p in tr.ports) {
                            val d = kotlin.math.abs(p - ep.second)
                            if (d > 0 && (minDiff == 0 || d < minDiff)) minDiff = d
                        }
                        if (minDiff in 2..64) tr.stride = minDiff
                    }
                    if (ep.second > tr.maxPort) tr.maxPort = ep.second
                }
            }

            fun buildSchedule(ip: InetAddress, basePort: Int, stride: Int, knownPorts: Collection<Int>): List<Pair<Int, InetSocketAddress>> {
                val ops = ArrayList<Pair<Int, InetSocketAddress>>(effectiveSpan * 2 + sockets.size * 4 + effectiveRand + 96)
                fun addOp(sIdx: Int, port: Int) {
                    if (port in 1..65535 && sIdx in sockets.indices && !isOwnEndpoint(ip, port)) {
                        ops.add(sIdx to InetSocketAddress(ip, port))
                    }
                }

                // Wave 0: exact observed ports (UPnP mapped port & STUN ports -> instant 20ms hit!)
                addOp(0, basePort)
                for (kp in knownPorts) {
                    if (kp != basePort) addOp(0, kp)
                }

                // Wave 0.5: Observed Symmetric-NAT Stride-Aligned Burst (e.g. +2, +4, +8 step NATs!)
                if (stride in 2..64) {
                    for (k in 1..48) {
                        val p = basePort + k * stride
                        addOp(0, p)
                        addOp(0, p + 1)
                        addOp(0, p - 1)
                    }
                }

                // Wave 1: Anti-Parallel Dense Cross on sock[0]
                if (isHost) {
                    for (d in 1..effectiveSpan) addOp(0, basePort + d)
                } else {
                    for (d in (effectiveSpan + 32) downTo 1) addOp(0, basePort + d)
                }

                // Wave 2: Parity-Flipped Second Cross on sock[1] (+1 shift kills mod-2 miss!)
                if (sockets.size >= 3) {
                    if (isHost) {
                        addOp(2, basePort)
                        for (d in (effectiveSpan + 1)..(effectiveSpan * 2 + 40)) addOp(1, basePort + d)
                    } else {
                        for (d in (effectiveSpan * 2 + 100) downTo (effectiveSpan + 1)) addOp(1, basePort + d)
                    }
                }

                // Backward safety (-1..-8) on sock[0]
                for (d in 1..MAX_BACKWARD_SPRAY) addOp(0, basePort - d)

                // Wave 3: True Tailscale-Grade Multi-Socket Birthday-Paradox Matrix!
                // Every aux socket opens holes to basePort AND 3 distinct random high ports while sock[0] blasts effectiveRand!
                for (s in 1 until sockets.size) {
                    addOp(s, basePort)
                    repeat(3) { addOp(s, 10000 + rng.nextInt(55000)) }
                }
                for (i in 0 until effectiveRand) {
                    addOp(0, 10000 + rng.nextInt(55000))
                }
                return ops
            }

            initialCandidates.forEach(::absorb)
            val deadlineMs = monotonicMs() + effectiveTimeout
            var round = 0
            while (!stopAll.get() && !won.get() && cancelled?.get() != true && monotonicMs() < deadlineMs) {
                liveCandidates?.forEach(::absorb)
                if (trackByIp.isEmpty()) {
                    if (noMoreLiveCandidates?.get() == true && liveCandidates.isNullOrEmpty()) break
                    try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                    continue
                }

                val snap = trackByIp.values.toList()
                for (tr in snap) {
                    val key = "${tr.ip.hostAddress}:${tr.maxPort}:${tr.stride}:${tr.ports.size}"
                    val ops = builtFor.getOrPut(key) { buildSchedule(tr.ip, tr.maxPort, tr.stride, tr.ports) }
                    for (i in ops.indices) {
                        if (stopAll.get() || won.get() || cancelled?.get() == true || monotonicMs() >= deadlineMs) break
                        val (sIdx, dst) = ops[i]
                        runCatching { sockets[sIdx].send(DatagramPacket(probeBytes, probeBytes.size, dst)) }
                        if ((i + 1) % 48 == 0) {
                            try { Thread.sleep(2L) } catch (_: InterruptedException) { break }
                        }
                    }
                    if (round > 0 && effectiveRand > 0) {
                        for (i in 0 until 192) {
                            if (stopAll.get() || won.get() || cancelled?.get() == true || monotonicMs() >= deadlineMs) break
                            val sIdx = if (i % 2 == 1 && sockets.size > 1) 1 + (i % (sockets.size - 1)) else 0
                            val p = 10000 + rng.nextInt(55000)
                            runCatching { sockets[sIdx].send(DatagramPacket(probeBytes, probeBytes.size, InetSocketAddress(tr.ip, p))) }
                            if ((i + 1) % 48 == 0) {
                                try { Thread.sleep(2L) } catch (_: InterruptedException) { break }
                            }
                        }
                    }
                }
                round++
                val sleepMs = minOf(160L, (deadlineMs - monotonicMs()).coerceAtLeast(0L))
                if (sleepMs > 0L && !stopAll.get() && !won.get()) {
                    try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
                }
            }
            winLatch.countDown()
        }, "PangduMultiPunchTx").apply {
            isDaemon = true
            start()
        }

        try {
            val deadlineMs = monotonicMs() + effectiveTimeout
            while (!won.get() && cancelled?.get() != true) {
                val rem = deadlineMs - monotonicMs()
                if (rem <= 0L) break
                if (winLatch.await(minOf(rem, 80L), java.util.concurrent.TimeUnit.MILLISECONDS)) break
            }
        } catch (_: InterruptedException) {
        } finally {
            stopAll.set(true)
            senderThread.interrupt()
            runCatching { senderThread.join(150L) }
            val chosen = winnerRef.get()
            // Close all losing sockets immediately to unblock any waiting reader threads!
            for (i in sockets.indices) {
                if (chosen != null) {
                    if (i != chosen.first) runCatching { sockets[i].close() }
                } else {
                    if (i != 0) runCatching { sockets[i].close() }
                }
            }
            readerThreads.forEach { runCatching { it.join(120L) } }
        }

        val chosen = winnerRef.get()
        if (chosen != null && chosen.first in sockets.indices) {
            val winSock = sockets[chosen.first]
            runCatching { if (!winSock.isClosed) winSock.soTimeout = 0 }
            runCatching { winSock.receiveBufferSize = 512 * 1024 }
            runCatching { winSock.sendBufferSize = 256 * 1024 }
            return MultiPunchResult(winSock, chosen.second)
        }

        runCatching { if (!primarySocket.isClosed) primarySocket.soTimeout = 0 }
        return null
    }

    internal fun parseEndpoint(raw: String): Pair<String, Int>? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("[")) {
            val endBracket = s.indexOf(']')
            if (endBracket <= 1 || endBracket + 2 > s.length || s[endBracket + 1] != ':') return null
            val host = s.substring(1, endBracket).trim()
            val port = s.substring(endBracket + 2).trim().toIntOrNull() ?: return null
            return if (host.isNotEmpty() && port in 1..65535) host to port else null
        }
        val colon = s.lastIndexOf(':')
        if (colon <= 0 || colon >= s.length - 1 || s.indexOf(':') != colon) return null
        val host = s.substring(0, colon).trim()
        val port = s.substring(colon + 1).trim().toIntOrNull() ?: return null
        return if (host.isNotEmpty() && port in 1..65535) host to port else null
    }

    private fun startsWithAscii(buf: ByteArray, length: Int, prefix: String): Boolean {
        if (length < prefix.length) return false
        for (i in prefix.indices) {
            if (buf[i].toInt() != prefix[i].code) return false
        }
        return true
    }

    private fun bytesEqualRange(buf: ByteArray, length: Int, expected: ByteArray): Boolean {
        if (length != expected.size) return false
        for (i in expected.indices) {
            if (buf[i] != expected[i]) return false
        }
        return true
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
}

/**
 * Wire-level `PDU1` packet model & 14-byte big-endian codec matching Go `pkg/netutil/udpconn.go`:
 * - `[0..3]`: ASCII `"PDU1"` (`0x50, 0x44, 0x55, 0x31`)
 * - `[4]`: `pktType` (`1=DATA`, `2=ACK`, `3=PING`, `4=PONG`, `5=CLOSE`)
 * - `[5]`: `flags` (`0`)
 * - `[6..9]`: `seq` (`uint32 BE`)
 * - `[10..13]`: `sackMask` (`uint32 BE`)
 * - `[14..]`: payload (`1..1180` bytes for `DATA`; empty for others)
 */
data class Pdu1Packet(
    val type: Byte,
    val flags: Byte = 0,
    val seq: Long,
    val sackMask: Int = 0,
    val payload: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Pdu1Packet) return false
        return type == other.type &&
            flags == other.flags &&
            seq == other.seq &&
            sackMask == other.sackMask &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = type.toInt()
        r = 31 * r + flags.toInt()
        r = 31 * r + seq.hashCode()
        r = 31 * r + sackMask
        r = 31 * r + payload.contentHashCode()
        return r
    }

    companion object {
        const val HEADER_SIZE: Int = 14
        const val MAX_DATA_PAYLOAD: Int = 1180

        const val MAGIC_0: Byte = 0x50 // 'P'
        const val MAGIC_1: Byte = 0x44 // 'D'
        const val MAGIC_2: Byte = 0x55 // 'U'
        const val MAGIC_3: Byte = 0x31 // '1'

        const val PKT_DATA: Byte = 1
        const val PKT_ACK: Byte = 2
        const val PKT_PING: Byte = 3
        const val PKT_PONG: Byte = 4
        const val PKT_CLOSE: Byte = 5
        const val PKT_FEC: Byte = 6

        fun encode(pkt: Pdu1Packet): ByteArray =
            encode(pkt.type, pkt.flags, pkt.seq, pkt.sackMask, pkt.payload, 0, pkt.payload.size)

        fun encode(
            type: Byte,
            flags: Byte = 0,
            seq: Long,
            sackMask: Int = 0,
            payload: ByteArray = ByteArray(0),
            payloadOffset: Int = 0,
            payloadLength: Int = payload.size
        ): ByteArray {
            if (type == PKT_DATA || type == PKT_FEC) {
                require(payloadLength in 1..MAX_DATA_PAYLOAD) {
                    "PDU1 DATA/FEC payload length must be 1..$MAX_DATA_PAYLOAD, got $payloadLength"
                }
            } else {
                require(payloadLength == 0) {
                    "PDU1 control packet type=$type must have empty payload, got $payloadLength"
                }
            }
            val out = ByteArray(HEADER_SIZE + payloadLength)
            out[0] = MAGIC_0
            out[1] = MAGIC_1
            out[2] = MAGIC_2
            out[3] = MAGIC_3
            out[4] = type
            out[5] = flags
            writeUInt32BE(out, 6, seq)
            writeInt32BE(out, 10, sackMask)
            if (payloadLength > 0) {
                System.arraycopy(payload, payloadOffset, out, HEADER_SIZE, payloadLength)
            }
            return out
        }

        fun decode(buf: ByteArray, length: Int = buf.size): Pdu1Packet? {
            if (length < HEADER_SIZE || length > buf.size) return null
            if (buf[0] != MAGIC_0 || buf[1] != MAGIC_1 || buf[2] != MAGIC_2 || buf[3] != MAGIC_3) {
                return null
            }
            val type = buf[4]
            val flags = buf[5]
            val seq = readUInt32BE(buf, 6)
            val sackMask = readInt32BE(buf, 10)
            val payloadLen = length - HEADER_SIZE
            when (type) {
                PKT_DATA -> {
                    if (payloadLen !in 1..MAX_DATA_PAYLOAD || seq <= 0L) return null
                }
                PKT_FEC -> {
                    val groupSize = flags.toInt() and 0xFF
                    if (payloadLen !in 1..MAX_DATA_PAYLOAD || seq <= 0L || groupSize !in 2..8) return null
                }
                PKT_ACK, PKT_PING, PKT_PONG, PKT_CLOSE -> {
                    if (payloadLen != 0) return null
                }
                else -> return null
            }
            val payload = if (payloadLen > 0) buf.copyOfRange(HEADER_SIZE, length) else ByteArray(0)
            return Pdu1Packet(type = type, flags = flags, seq = seq, sackMask = sackMask, payload = payload)
        }

        private fun writeUInt32BE(buf: ByteArray, offset: Int, value: Long) {
            buf[offset] = ((value ushr 24) and 0xFFL).toByte()
            buf[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
            buf[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
            buf[offset + 3] = (value and 0xFFL).toByte()
        }

        private fun readUInt32BE(buf: ByteArray, offset: Int): Long =
            ((buf[offset].toLong() and 0xFFL) shl 24) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
                (buf[offset + 3].toLong() and 0xFFL)

        private fun writeInt32BE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = ((value ushr 24) and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 3] = (value and 0xFF).toByte()
        }

        private fun readInt32BE(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)
    }
}

/**
 * Stateless 21-byte `PDUR` UDP Blind Relay codec matching Go `pkg/netutil/udpconn.go`:
 * - `[0..3]`: ASCII `"PDUR"`
 * - `[4..19]`: 16-byte binary relay token (first 32 hex chars of signaling `relayToken`)
 * - `[20]`: role (`1=Host`, `2=Client`, `3=Ready`)
 * - `[21..]`: raw `PDU1` packet (or empty for registration/keepalive ping)
 */
object PdurRelayCodec {
    const val HEADER_SIZE: Int = 21
    const val MAGIC_0: Byte = 0x50 // 'P'
    const val MAGIC_1: Byte = 0x44 // 'D'
    const val MAGIC_2: Byte = 0x55 // 'U'
    const val MAGIC_3: Byte = 0x52 // 'R'

    const val ROLE_HOST: Byte = 1
    const val ROLE_CLIENT: Byte = 2
    const val ROLE_READY: Byte = 3

    fun parseToken16(hexToken: String): ByteArray? {
        val clean = hexToken.trim()
        if (clean.length < 32) return null
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun encode(token16: ByteArray, role: Byte, inner: ByteArray = ByteArray(0)): ByteArray {
        require(token16.size == 16)
        val out = ByteArray(HEADER_SIZE + inner.size)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = MAGIC_2
        out[3] = MAGIC_3
        System.arraycopy(token16, 0, out, 4, 16)
        out[20] = role
        if (inner.isNotEmpty()) {
            System.arraycopy(inner, 0, out, HEADER_SIZE, inner.size)
        }
        return out
    }

    fun matchesToken(buf: ByteArray, length: Int, token16: ByteArray): Boolean {
        if (length < HEADER_SIZE || token16.size != 16) return false
        if (buf[0] != MAGIC_0 || buf[1] != MAGIC_1 || buf[2] != MAGIC_2 || buf[3] != MAGIC_3) return false
        for (i in 0 until 16) {
            if (buf[4 + i] != token16[i]) return false
        }
        return true
    }

    /**
     * Registers on a stateless PDUR UDP blind relay and waits for `ROLE_READY (3)` or peer's first wrapped `PDU1` packet.
     */
    fun dialRelay(
        socket: DatagramSocket,
        relayAddr: InetSocketAddress,
        hexToken: String,
        role: Byte = ROLE_CLIENT,
        waitTimeoutMs: Int = 3500,
        upgradeSessionId: String = "",
        upgradePeers: List<String> = emptyList(),
        onRouteUpgraded: ((InetSocketAddress) -> Unit)? = null
    ): Pds1UdpTunnel? {
        val token16 = parseToken16(hexToken) ?: return null
        val regPkt = encode(token16, role)
        val deadlineMs = System.nanoTime() / 1_000_000L + waitTimeoutMs.coerceIn(500, 15_000)
        var nextPingMs = 0L
        val buf = ByteArray(2048)
        val prefetched = ArrayList<ByteArray>(2)

        try {
            while (!socket.isClosed) {
                val now = System.nanoTime() / 1_000_000L
                val remaining = deadlineMs - now
                if (remaining <= 0L) return null
                if (now >= nextPingMs) {
                    runCatching { socket.send(DatagramPacket(regPkt, regPkt.size, relayAddr)) }
                    nextPingMs = now + 60L
                }
                val waitMs = minOf(remaining, (nextPingMs - System.nanoTime() / 1_000_000L).coerceAtLeast(1L))
                    .coerceIn(1L, 60L)
                socket.soTimeout = waitMs.toInt()
                val rx = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(rx)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    return null
                }
                if (rx.port != relayAddr.port || rx.address != relayAddr.address) continue
                if (!matchesToken(buf, rx.length, token16)) continue
                if (rx.length == HEADER_SIZE) {
                    if (buf[20] == ROLE_READY) break
                    continue
                }
                prefetched.add(buf.copyOfRange(HEADER_SIZE, rx.length))
                break
            }
        } finally {
            runCatching { if (!socket.isClosed) socket.soTimeout = 0 }
        }

        return Pds1UdpTunnel(
            socket = socket,
            peerAddr = relayAddr,
            relayToken16 = token16,
            relayRole = role,
            upgradeSessionId = upgradeSessionId,
            upgradePeerCandidates = upgradePeers,
            onRouteUpgraded = onRouteUpgraded,
            prefetchedPdu1 = prefetched
        )
    }
}

/**
 * `PDU1` v2 Reliable + Inline XOR-FEC UDP Stream Tunnel wire-compatible with Go `pkg/netutil/udpconn.go`.
 *
 * Features:
 * - 14-byte big-endian `PDU1` framing (`DATA`, `ACK` with 32-bit `sackMask`, `PING`, `PONG`, `CLOSE`, `FEC`)
 * - High-BDP sliding send window (`256` packets max in-flight) with cumulative ACK + 32-bit SACK + fast retransmit
 * - Inline Block XOR-FEC (`K=4`, `PKT_FEC=6`, 12ms flush) for 0ms single-packet-loss recovery on WAN/5G
 * - Optional 21-byte `PDUR` stateless UDP blind relay envelope + seamless mid-stream Relay -> Direct P2P hot-upgrade
 */
class Pds1UdpTunnel(
    private val socket: DatagramSocket,
    peerAddr: InetSocketAddress,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val keepaliveIntervalMs: Long = DEFAULT_KEEPALIVE_INTERVAL_MS,
    private val relayToken16: ByteArray? = null,
    private val relayRole: Byte = PdurRelayCodec.ROLE_CLIENT,
    private val upgradeSessionId: String = "",
    private val upgradePeerCandidates: List<String> = emptyList(),
    private val onRouteUpgraded: ((InetSocketAddress) -> Unit)? = null,
    prefetchedPdu1: List<ByteArray> = emptyList(),
    private val disableFec: Boolean = false
) : Closeable {
    private data class SentPacket(
        val seq: Long,
        val wireBytes: ByteArray,
        val firstSentMs: Long,
        var lastSentMs: Long,
        var retransmits: Int = 0,
        var sacked: Boolean = false
    )

    private data class FecGroup(
        val baseSeq: Long,
        val groupSize: Int,
        val xorLen: Int,
        val xorPayload: ByteArray,
        val receivedAtMs: Long
    )

    private val routeLock = Any()
    private val relayAddr: InetSocketAddress? = if (relayToken16 != null) peerAddr else null
    @Volatile
    private var directPeerAddr: InetSocketAddress? = if (relayToken16 == null) peerAddr else null
    @Volatile
    private var usingRelay: Boolean = relayToken16 != null
    @Volatile
    private var upgradedAtMs: Long = 0L

    val remoteEndpoint: String
        get() {
            val active = if (usingRelay) relayAddr else (directPeerAddr ?: relayAddr)
            return if (active != null) "${active.address.hostAddress ?: active.hostString}:${active.port}" else ""
        }

    val isUsingRelay: Boolean
        get() = usingRelay

    private val fecRecoveredCounter = AtomicLong(0L)
    val fecRecoveredCount: Long
        get() = fecRecoveredCounter.get()

    private val sendLock = Any()
    private val txLock = Object()
    private val rxLock = Any()
    private val streamLock = Object()

    private val closed = AtomicBoolean(false)
    @Volatile
    private var peerClosed = false
    @Volatile
    private var fatalError: IOException? = null
    @Volatile
    private var readTimeoutMs: Int = 0

    // TX state (guarded by txLock)
    private var nextSendSeq: Long = 1L
    private val unacked = LinkedHashMap<Long, SentPacket>(MAX_SEND_WINDOW * 2)
    private var srttMs: Double = 0.0
    private var rtoMs: Long = INITIAL_RTO_MS
    private var fecBaseSeq: Long = 0L
    private var fecCount: Int = 0
    private var fecXorLen: Int = 0
    private var fecXorBuf: ByteArray? = null
    private var fecStartedAtMs: Long = 0L

    // RX reorder + FEC state (guarded by rxLock)
    private var rcvNext: Long = 1L
    private val oooBuffer = HashMap<Long, ByteArray>()
    private val fecHistory = HashMap<Long, ByteArray>(FEC_HISTORY_WINDOW * 2)
    private val fecGroups = HashMap<Long, FecGroup>(MAX_FEC_GROUPS * 2)
    private var contiguousSinceLastAck: Int = 0
    private var pendingAckSinceMs: Long = 0L

    // Ordered stream delivery queue (guarded by streamLock)
    private val rxChunks = ArrayDeque<ByteArray>()
    private var currentChunk: ByteArray? = null
    private var currentOffset: Int = 0
    private var bufferedRxBytes: Int = 0

    // Keepalive / activity timestamps
    private val tunnelCreatedAtMs = monotonicMs()
    private val lastRxActivityMs = AtomicLong(tunnelCreatedAtMs)
    private val lastPingSentMs = AtomicLong(0L)
    private val pingSeqGen = AtomicInteger(0)
    private val lastPingId = AtomicInteger(0)
    private val startupProbeStage = AtomicInteger(0) // 0 -> +150ms, 1 -> +600ms, 2 -> regular 3s cadence
    private val recentPingRtts = IntArray(3)
    private var recentPingCount: Int = 0
    private var recentPingCursor: Int = 0

    val inputStream: InputStream = TunnelInputStream()
    val outputStream: OutputStream = TunnelOutputStream()

    private val rxThread: Thread
    private val maintThread: Thread
    private val upgradeThread: Thread?

    init {
        runCatching { socket.soTimeout = 0 }
        runCatching { socket.receiveBufferSize = 1024 * 1024 }
        runCatching { socket.sendBufferSize = 512 * 1024 }

        val initNow = monotonicMs()
        for (raw in prefetchedPdu1) {
            processPdu1Bytes(raw, raw.size, initNow)
        }

        // Do NOT fire PING synchronously at t=0 before the peer finishes setting up NewPds1UdpConn;
        // maintLoop schedules clean startup probes at +150ms and +600ms to prevent first-packet spike pollution!
        rxThread = Thread(::rxLoop, "PangduPdu1Rx").apply {
            isDaemon = true
            start()
        }
        maintThread = Thread(::maintLoop, "PangduPdu1Maint").apply {
            isDaemon = true
            start()
        }
        upgradeThread = if (usingRelay && upgradeSessionId.isNotBlank() && upgradePeerCandidates.isNotEmpty()) {
            Thread(::p2pUpgradeLoop, "PangduP2pUpgrade").apply {
                isDaemon = true
                start()
            }
        } else {
            null
        }
    }

    val isAlive: Boolean
        get() = !closed.get() && !peerClosed && !socket.isClosed

    fun currentRttMs(): Int {
        return synchronized(txLock) {
            when (recentPingCount) {
                0 -> if (srttMs > 0.0) srttMs.toInt().coerceAtLeast(1) else -1
                1 -> recentPingRtts[0].coerceAtLeast(1)
                2 -> minOf(recentPingRtts[0], recentPingRtts[1]).coerceAtLeast(1)
                else -> {
                    // Median of last 3 live PING/PONG RTTs — completely immune to single 5G spikes!
                    val a = recentPingRtts[0]
                    val b = recentPingRtts[1]
                    val c = recentPingRtts[2]
                    val med = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
                    med.coerceAtLeast(1)
                }
            }
        }
    }

    fun setSoTimeout(ms: Int) {
        readTimeoutMs = ms.coerceAtLeast(0)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closeWire = Pdu1Packet.encode(type = Pdu1Packet.PKT_CLOSE, seq = 0L, sackMask = 0)
        repeat(3) {
            runCatching { sendDatagram(closeWire) }
        }
        runCatching { socket.close() }
        synchronized(txLock) { txLock.notifyAll() }
        synchronized(streamLock) { streamLock.notifyAll() }
        rxThread.interrupt()
        maintThread.interrupt()
        upgradeThread?.interrupt()
    }

    private fun failTunnel(error: IOException) {
        if (fatalError == null) {
            fatalError = error
        }
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
        }
        synchronized(txLock) { txLock.notifyAll() }
        synchronized(streamLock) { streamLock.notifyAll() }
    }

    private fun sendDatagram(pduBytes: ByteArray) {
        val dst: InetSocketAddress
        val outBytes: ByteArray
        synchronized(routeLock) {
            if (usingRelay && relayAddr != null && relayToken16 != null) {
                dst = relayAddr
                outBytes = PdurRelayCodec.encode(relayToken16, relayRole, pduBytes)
            } else {
                dst = directPeerAddr ?: relayAddr ?: return
                outBytes = pduBytes
            }
        }
        synchronized(sendLock) {
            if (!socket.isClosed) {
                socket.send(DatagramPacket(outBytes, outBytes.size, dst))
            }
        }
    }

    private fun upgradeToDirectPeer(peer: InetSocketAddress) {
        var didUpgrade = false
        synchronized(routeLock) {
            if (usingRelay) {
                directPeerAddr = peer
                usingRelay = false
                upgradedAtMs = monotonicMs()
                didUpgrade = true
            }
        }
        if (didUpgrade) {
            onRouteUpgraded?.let { cb ->
                Thread({ runCatching { cb(peer) } }, "PangduUpgradeCb").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun p2pUpgradeLoop() {
        val probe = UdpPuncher.probePacket(upgradeSessionId)
        val coreTargets = UdpPuncher.expandTargets(upgradePeerCandidates, sprayRange = 8)
        if (coreTargets.isEmpty()) return
        val wideTargets = ArrayList<InetSocketAddress>()
        val baseIps = ArrayList<InetAddress>()
        val seenWide = HashSet<String>(coreTargets.map { "${it.address.hostAddress}:${it.port}" })
        val seenIp = HashSet<String>()
        for (raw in upgradePeerCandidates) {
            val ep = UdpPuncher.parseEndpoint(raw) ?: continue
            if (ep.first.contains(':')) continue
            val inet = runCatching { InetAddress.getByName(ep.first) }.getOrNull() ?: continue
            val ipKey = inet.hostAddress ?: ep.first
            if (seenIp.add(ipKey)) baseIps.add(inet)
            for (d in 9..48) {
                val p = ep.second + d
                if (p in 1..65535 && seenWide.add("$ipKey:$p")) {
                    wideTargets.add(InetSocketAddress(inet, p))
                }
            }
        }
        val rng = java.util.Random()
        val initialDelays = longArrayOf(2_000L, 6_000L, 12_000L, 20_000L)
        var cycle = 0
        // Tailscale-style continuous periodic DISCO hot-upgrade for the entire session lifetime while on relay!
        while (!closed.get() && !peerClosed && usingRelay) {
            val waitMs = if (cycle < initialDelays.size) initialDelays[cycle] else 25_000L
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                return
            }
            if (closed.get() || peerClosed || !usingRelay) return
            repeat(2) {
                if (closed.get() || peerClosed || !usingRelay) return
                for (dst in coreTargets) {
                    runCatching {
                        synchronized(sendLock) {
                            if (!socket.isClosed) socket.send(DatagramPacket(probe, probe.size, dst))
                        }
                    }
                }
                if (cycle >= 1) {
                    for (dst in wideTargets) {
                        runCatching {
                            synchronized(sendLock) {
                                if (!socket.isClosed) socket.send(DatagramPacket(probe, probe.size, dst))
                            }
                        }
                    }
                    for (ip in baseIps) {
                        repeat(24) {
                            val p = 10000 + rng.nextInt(55000)
                            runCatching {
                                synchronized(sendLock) {
                                    if (!socket.isClosed) socket.send(DatagramPacket(probe, probe.size, InetSocketAddress(ip, p)))
                                }
                            }
                        }
                    }
                }
                try {
                    Thread.sleep(65L)
                } catch (_: InterruptedException) {
                    return
                }
            }
            cycle++
        }
    }

    private fun sendAckNow() {
        val ackWire: ByteArray
        synchronized(rxLock) {
            val ackSeq = (rcvNext - 1L).coerceAtLeast(0L)
            var sackMask = 0
            for (i in 0 until 32) {
                if (oooBuffer.containsKey(ackSeq + 1L + i)) {
                    sackMask = sackMask or (1 shl i)
                }
            }
            contiguousSinceLastAck = 0
            pendingAckSinceMs = 0L
            ackWire = Pdu1Packet.encode(
                type = Pdu1Packet.PKT_ACK,
                flags = 0,
                seq = ackSeq,
                sackMask = sackMask
            )
        }
        runCatching { sendDatagram(ackWire) }
    }

    private fun rxLoop() {
        val buf = ByteArray(2048)
        while (!closed.get() && !socket.isClosed) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                socket.receive(pkt)
            } catch (_: IOException) {
                if (!closed.get()) {
                    failTunnel(IOException("PDU1 UDP socket closed"))
                }
                break
            }

            val len = pkt.length
            val now = monotonicMs()
            val curRelay = relayAddr
            val curTok = relayToken16

            // 1. Check PDUR-wrapped packet from our relay server (while on relay OR within 2s drain after upgrade).
            if (curRelay != null && curTok != null &&
                pkt.port == curRelay.port && pkt.address == curRelay.address &&
                PdurRelayCodec.matchesToken(buf, len, curTok)
            ) {
                if (!usingRelay && now - upgradedAtMs > 2_000L) continue
                if (len == PdurRelayCodec.HEADER_SIZE) {
                    lastRxActivityMs.set(now)
                    continue
                }
                val inner = buf.copyOfRange(PdurRelayCodec.HEADER_SIZE, len)
                processPdu1Bytes(inner, inner.size, now)
                continue
            }

            // 2. Check live background P2P hot-upgrade probe / ACK arriving directly from peer.
            if (upgradeSessionId.isNotBlank() && UdpPuncher.isPunchControlPacket(buf, len)) {
                val expectedProbe = UdpPuncher.probePacket(upgradeSessionId)
                val expectedAck = UdpPuncher.ackPacket(upgradeSessionId)
                val matched = (len == expectedProbe.size && buf.copyOf(len).contentEquals(expectedProbe)) ||
                    (len == expectedAck.size && buf.copyOf(len).contentEquals(expectedAck))
                if (matched) {
                    val peer = InetSocketAddress(pkt.address, pkt.port)
                    repeat(4) {
                        runCatching {
                            synchronized(sendLock) {
                                if (!socket.isClosed) socket.send(DatagramPacket(expectedAck, expectedAck.size, peer))
                            }
                        }
                    }
                    if (usingRelay) upgradeToDirectPeer(peer)
                }
                continue
            }

            // 3. Direct P2P packet from verified peer.
            val curDirect = directPeerAddr ?: continue
            if (pkt.port != curDirect.port || pkt.address != curDirect.address) {
                continue
            }
            if (UdpPuncher.isPunchControlPacket(buf, len)) {
                continue
            }
            processPdu1Bytes(buf, len, now)
        }
    }

    private fun processPdu1Bytes(buf: ByteArray, len: Int, now: Long) {
        val decoded = Pdu1Packet.decode(buf, len) ?: return
        lastRxActivityMs.set(now)

        when (decoded.type) {
            Pdu1Packet.PKT_DATA -> handleDataPacket(decoded, now)
            Pdu1Packet.PKT_FEC -> handleFecPacket(decoded, now)
            Pdu1Packet.PKT_ACK -> handleAckPacket(decoded, now)
            Pdu1Packet.PKT_PING -> {
                val pong = Pdu1Packet.encode(type = Pdu1Packet.PKT_PONG, seq = decoded.seq, sackMask = 0)
                runCatching { sendDatagram(pong) }
            }
            Pdu1Packet.PKT_PONG -> {
                val sentId = lastPingId.get().toLong() and 0xFFFF_FFFFL
                val sentAt = lastPingSentMs.get()
                if (decoded.seq == sentId && sentAt > 0L) {
                    val rtt = (now - sentAt).coerceIn(1L, 5_000L)
                    synchronized(txLock) {
                        recentPingRtts[recentPingCursor] = rtt.toInt()
                        recentPingCursor = (recentPingCursor + 1) % recentPingRtts.size
                        if (recentPingCount < recentPingRtts.size) recentPingCount++
                        updateRttLocked(rtt)
                    }
                }
            }
            Pdu1Packet.PKT_CLOSE -> {
                peerClosed = true
                synchronized(streamLock) { streamLock.notifyAll() }
                synchronized(txLock) { txLock.notifyAll() }
            }
        }
    }

    private fun recordFecHistoryLocked(seq: Long, payload: ByteArray) {
        fecHistory[seq] = payload
        if (fecHistory.size > FEC_HISTORY_WINDOW + 32 && rcvNext > FEC_HISTORY_WINDOW) {
            val cutoff = rcvNext - FEC_HISTORY_WINDOW
            val it = fecHistory.keys.iterator()
            while (it.hasNext()) {
                if (it.next() < cutoff) it.remove()
            }
        }
    }

    private fun deliverDataLocked(
        seq: Long,
        payload: ByteArray,
        now: Long,
        toDeliver: MutableList<ByteArray>
    ): Boolean {
        recordFecHistoryLocked(seq, payload)
        return when {
            seq < rcvNext -> true
            seq == rcvNext -> {
                toDeliver.add(payload)
                rcvNext++
                while (true) {
                    val nextPayload = oooBuffer.remove(rcvNext) ?: break
                    toDeliver.add(nextPayload)
                    rcvNext++
                }
                contiguousSinceLastAck++
                if (contiguousSinceLastAck >= 2 || oooBuffer.isNotEmpty()) {
                    true
                } else {
                    if (pendingAckSinceMs == 0L) pendingAckSinceMs = now
                    false
                }
            }
            else -> {
                if (seq < rcvNext + MAX_OOO_PACKETS && !oooBuffer.containsKey(seq)) {
                    oooBuffer[seq] = payload
                }
                true
            }
        }
    }

    private fun tryFecRecoverLocked(now: Long, toDeliver: MutableList<ByteArray>): Boolean {
        if (fecGroups.isEmpty()) return false
        var needAck = false
        while (true) {
            var recoveredAny = false
            val iter = fecGroups.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val g = entry.value
                if (g.baseSeq + g.groupSize - 1L < rcvNext) {
                    iter.remove()
                    continue
                }
                var missingCount = 0
                var missingSeq = 0L
                for (i in 0 until g.groupSize) {
                    val s = g.baseSeq + i
                    if (!fecHistory.containsKey(s)) {
                        missingCount++
                        missingSeq = s
                        if (missingCount > 1) break
                    }
                }
                if (missingCount == 0) {
                    iter.remove()
                    continue
                }
                if (missingCount != 1) continue

                var recLen = g.xorLen
                val recBuf = g.xorPayload.copyOf()
                for (i in 0 until g.groupSize) {
                    val s = g.baseSeq + i
                    if (s == missingSeq) continue
                    val known = fecHistory[s] ?: continue
                    recLen = recLen xor known.size
                    val lim = minOf(known.size, recBuf.size)
                    for (j in 0 until lim) {
                        recBuf[j] = (recBuf[j].toInt() xor known[j].toInt()).toByte()
                    }
                }
                iter.remove()
                if (recLen in 1..minOf(recBuf.size, Pdu1Packet.MAX_DATA_PAYLOAD)) {
                    val recovered = recBuf.copyOf(recLen)
                    fecRecoveredCounter.incrementAndGet()
                    if (deliverDataLocked(missingSeq, recovered, now, toDeliver)) {
                        needAck = true
                    }
                    recoveredAny = true
                }
            }
            if (!recoveredAny) break
        }
        return needAck
    }

    private fun handleDataPacket(pkt: Pdu1Packet, now: Long) {
        val toDeliver = ArrayList<ByteArray>(4)
        var needImmediateAck: Boolean

        synchronized(rxLock) {
            needImmediateAck = deliverDataLocked(pkt.seq, pkt.payload, now, toDeliver)
            if (tryFecRecoverLocked(now, toDeliver)) {
                needImmediateAck = true
            }
        }

        if (toDeliver.isNotEmpty()) {
            synchronized(streamLock) {
                for (chunk in toDeliver) {
                    if (bufferedRxBytes + chunk.size <= MAX_RX_BUFFER_BYTES) {
                        rxChunks.addLast(chunk)
                        bufferedRxBytes += chunk.size
                    }
                }
                streamLock.notifyAll()
            }
        }
        if (needImmediateAck) {
            sendAckNow()
        }
    }

    private fun handleFecPacket(pkt: Pdu1Packet, now: Long) {
        val groupSize = pkt.flags.toInt() and 0xFF
        val baseSeq = pkt.seq
        val xorLen = pkt.sackMask
        if (groupSize !in 2..8 || baseSeq <= 0L || pkt.payload.isEmpty()) return

        val toDeliver = ArrayList<ByteArray>(4)
        var needImmediateAck = false

        synchronized(rxLock) {
            if (baseSeq + groupSize - 1L < rcvNext) return
            fecGroups[baseSeq] = FecGroup(
                baseSeq = baseSeq,
                groupSize = groupSize,
                xorLen = xorLen,
                xorPayload = pkt.payload,
                receivedAtMs = now
            )
            if (fecGroups.size > MAX_FEC_GROUPS) {
                val oldestKey = fecGroups.entries.minByOrNull { it.value.receivedAtMs }?.key
                if (oldestKey != null) fecGroups.remove(oldestKey)
            }
            needImmediateAck = tryFecRecoverLocked(now, toDeliver)
        }

        if (toDeliver.isNotEmpty()) {
            synchronized(streamLock) {
                for (chunk in toDeliver) {
                    if (bufferedRxBytes + chunk.size <= MAX_RX_BUFFER_BYTES) {
                        rxChunks.addLast(chunk)
                        bufferedRxBytes += chunk.size
                    }
                }
                streamLock.notifyAll()
            }
        }
        if (needImmediateAck) {
            sendAckNow()
        }
    }

    private fun handleAckPacket(pkt: Pdu1Packet, now: Long) {
        val ackSeq = pkt.seq
        val sackMask = pkt.sackMask
        val fastRetransmits = ArrayList<ByteArray>(4)

        synchronized(txLock) {
            var freed = false
            val iter = unacked.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key <= ackSeq) {
                    val sent = entry.value
                    if (sent.retransmits == 0 && !sent.sacked) {
                        updateRttLocked((now - sent.firstSentMs).coerceAtLeast(1L))
                    }
                    iter.remove()
                    freed = true
                } else {
                    break
                }
            }

            // Apply 32-bit SACK mask: bit i == 1 iff seq (ackSeq + 1 + i) received.
            var highestSacked = 0L
            if (sackMask != 0) {
                for (i in 0 until 32) {
                    if ((sackMask and (1 shl i)) != 0) {
                        val sackedSeq = ackSeq + 1L + i
                        val entry = unacked[sackedSeq]
                        if (entry != null && !entry.sacked) {
                            entry.sacked = true
                            if (entry.retransmits == 0) {
                                updateRttLocked((now - entry.firstSentMs).coerceAtLeast(1L))
                            }
                        }
                        if (sackedSeq > highestSacked) highestSacked = sackedSeq
                    }
                }
            }

            // Fast retransmit: any un-SACKed packet with >= 2 later SACKed packets.
            if (highestSacked > 0L && unacked.isNotEmpty()) {
                val minFastRetxGap = (rtoMs / 2L).coerceAtLeast(20L)
                for (entry in unacked.values) {
                    if (entry.sacked || entry.seq >= highestSacked) continue
                    var laterSacks = 0
                    for (other in unacked.values) {
                        if (other.seq > entry.seq && other.sacked) {
                            laterSacks++
                            if (laterSacks >= 2) break
                        }
                    }
                    if (laterSacks >= 2 && now - entry.lastSentMs >= minFastRetxGap) {
                        entry.lastSentMs = now
                        entry.retransmits++
                        fastRetransmits.add(entry.wireBytes)
                    }
                }
            }

            if (freed) {
                txLock.notifyAll()
            }
        }

        for (wire in fastRetransmits) {
            runCatching { sendDatagram(wire) }
        }
    }

    private fun updateRttLocked(sampleMs: Long) {
        val clampedSample = sampleMs.coerceIn(1L, 5_000L).toDouble()
        srttMs = when {
            srttMs <= 0.0 -> clampedSample
            // Fast-down convergence so a single initial 5G spike never locks RTO at 320ms!
            clampedSample < srttMs -> srttMs * 0.5 + clampedSample * 0.5
            else -> srttMs * 0.85 + clampedSample * 0.15
        }
        rtoMs = (1.5 * srttMs).toLong().coerceIn(MIN_RTO_MS, MAX_RTO_MS)
    }

    private fun maintLoop() {
        while (!closed.get() && !peerClosed) {
            try {
                Thread.sleep(MAINT_TICK_MS)
            } catch (_: InterruptedException) {
                if (closed.get() || peerClosed) break
            }
            if (closed.get() || peerClosed) break

            val now = monotonicMs()

            // 1. 15s idle timeout check
            if (now - lastRxActivityMs.get() >= idleTimeoutMs) {
                failTunnel(SocketTimeoutException("PDU1 idle timeout (${idleTimeoutMs}ms)"))
                break
            }

            // 2. 10ms delayed ACK check
            val needDelayedAck = synchronized(rxLock) {
                pendingAckSinceMs > 0L && (now - pendingAckSinceMs) >= DELAYED_ACK_MS
            }
            if (needDelayedAck) {
                sendAckNow()
            }

            // 2.5. Flush partial XOR-FEC block after 12ms
            val fecFlushWire: ByteArray? = synchronized(txLock) {
                if (!disableFec && fecCount >= 2 && (now - fecStartedAtMs) >= FEC_FLUSH_MS) {
                    flushFecLocked()
                } else {
                    null
                }
            }
            if (fecFlushWire != null) {
                runCatching { sendDatagram(fecFlushWire) }
            }

            // 3. RTO retransmission scan
            val toRetransmit = ArrayList<ByteArray>(8)
            synchronized(txLock) {
                val curRto = rtoMs
                for (entry in unacked.values) {
                    if (!entry.sacked && (now - entry.lastSentMs) >= curRto) {
                        entry.lastSentMs = now
                        entry.retransmits++
                        toRetransmit.add(entry.wireBytes)
                    }
                }
            }
            for (wire in toRetransmit) {
                runCatching { sendDatagram(wire) }
            }

            // 4. Staged startup RTT probes (+150ms & +600ms) followed by 3s keepalive PING
            val stage = startupProbeStage.get()
            val shouldSendPing = when (stage) {
                0 -> (now - tunnelCreatedAtMs) >= 150L
                1 -> (now - tunnelCreatedAtMs) >= 600L
                else -> (now - lastPingSentMs.get()) >= keepaliveIntervalMs
            }
            if (shouldSendPing) {
                if (stage < 2) startupProbeStage.set(stage + 1)
                val id = pingSeqGen.incrementAndGet()
                lastPingId.set(id)
                lastPingSentMs.set(now)
                val pingWire = Pdu1Packet.encode(
                    type = Pdu1Packet.PKT_PING,
                    seq = id.toLong() and 0xFFFF_FFFFL,
                    sackMask = 0
                )
                runCatching { sendDatagram(pingWire) }
            }
        }
    }

    private inner class TunnelInputStream : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
            if (len == 0) return 0

            val timeout = readTimeoutMs
            val deadlineMs = if (timeout > 0) monotonicMs() + timeout else 0L

            synchronized(streamLock) {
                while (currentChunk == null && rxChunks.isEmpty()) {
                    fatalError?.let { throw it }
                    if (peerClosed || closed.get()) return -1
                    if (timeout > 0) {
                        val rem = deadlineMs - monotonicMs()
                        if (rem <= 0L) throw SocketTimeoutException("PDU1 read timed out after ${timeout}ms")
                        try {
                            streamLock.wait(rem.coerceAtMost(200L))
                        } catch (_: InterruptedException) {
                            throw IOException("PDU1 read interrupted")
                        }
                    } else {
                        try {
                            streamLock.wait(200L)
                        } catch (_: InterruptedException) {
                            throw IOException("PDU1 read interrupted")
                        }
                    }
                }

                var totalRead = 0
                while (totalRead < len) {
                    if (currentChunk == null) {
                        if (rxChunks.isEmpty()) break
                        currentChunk = rxChunks.removeFirst()
                        currentOffset = 0
                    }
                    val chunk = currentChunk!!
                    val avail = chunk.size - currentOffset
                    val take = minOf(avail, len - totalRead)
                    System.arraycopy(chunk, currentOffset, b, off + totalRead, take)
                    currentOffset += take
                    bufferedRxBytes -= take
                    totalRead += take
                    if (currentOffset >= chunk.size) {
                        currentChunk = null
                        currentOffset = 0
                    }
                }
                return totalRead
            }
        }

        override fun available(): Int = synchronized(streamLock) { bufferedRxBytes }

        override fun close() = this@Pds1UdpTunnel.close()
    }

    private fun flushFecLocked(): ByteArray? {
        val buf = fecXorBuf
        if (disableFec || fecCount < 2 || buf == null || buf.isEmpty()) {
            fecCount = 0
            fecBaseSeq = 0L
            fecXorLen = 0
            fecXorBuf = null
            return null
        }
        val wire = Pdu1Packet.encode(
            type = Pdu1Packet.PKT_FEC,
            flags = fecCount.toByte(),
            seq = fecBaseSeq,
            sackMask = fecXorLen,
            payload = buf,
            payloadOffset = 0,
            payloadLength = buf.size
        )
        fecCount = 0
        fecBaseSeq = 0L
        fecXorLen = 0
        fecXorBuf = null
        return wire
    }

    private fun feedFecLocked(seq: Long, src: ByteArray, off: Int, len: Int, now: Long): ByteArray? {
        if (disableFec) return null
        if (fecCount == 0) {
            fecBaseSeq = seq
            fecStartedAtMs = now
            fecXorLen = len
            fecXorBuf = src.copyOfRange(off, off + len)
            fecCount = 1
            return null
        }
        if (seq != fecBaseSeq + fecCount) {
            fecCount = 0
            fecXorBuf = null
            return feedFecLocked(seq, src, off, len, now)
        }
        var buf = fecXorBuf!!
        if (len > buf.size) {
            buf = buf.copyOf(len)
            fecXorBuf = buf
        }
        fecXorLen = fecXorLen xor len
        for (i in 0 until len) {
            buf[i] = (buf[i].toInt() xor src[off + i].toInt()).toByte()
        }
        fecCount++
        return if (fecCount >= FEC_GROUP_SIZE) flushFecLocked() else null
    }

    private inner class TunnelOutputStream : OutputStream() {
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
            if (len == 0) return

            var pos = off
            val end = off + len
            while (pos < end) {
                val chunkLen = minOf(Pdu1Packet.MAX_DATA_PAYLOAD, end - pos)
                val wireBytes: ByteArray
                val fecBytes: ByteArray?
                synchronized(txLock) {
                    while (!closed.get() && !peerClosed && unacked.size >= MAX_SEND_WINDOW) {
                        try {
                            txLock.wait(50L)
                        } catch (_: InterruptedException) {
                            throw IOException("PDU1 write interrupted")
                        }
                    }
                    fatalError?.let { throw it }
                    if (closed.get() || peerClosed) throw IOException("PDU1 tunnel closed")

                    val seq = nextSendSeq++
                    val now = monotonicMs()
                    wireBytes = Pdu1Packet.encode(
                        type = Pdu1Packet.PKT_DATA,
                        flags = 0,
                        seq = seq,
                        sackMask = 0,
                        payload = b,
                        payloadOffset = pos,
                        payloadLength = chunkLen
                    )
                    unacked[seq] = SentPacket(
                        seq = seq,
                        wireBytes = wireBytes,
                        firstSentMs = now,
                        lastSentMs = now
                    )
                    fecBytes = feedFecLocked(seq, b, pos, chunkLen, now)
                }
                sendDatagram(wireBytes)
                if (fecBytes != null) sendDatagram(fecBytes)
                pos += chunkLen
            }
        }

        override fun flush() {
            // Packets are transmitted immediately per write() call; upper BufferedOutputStream coalesces writes.
        }

        override fun close() = this@Pds1UdpTunnel.close()
    }

    companion object {
        const val MAX_SEND_WINDOW: Int = 256
        const val MAX_OOO_PACKETS: Int = 1024
        const val MAX_RX_BUFFER_BYTES: Int = 8 * 1024 * 1024
        const val FEC_GROUP_SIZE: Int = 4
        const val FEC_HISTORY_WINDOW: Int = 192
        const val MAX_FEC_GROUPS: Int = 48
        const val FEC_FLUSH_MS: Long = 12L
        const val INITIAL_RTO_MS: Long = 120L
        const val MIN_RTO_MS: Long = 40L
        const val MAX_RTO_MS: Long = 320L
        const val DELAYED_ACK_MS: Long = 10L
        const val MAINT_TICK_MS: Long = 10L
        const val DEFAULT_KEEPALIVE_INTERVAL_MS: Long = 3_000L
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 15_000L

        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
    }
}
