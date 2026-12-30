package cn.pocket.assistant.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WarmPunchPoolTest {

    @Test
    fun classifiesGlobalUnicastVsUlaIpv6() {
        assertTrue(StreamNetworkUtils.isGlobalUnicastIpv6("240e:390:1234::1"))
        assertTrue(StreamNetworkUtils.isGlobalUnicastIpv6("2409:8a1e:5678::2"))
        assertTrue(StreamNetworkUtils.isGlobalUnicastIpv6("[2408:8207:1111::1]"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("fd00:1:5:5110:9231:d6cc:f565:51"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("fe80::1%wlan0"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("::1"))
        assertTrue(StreamNetworkUtils.isUlaIpv6("fd00:1:5:5110:9231:d6cc:f565:51"))
        assertFalse(StreamNetworkUtils.isUlaIpv6("240e:390:1234::1"))
    }

    @Test
    fun forwardBiasedIpv4SprayCoversUpwardDrift() {
        val targets = UdpPuncher.expandTargets(listOf("198.51.100.86:51266"), sprayRange = UdpPuncher.DEFAULT_SPRAY_RANGE)
        val ports = targets.map { it.port }.toSet()
        assertTrue("Exact base port present", 51266 in ports)
        assertTrue("Upward +48 port present", 51266 + 48 in ports)
        assertTrue("Backward -8 port present", 51266 - 8 in ports)
        assertFalse("Backward -20 capped at -8", 51266 - 20 in ports)
    }

    @Test
    fun ipv6LoopbackTwoWayPunchAndStream() {
        val v6Loop = runCatching { InetAddress.getByName("::1") }.getOrNull() ?: return
        val sockA = runCatching { DatagramSocket(0, v6Loop) }.getOrNull() ?: return
        val sockB = runCatching { DatagramSocket(0, v6Loop) }.getOrNull() ?: run {
            sockA.close()
            return
        }
        try {
            // Preflight: skip cleanly when a local VPN/TUN adapter intercepts ::1 UDP6 loopback packets.
            val probeMsg = "v6-pre".toByteArray()
            sockA.send(java.net.DatagramPacket(probeMsg, probeMsg.size, v6Loop, sockB.localPort))
            sockB.soTimeout = 200
            val gotPre = runCatching {
                sockB.receive(java.net.DatagramPacket(ByteArray(32), 32))
                true
            }.getOrDefault(false)
            sockB.soTimeout = 0
            if (!gotPre) return

            val epA = "[::1]:${sockA.localPort}"
            val epB = "[::1]:${sockB.localPort}"
            val peerA = AtomicReference<InetSocketAddress?>()
            val peerB = AtomicReference<InetSocketAddress?>()
            val latch = CountDownLatch(2)

            Thread {
                try {
                    peerA.set(UdpPuncher.punch(sockA, "v6-loop-sess", listOf(epB), timeoutMs = 2500, intervalMs = 40, sprayRange = 0))
                } finally {
                    latch.countDown()
                }
            }.start()
            Thread {
                try {
                    peerB.set(UdpPuncher.punch(sockB, "v6-loop-sess", listOf(epA), timeoutMs = 2500, intervalMs = 40, sprayRange = 0))
                } finally {
                    latch.countDown()
                }
            }.start()

            assertTrue("IPv6 punch timed out", latch.await(4, TimeUnit.SECONDS))
            assertNotNull("peerA should resolve", peerA.get())
            assertNotNull("peerB should resolve", peerB.get())

            val tunnelA = Pds1UdpTunnel(sockA, peerA.get()!!)
            val tunnelB = Pds1UdpTunnel(sockB, peerB.get()!!)
            try {
                assertTrue(tunnelA.isAlive)
                val msg = "IPV6-WARM-HOLE-60FPS".toByteArray()
                tunnelA.outputStream.write(msg)
                tunnelA.outputStream.flush()
                val buf = ByteArray(msg.size)
                var off = 0
                while (off < msg.size) {
                    val n = tunnelB.inputStream.read(buf, off, msg.size - off)
                    assertTrue(n > 0)
                    off += n
                }
                assertEquals("IPV6-WARM-HOLE-60FPS", String(buf))
            } finally {
                tunnelA.close()
                tunnelB.close()
            }
        } finally {
            runCatching { sockA.close() }
            runCatching { sockB.close() }
        }
    }

    @Test
    fun emptyWarmPoolTakeReturnsNull() {
        WarmPunchPool.release("pc-none")
        assertNull(WarmPunchPool.takeWarmTunnel("pc-none", "999888777"))
        assertNull(WarmPunchPool.takeWarmTcp6Endpoint("pc-none", "999888777"))
    }

    @Test
    fun ipv6CarrierPrefixTieBreakerKeepsAllCrossCarrierAddresses() {
        val local = listOf("240a:42aa:1000::1", "2409:812c:83a::2", "240e:390:100::3")
        val peerMobile = listOf("2409:8929:87d::99")
        val ordered = StreamNetworkUtils.prioritizeMatchingIpv6s(local, peerMobile)
        assertEquals(3, ordered.size)
        assertEquals("2409:812c:83a::2", ordered.first())
        assertTrue(ordered.contains("240a:42aa:1000::1"))
        assertTrue(ordered.contains("240e:390:100::3"))

        // Cross-carrier (no matching prefix): preserves all candidates intact
        val peerUnicom = listOf("2408:8207:1111::88")
        assertEquals(local, StreamNetworkUtils.prioritizeMatchingIpv6s(local, peerUnicom))
    }

    @Test
    fun directIpv6CacheRemembersAndClearsCleanly() {
        val key = "pc-v6-cache-test"
        StreamNetworkUtils.clearCachedDirectIpv6(key)
        assertNull(StreamNetworkUtils.getCachedDirectIpv6(key))
        StreamNetworkUtils.rememberDirectIpv6Endpoint(key, "2409:8929:87d:cb23::9096", 21128)
        assertEquals("2409:8929:87d:cb23::9096" to 21128, StreamNetworkUtils.getCachedDirectIpv6(key))
        StreamNetworkUtils.clearCachedDirectIpv6(key)
        assertNull(StreamNetworkUtils.getCachedDirectIpv6(key))
    }

    @Test
    fun stagedStartupPingMeasuresCleanRttWithoutSpikeLock() {
        val loop = InetAddress.getByName("127.0.0.1")
        val sockA = DatagramSocket(0, loop)
        val sockB = DatagramSocket(0, loop)
        val tA = Pds1UdpTunnel(sockA, InetSocketAddress(loop, sockB.localPort))
        val tB = Pds1UdpTunnel(sockB, InetSocketAddress(loop, sockA.localPort))
        try {
            // Immediately after init (t=0), RTT is -1 (no premature PING fired before peer ready!)
            assertEquals(-1, tA.currentRttMs())
            // After +150ms & +600ms staged probes complete, live median RTT must be clean & fast (< 150ms on loopback)
            val deadline = System.currentTimeMillis() + 1800L
            var rtt = -1
            while (System.currentTimeMillis() < deadline) {
                rtt = tA.currentRttMs()
                if (rtt > 0) break
                Thread.sleep(40)
            }
            assertTrue("Expected clean live RTT > 0 and < 150ms, got $rtt", rtt in 1..149)
        } finally {
            tA.close()
            tB.close()
        }
    }

    @Test
    fun multiSocketCrossPunchBreaksUpwardDrift() {
        val loop = InetAddress.getByName("127.0.0.1")
        val hostSock = DatagramSocket(0, loop)
        val clientSock = DatagramSocket(0, loop)
        try {
            // Simulate upward Symmetric-NAT drift (+27 on host, +19 on client) so exact base ports miss!
            val driftedHost = "127.0.0.1:${(hostSock.localPort - 27).coerceAtLeast(1)}"
            val driftedClient = "127.0.0.1:${(clientSock.localPort - 19).coerceAtLeast(1)}"
            val hostRes = AtomicReference<UdpPuncher.MultiPunchResult?>()
            val clientRes = AtomicReference<UdpPuncher.MultiPunchResult?>()
            val latch = CountDownLatch(2)

            Thread {
                try {
                    hostRes.set(
                        UdpPuncher.punchMulti(
                            primarySocket = hostSock,
                            sessionId = "kt-multi-cross-1",
                            role = "host",
                            initialCandidates = listOf(driftedClient),
                            auxSocketCount = 15,
                            timeoutMs = 3500,
                            linearSpan = 80,
                            randomBurst = 32
                        )
                    )
                } finally {
                    latch.countDown()
                }
            }.start()

            Thread {
                try {
                    clientRes.set(
                        UdpPuncher.punchMulti(
                            primarySocket = clientSock,
                            sessionId = "kt-multi-cross-1",
                            role = "client",
                            initialCandidates = listOf(driftedHost),
                            auxSocketCount = 15,
                            timeoutMs = 3500,
                            linearSpan = 80,
                            randomBurst = 32
                        )
                    )
                } finally {
                    latch.countDown()
                }
            }.start()

            assertTrue("Multi-socket cross punch timed out", latch.await(5, TimeUnit.SECONDS))
            val h = hostRes.get()
            val c = clientRes.get()
            assertNotNull("Host multi-punch must succeed under upward drift", h)
            assertNotNull("Client multi-punch must succeed under upward drift", c)
            assertEquals("Host localPort must match Client peer port", h!!.socket.localPort, c!!.peer.port)
            assertEquals("Client localPort must match Host peer port", c.socket.localPort, h.peer.port)

            val tH = Pds1UdpTunnel(h.socket, h.peer)
            val tC = Pds1UdpTunnel(c.socket, c.peer)
            try {
                val payload = "BIRTHDAY-CROSS-KT-60FPS".toByteArray()
                tH.outputStream.write(payload)
                tH.outputStream.flush()
                val buf = ByteArray(payload.size)
                var off = 0
                while (off < payload.size) {
                    val n = tC.inputStream.read(buf, off, payload.size - off)
                    assertTrue(n > 0)
                    off += n
                }
                assertEquals("BIRTHDAY-CROSS-KT-60FPS", String(buf))
            } finally {
                tH.close()
                tC.close()
            }
        } finally {
            runCatching { hostSock.close() }
            runCatching { clientSock.close() }
        }
    }
}
