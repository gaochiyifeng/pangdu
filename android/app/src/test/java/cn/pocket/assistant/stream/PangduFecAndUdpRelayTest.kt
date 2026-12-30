package cn.pocket.assistant.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PangduFecAndUdpRelayTest {

    @Test
    fun pdu1FecPacketEncodeDecodeAndInstantRecovery() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val txSock = DatagramSocket(0, loopback)
        val rxSock = DatagramSocket(0, loopback)
        val proxySock = DatagramSocket(0, loopback)

        val txAddr = InetSocketAddress(loopback, txSock.localPort)
        val rxAddr = InetSocketAddress(loopback, rxSock.localPort)
        val proxyAddr = InetSocketAddress(loopback, proxySock.localPort)

        val stopProxy = AtomicBoolean(false)
        val droppedData = AtomicInteger(0)
        val proxyThread = Thread({
            val seen = HashMap<Long, Int>()
            val buf = ByteArray(2048)
            proxySock.soTimeout = 50
            while (!stopProxy.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    proxySock.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val data = buf.copyOf(pkt.length)
                if (pkt.port == txAddr.port) {
                    val decoded = Pdu1Packet.decode(data, data.size)
                    if (decoded != null && decoded.type == Pdu1Packet.PKT_DATA) {
                        val c = (seen[decoded.seq] ?: 0) + 1
                        seen[decoded.seq] = c
                        // Drop first transmission of 1 packet per 4-packet FEC group!
                        if (decoded.seq % 4L == 2L && c == 1) {
                            droppedData.incrementAndGet()
                            continue
                        }
                    }
                    proxySock.send(DatagramPacket(data, data.size, rxAddr))
                } else if (pkt.port == rxAddr.port) {
                    proxySock.send(DatagramPacket(data, data.size, txAddr))
                }
            }
        }, "TestFecProxy").apply { isDaemon = true; start() }

        val tx = Pds1UdpTunnel(txSock, proxyAddr)
        val rx = Pds1UdpTunnel(rxSock, proxyAddr)
        try {
            val payload = ByteArray(96 * 1024)
            SecureRandom().nextBytes(payload)

            val writer = Thread({
                tx.outputStream.write(payload)
                tx.outputStream.flush()
            }, "TestFecWriter").apply { isDaemon = true; start() }

            val got = ByteArray(payload.size)
            DataInputStream(rx.inputStream).readFully(got)
            writer.join(5_000)

            assertArrayEquals(payload, got)
            assertTrue("Expected instant XOR-FEC recoveries, got ${rx.fecRecoveredCount} (dropped=${droppedData.get()})", rx.fecRecoveredCount >= 8L)
        } finally {
            stopProxy.set(true)
            tx.close()
            rx.close()
            proxySock.close()
            proxyThread.join(1_000)
        }
    }

    @Test
    fun pdurRelayDialRoundtripAndHotUpgrade() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val relaySock = DatagramSocket(0, loopback)
        val relayAddr = InetSocketAddress(loopback, relaySock.localPort)
        val hexToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val token16 = PdurRelayCodec.parseToken16(hexToken)!!

        val stopRelay = AtomicBoolean(false)
        val relayThread = Thread({
            var hostA: InetSocketAddress? = null
            var clientA: InetSocketAddress? = null
            val buf = ByteArray(2048)
            relaySock.soTimeout = 50
            while (!stopRelay.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    relaySock.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                if (!PdurRelayCodec.matchesToken(buf, pkt.length, token16)) continue
                val from = InetSocketAddress(pkt.address, pkt.port)
                val role = buf[20]
                val dst = if (role == PdurRelayCodec.ROLE_HOST) {
                    hostA = from; clientA
                } else if (role == PdurRelayCodec.ROLE_CLIENT) {
                    clientA = from; hostA
                } else {
                    continue
                }
                if (pkt.length == PdurRelayCodec.HEADER_SIZE) {
                    val ack = PdurRelayCodec.encode(token16, if (dst != null) PdurRelayCodec.ROLE_READY else 0)
                    relaySock.send(DatagramPacket(ack, ack.size, from))
                    if (dst != null) relaySock.send(DatagramPacket(ack, ack.size, dst))
                } else if (dst != null) {
                    val fwd = buf.copyOf(pkt.length)
                    relaySock.send(DatagramPacket(fwd, fwd.size, dst))
                }
            }
        }, "TestPdurRelay").apply { isDaemon = true; start() }

        val hostSock = DatagramSocket(0, loopback)
        val clientSock = DatagramSocket(0, loopback)
        val hostEndpoint = "127.0.0.1:${hostSock.localPort}"
        val clientEndpoint = "127.0.0.1:${clientSock.localPort}"

        val hostRef = AtomicReference<Pds1UdpTunnel?>()
        val clientRef = AtomicReference<Pds1UdpTunnel?>()
        val upgradeLatch = CountDownLatch(2)

        val tHost = Thread({
            hostRef.set(
                PdurRelayCodec.dialRelay(
                    socket = hostSock,
                    relayAddr = relayAddr,
                    hexToken = hexToken,
                    role = PdurRelayCodec.ROLE_HOST,
                    waitTimeoutMs = 3000,
                    upgradeSessionId = "sess-kt-upgrade",
                    upgradePeers = listOf(clientEndpoint),
                    onRouteUpgraded = { upgradeLatch.countDown() }
                )
            )
        }).apply { start() }

        val tClient = Thread({
            clientRef.set(
                PdurRelayCodec.dialRelay(
                    socket = clientSock,
                    relayAddr = relayAddr,
                    hexToken = hexToken,
                    role = PdurRelayCodec.ROLE_CLIENT,
                    waitTimeoutMs = 3000,
                    upgradeSessionId = "sess-kt-upgrade",
                    upgradePeers = listOf(hostEndpoint),
                    onRouteUpgraded = { upgradeLatch.countDown() }
                )
            )
        }).apply { start() }

        tHost.join(5000)
        tClient.join(5000)
        val hostTunnel = hostRef.get()
        val clientTunnel = clientRef.get()
        assertNotNull(hostTunnel)
        assertNotNull(clientTunnel)

        try {
            assertTrue(hostTunnel!!.isUsingRelay)
            assertTrue(clientTunnel!!.isUsingRelay)

            val msg1 = "PDUR-RELAY-HELLO-WORLD!".repeat(200).toByteArray()
            Thread({ hostTunnel.outputStream.write(msg1) }).start()
            val got1 = ByteArray(msg1.size)
            DataInputStream(clientTunnel.inputStream).readFully(got1)
            assertArrayEquals(msg1, got1)

            // Background hot-upgrade fires at 3s and transitions seamlessly to direct P2P!
            assertTrue("Expected live hot-upgrade to direct P2P", upgradeLatch.await(7, TimeUnit.SECONDS))
            assertFalse(hostTunnel.isUsingRelay)
            assertFalse(clientTunnel.isUsingRelay)

            val msg2 = "POST-UPGRADE-DIRECT-P2P!".repeat(200).toByteArray()
            Thread({ hostTunnel.outputStream.write(msg2) }).start()
            val got2 = ByteArray(msg2.size)
            DataInputStream(clientTunnel.inputStream).readFully(got2)
            assertArrayEquals(msg2, got2)
        } finally {
            stopRelay.set(true)
            hostTunnel?.close()
            clientTunnel?.close()
            relaySock.close()
            relayThread.join(1000)
        }
    }

    @Test
    fun globalUnicastIpv6Classification() {
        assertTrue(StreamNetworkUtils.isGlobalUnicastIpv6("240e:390:1234::1"))
        assertTrue(StreamNetworkUtils.isGlobalUnicastIpv6("2409:8a1e:5678::2"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("fe80::1"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("fd7a:115c:a1e0::1"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("::1"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("2001:0:9d38:6ab8::1"))
        assertFalse(StreamNetworkUtils.isGlobalUnicastIpv6("192.168.1.1"))
        assertEquals(StreamRoute.RELAY_UDP, StreamRoute.fromWire("relay_udp"))
        assertEquals(StreamRoute.P2P_V6, StreamRoute.fromWire("p2p_v6"))
    }
}
