package cn.pocket.assistant.pc

import java.net.ConnectException
import java.net.SocketException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class DirectRouteTest {
    @Test fun localChecksRetainEveryProposedAlgorithmAndNeverModifyAnotherSession() {
        val client=com.jcraft.jsch.JSch()
        val current=client.getSession("qa","pc.invalid",22)
        val other=client.getSession("qa","second.invalid",22)
        val original=current.getConfig("CheckKexes")
        val offered=current.getConfig("kex")
        val names=listOf("kex","server_host_key","CheckSignatures","CheckCiphers","cipher.c2s","cipher.s2c","StrictHostKeyChecking")
        val before=names.associateWith(current::getConfig)
        scopeKexChecks(current)
        assertEquals(before,names.associateWith(current::getConfig))
        assertEquals(original,other.getConfig("CheckKexes"))
        assertEquals(original,com.jcraft.jsch.JSch.getConfig("CheckKexes"))
        val actual=current.getConfig("CheckKexes").split(',')
        assertEquals(original.split(',').filter { it in offered.split(',') },actual)
        assertTrue(actual.size < original.split(',').size)
        assertTrue(actual.isNotEmpty())
        scopeKexChecks(current)
        assertEquals(actual,current.getConfig("CheckKexes").split(','))
    }
    @Test fun availabilityFilteringFallsBackAndFutureOffersRetainTheirChecks() {
        val defaults="first,second,third"
        for (offered in listOf("", " ", "*", "other", "first,,third", "+first", "first, second"))
            assertEquals(defaults,applicableKexChecks(offered,defaults))
        assertEquals("first,third",applicableKexChecks("third,first,other",defaults))
        assertEquals("first,second,third",applicableKexChecks("third,first,second",defaults))
        val newer="sntrup761x25519-sha512"
        assertEquals(newer,applicableKexChecks(newer,"first,$newer"))
    }
    @Test fun preparingLocalSshNeverAltersTheNegotiationOrExistingPins() {
        val names=listOf("kex","CheckKexes","CheckSignatures","server_host_key","cipher.c2s","mac.c2s")
        fun config()=names.associateWith { com.jcraft.jsch.JSch.getConfig(it) }
        val before=config()
        val expected=Computer.fingerprint(byteArrayOf(1,2,3))
        val pin=PcHostKeys(expected)
        repeat(2){prepareSshClasses()}
        assertEquals(before,config())
        assertEquals("",pin.presented)
        assertEquals(com.jcraft.jsch.HostKeyRepository.CHANGED,pin.check("pc.example",byteArrayOf(3)))
        assertEquals(com.jcraft.jsch.HostKeyRepository.OK,pin.check("pc.example",byteArrayOf(1,2,3)))
    }
    @Test fun desktopNameKeepsOneUsableAddressPerFamilyAndDoesNotResolveItAgain() {
        val addresses=listOf("0.0.0.0","::1","127.0.0.1","224.0.0.1","255.255.255.255","fe80::1",
            "::","ff02::1","192.168.0.12","10.0.0.9","2001:db8::2","fd23::2").map(java.net.InetAddress::getByName)
        assertEquals(listOf(addresses[10].hostAddress,"192.168.0.12"),desktopAddresses(addresses))
        val attempts=java.util.concurrent.CopyOnWriteArrayList<String>()
        val resolved=java.util.concurrent.CopyOnWriteArrayList<String>()
        DirectRoute(3000,1000,resolve={ name->resolved.add(name);desktopAddresses(addresses) }){ _,ip,port,_ ->
            assertEquals(2022,port)
            attempts.add(ip)
            if(':' in ip)throw ConnectException()
        }.use { route->
            val (name,_) = route.choose(listOf("pc.example"),2022)
            assertEquals("pc.example",name)
            assertEquals(listOf("pc.example"),resolved)
            assertEquals(listOf(addresses[10].hostAddress,"192.168.0.12"),attempts)
        }
    }
    @Test fun deniedIpv6CandidateFallsBackToIpv4AndClosesTheRejectedSocket() {
        val attempts=java.util.concurrent.CopyOnWriteArrayList<String>()
        val sockets=java.util.concurrent.CopyOnWriteArrayList<Socket>()
        DirectRoute(2000,1000) { socket,host,_,_->
            sockets.add(socket)
            attempts.add(host)
            if(host=="::1") throw SocketException("synthetic local IPv6 connect denial")
        }.use { route->
            val (winner,connection)=route.choose(listOf("::1","127.0.0.1"),2222)
            assertEquals("127.0.0.1",winner)
            assertEquals(listOf("::1","127.0.0.1"),attempts)
            assertTrue(sockets.first().isClosed)
            assertFalse(connection.isClosed)
            assertSame(connection,ConnectedSocket(connection).createSocket(winner,2222))
        }
        assertTrue(sockets.last().isClosed)
    }
    @Test fun equivalentIpv6SpellingsCannotConsumeBothAddressAttempts() {
        val attempts=java.util.concurrent.CopyOnWriteArrayList<String>()
        DirectRoute(2000,1000) { _,host,_,_->
            attempts.add(host)
            throw SocketException("synthetic connect denial")
        }.use { route->
            assertThrows(SocketException::class.java) {
                route.choose(listOf("2001:db8::8","2001:0db8:0000:0000:0000:0000:0000:0008"),2222)
            }
        }
        assertEquals(1,attempts.size)
        assertEquals(routeAddressKey("2001:db8::8"),routeAddressKey("2001:0db8:0000:0000:0000:0000:0000:0008"))
    }
    @Test fun slowResolutionCannotBlockTheSavedLiteralOrStartLateConnections() {
        val resolving=CountDownLatch(1)
        val unblock=CountDownLatch(1)
        val attempted=java.util.concurrent.CopyOnWriteArrayList<String>()
        DirectRoute(2000,10,resolve={
            resolving.countDown()
            try { unblock.await(3,TimeUnit.SECONDS) } catch(_:InterruptedException){}
            listOf("2001:db8::8")
        }){_,ip,_,_->
            assertTrue(resolving.await(1,TimeUnit.SECONDS))
            attempted.add(ip)
        }.use {route->
            try {
                assertEquals("192.168.9.3",route.choose(listOf("slow.example","192.168.9.3"),22).first)
            }finally{unblock.countDown()}
        }
        assertEquals(listOf("192.168.9.3"),attempted)
    }
    @Test fun sameNumericDestinationIsNotDialedTwiceEvenWhenTheFirstAttemptFails(){
        val count=java.util.concurrent.atomic.AtomicInteger()
        DirectRoute(2000,5,resolve={listOf("192.168.9.3")}){_,_,_,_->
            count.incrementAndGet()
            throw ConnectException()
        }.use {route->
            assertThrows(ConnectException::class.java){route.choose(listOf("pc.example","192.168.9.3"),22)}
        }
        assertEquals(1,count.get())
    }
    @Test fun unusableNameNeverStartsADialAndCancelledLookupReturnsQuickly() {
        val called=java.util.concurrent.atomic.AtomicBoolean()
        DirectRoute(resolve={emptyList()}){_,_,_,_->called.set(true)}.use {route->
            assertThrows(java.net.UnknownHostException::class.java){route.choose(listOf("empty.example"),22)}
        }
        val resolving=CountDownLatch(1)
        val unblock=CountDownLatch(1)
        val route=DirectRoute(5000,200,resolve={
            resolving.countDown();unblock.await(3,TimeUnit.SECONDS);listOf("2001:db8::8")
        }){_,_,_,_->called.set(true)}
        val task=java.util.concurrent.FutureTask{route.choose(listOf("pc.example"),22)}
        Thread(task).start()
        try {
            assertTrue(resolving.await(1,TimeUnit.SECONDS))
            route.close()
            assertThrows(java.util.concurrent.ExecutionException::class.java){task.get(1,TimeUnit.SECONDS)}
        } finally { unblock.countDown();route.close() }
        assertFalse(called.get())
    }
    @Test fun slowPreferredSocketIsClosedBeforeReturningAlternate() {
        val slow=AtomicReference<Socket>()
        val started=CountDownLatch(1)
        val unblock=CountDownLatch(1)
        DirectRoute(2000,10) { socket, host, _, _ ->
            if(host=="primary") {
                slow.set(socket)
                started.countDown()
                unblock.await(3,TimeUnit.SECONDS)
            } else check(started.await(1,TimeUnit.SECONDS))
        }.use { race ->
            val (host,connected)=race.choose(listOf("primary","alternate"),22)
            try {
                assertEquals("alternate",host)
                assertTrue(slow.get().isClosed)
                assertFalse(connected.isClosed)
                assertSame(connected,ConnectedSocket(connected).createSocket(host,22))
            } finally { unblock.countDown() }
        }
    }
    @Test fun immediateFailureUsesAlternateAndCloseIsFinal() {
        val route=DirectRoute { _,host,_,_->if(host=="backup")throw ConnectException() }
        val (host,socket)=route.choose(listOf("backup","main"),22)
        assertEquals("main",host)
        route.close()
        assertTrue(socket.isClosed)
        assertThrows(IllegalStateException::class.java){route.choose(listOf("main"),22)}
    }
    @Test fun failedSocketsAndCancelledRaceAreClosed() {
        val socket=AtomicReference<Socket>()
        DirectRoute { s,_,_,_->socket.set(s);throw ConnectException() }.use { race ->
            assertThrows(ConnectException::class.java){race.choose(listOf("primary"),22)}
            assertTrue(socket.get().isClosed)
        }
        val entered=CountDownLatch(1)
        val ready=CountDownLatch(1)
        val blocked=DirectRoute { s,_,_,_-> socket.set(s);entered.countDown();ready.await(2,TimeUnit.SECONDS) }
        val task=java.util.concurrent.FutureTask { blocked.choose(listOf("primary"),22) }
        Thread(task).start()
        assertTrue(entered.await(1,TimeUnit.SECONDS))
        blocked.close()
        ready.countDown()
        assertThrows(java.util.concurrent.ExecutionException::class.java) { task.get(2,TimeUnit.SECONDS) }
        assertTrue(socket.get().isClosed)
    }
    @Test fun alternativesAreOnlyLocalHintsAndNeverImportedFromScans() {
        val pc=Computer(name="QA",host="192.168.0.2",altHost="2001:db8::4",lastRoute="2001:db8::4")
        assertEquals(listOf(pc.altHost,pc.host),Computer.restore(pc.bookmark()).directAddresses())
        assertEquals(listOf(pc.host,pc.altHost),Computer.restore(pc.bookmark().put("lastRoute","not-configured")).directAddresses())
        assertThrows(IllegalArgumentException::class.java) {
            Computer.decode("""{"type":"pangdu-pc","v":1,"name":"QA","host":"a.example","lastRoute":"extra.example"}""")
        }
        assertEquals(listOf("Desk.example"),pc.copy(host="Desk.example",altHost="desk.example").directAddresses())
        assertEquals("IPv6 直连",routeLabel(pc.altHost))
        assertEquals("局域网直连",routeLabel(pc.host))
        assertEquals("IPv4 直连",routeLabel("192.0.2.1"))
        assertEquals("主机名直连",routeLabel("desk.example"))
    }
}
