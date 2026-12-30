package cn.pocket.assistant.pc

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket

/** Both clients and listeners use the device's own loopback, never a LAN or Internet host. */
@RunWith(AndroidJUnit4::class)
class DirectRouteInstrumentedTest {
    private fun exchange(server:ServerSocket,hosts:List<String>,expected:String) {
        server.soTimeout=3_000
        DirectRoute(timeout=3_000).use {route->
            val (winner,connection)=route.choose(hosts,server.localPort)
            connection.use {client->
                assertEquals(expected,winner)
                assertTrue(client.inetAddress.isLoopbackAddress)
                assertEquals(expected=="::1",client.inetAddress is Inet6Address)
                client.soTimeout=3_000
                client.getOutputStream().write(42)
                server.accept().use { peer->
                    peer.soTimeout=3_000
                    assertTrue(peer.inetAddress.isLoopbackAddress)
                    assertEquals(42,peer.getInputStream().read())
                    peer.getOutputStream().write(43)
                    assertEquals(43,client.getInputStream().read())
                }
            }
        }
    }
    @Test fun ipv6CarriesBytesBothWays(){
        ServerSocket(0,1,InetAddress.getByName("::1")).use{exchange(it,listOf("::1"),"::1")}
    }
    @Test fun onlyV4ListenerStillWorksWithIpv6First(){
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use{
            exchange(it,listOf("::1","127.0.0.1"),"127.0.0.1")
        }
    }
    @Test fun dualStackNameKeepsItsBookmarkWhenOnlyV4Answers(){
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use{server->
            server.soTimeout=3000
            // Inject the two emulator loopbacks. Never look up this synthetic name on a real network.
            DirectRoute(timeout=3000,resolve={listOf("::1","127.0.0.1")}).use{route->
                val (name,connection)=route.choose(listOf("test.invalid"),server.localPort)
                connection.use{client->
                    assertEquals("test.invalid",name)
                    assertEquals("127.0.0.1",client.inetAddress.hostAddress)
                    client.soTimeout=3000
                    server.accept().use{peer->
                        peer.getOutputStream().write(19)
                        assertEquals(19,client.getInputStream().read())
                    }
                }
            }
        }
    }
}
