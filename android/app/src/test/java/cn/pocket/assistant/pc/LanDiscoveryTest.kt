package cn.pocket.assistant.pc

import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.*
import org.junit.Test

class LanDiscoveryTest {
    private val pin = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0"
    private val pc = Computer(name = "test", host = "192.168.1.4", fingerprint = pin,
        port = 2222, user = "test", lastRoute = "192.168.1.4", pairedPhone = "a".repeat(64))
    private val label = "pd-ea5f0af4895e96f9f294a441"
    private val type = "_pangdu-link._tcp"
    private val v4 = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 7))
    private val v6 = InetAddress.getByName("fd22:4321::7")

    @Test fun acceptsOnlyExactPairedInstanceAndOriginalPort() {
        assertEquals(label, LanDiscovery.label(pin))
        assertFalse(LanDiscovery.matches(pc.copy(fingerprint = ""), type, label))
        assertFalse(LanDiscovery.matches(pc.copy(pairedPhone = ""), type, label))
        assertFalse(LanDiscovery.matches(pc, "_other._tcp", label))
        assertFalse(LanDiscovery.matches(pc, type, label + "-2"))
        assertFalse(LanDiscovery.matches(pc, type, label + ".another"))
        assertTrue(LanDiscovery.matches(pc, "." + type + ".", label))
        assertNull(LanDiscovery.propose(pc, type, label, 22, listOf(v4)))
    }

    @Test fun dualStackChangesOnlyTheAddressesAndResetsOldRoute() {
        val next = LanDiscovery.propose(pc, type, label, pc.port, listOf(v6, v4, v4))
        assertEquals(pc.copy(host = "10.0.0.7", altHost = v6.hostAddress, lastRoute = ""), next)
        val other = pc.copy(host = "fd22:4321::1")
        val v6first = requireNotNull(LanDiscovery.propose(other, type, label, pc.port, listOf(v4, v6)))
        assertEquals(v6.hostAddress, v6first.host)
        assertTrue(v6first.desktopAddress().startsWith("["))
        assertEquals(pc.fingerprint, Computer.restore(v6first.bookmark()).fingerprint)
        assertEquals(pc.pairedPhone, Computer.restore(v6first.bookmark()).pairedPhone)
    }

    @Test fun acceptsIpv6OnlyWithoutMobileService() {
        for (address in listOf(v6, InetAddress.getByName("2001:db8:1::5"))) {
            val found = requireNotNull(LanDiscovery.propose(pc, type, label, pc.port, listOf(address)))
            assertEquals(address.hostAddress, found.host)
            assertEquals(listOf(address.hostAddress), found.directAddresses())
        }
    }

    @Test fun neverAddsLoopbackWildcardLinkLocalOrMulticastFromAnAnnouncement() {
        val rejected = listOf("::1", "::", "fe80::2", "ff02::1", "127.0.0.1", "0.0.0.0",
            "169.254.0.8", "224.0.0.251", "192.0.2.10").map { InetAddress.getByName(it) }
        assertNull(LanDiscovery.propose(pc, type, label, pc.port, rejected))
    }

    @Test fun existingDirectTransportCanCarryIpv6OnIsolatedLoopback() {
        val loop = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })
        assertTrue(loop is Inet6Address && loop.isLoopbackAddress)
        ServerSocket(0, 1, loop).use { server ->
            server.soTimeout = 2500
            DirectRoute(timeout = 2500).use { route ->
                val (address, client) = route.choose(listOf("::1"), server.localPort)
                client.use {
                    assertEquals("::1", address)
                    assertTrue(client.inetAddress.isLoopbackAddress)
                    client.getOutputStream().write(42)
                    server.accept().use { peer ->
                        peer.soTimeout = 2500
                        assertTrue(peer.inetAddress is Inet6Address && peer.inetAddress.isLoopbackAddress)
                        assertEquals(42, peer.getInputStream().read())
                    }
                }
            }
        }
    }
}
