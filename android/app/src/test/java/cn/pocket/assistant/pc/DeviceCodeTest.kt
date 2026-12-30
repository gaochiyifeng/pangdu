package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class DeviceCodeTest {
    private val pin="SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0"
    private val label="pd-ea5f0af4895e96f9f294a441"
    private val digits="626590814"
    private val type="_pangdu-link._tcp"
    private val saved=Computer(name="test",host="192.168.2.10",user="tester",fingerprint=pin,port=2201)
    private val links=listOf(ip("192.168.2.5") to 24, ip("fd02::5") to 64)
    private fun ip(value:String)=InetAddress.getByName(value)
    private fun candidate(vararg hosts:String)=DeviceCode.candidate(digits,type,label,2201,hosts.map(::ip),links)

    @Test fun enteredLoginIsTheDefaultLabelAndAliasSurvivesRescan(){
        val found=checkNotNull(candidate(saved.host))
        assertEquals("小王",found.unverified("  "," DESK\\小王 ").name)
        assertEquals("我的电脑",found.unverified(" 我的电脑 ","小王").name)
        val prior=saved.copy(pairedPhone="a".repeat(64),lastConnected=500L,lastRoute=saved.host)
        val scan=saved.copy(id="new",name="tester",host="192.168.2.99")
        val renewed=checkNotNull(Computer.reviewScan(scan,listOf(prior)))
        assertTrue(prior.sameSessionOwner(renewed))
        assertEquals(prior.name,renewed.name)
        assertEquals(prior.lastConnected,renewed.lastConnected)
        assertEquals("",renewed.lastRoute)
        assertEquals(scan.name,Computer.reviewScan(scan,listOf(prior.copy(name="电脑 626 590 814")))?.name)
    }

    @Test fun scanOnlyCompletesUniqueUnpairedBlankAccountAndNeverGuesses(){
        val old=saved.copy(user="")
        val scan=saved.copy(id="new")
        assertEquals(old.id,Computer.reviewScan(scan,listOf(old))?.id)
        assertEquals(scan,Computer.reviewScan(scan,listOf(saved.copy(user="someone-else",pairedPhone="c".repeat(64)))))
        assertEquals(scan,Computer.reviewScan(scan,listOf(old,saved.copy(user="someone-else"))))
        assertEquals(scan,Computer.reviewScan(scan,listOf(saved.copy(port=22))))
        assertNull(Computer.reviewScan(scan,listOf(saved,saved.copy(id="another"))))
    }

    @Test fun windowsCodeFromTwelveHexDigits(){
        assertEquals(label,LanDiscovery.label(pin))
        assertEquals(digits,DeviceCode.fromLabel(label))
        assertEquals("626 590 814",DeviceCode.format(digits))
        assertEquals(digits,DeviceCode.digits("626 590 814"))
        assertEquals("100000000",DeviceCode.fromLabel("pd-"+"0".repeat(24)))
        for(value in listOf("012345678","626 590 81","626  590 814","626/590/814","abcdefghi","１２３４５６７８９"))
            assertNull(DeviceCode.digits(value))
        assertNull(DeviceCode.fromLabel("pd-ea5f0af4895e"))
        assertNull(DeviceCode.fromLabel(label.uppercase()))
    }
    @Test fun savedComputerMustBeUnique(){
        assertEquals(saved,DeviceCode.saved("626 590 814",listOf(saved)).singleOrNull())
        assertNull(DeviceCode.saved(digits,listOf(saved,saved.copy(id="other"))).singleOrNull())
        assertTrue(DeviceCode.saved(digits,listOf(saved.copy(fingerprint=""))).isEmpty())
        assertTrue(DeviceCode.saved("123456789",listOf(saved)).isEmpty())
    }
    @Test fun noOtherServiceOrUnrelatedId(){
        assertTrue(DeviceCode.matches(digits,".$type.",label))
        assertFalse(DeviceCode.matches(digits,"_other._tcp",label))
        assertFalse(DeviceCode.matches(digits,type,label+"-2"))
        assertFalse(DeviceCode.matches("123456789",type,label))
        assertFalse(DeviceCode.matches(digits,type,null))
        assertNull(DeviceCode.candidate(digits,type,label,0,listOf(ip(saved.host)),links))
    }
    @Test fun oneAddressOnlyAndNoRemoteOrBroadcast(){
        for(value in listOf("192.168.2.0","192.168.2.255","192.168.3.20","127.0.0.1","192.168.2.5",
            "169.254.12.34","8.8.8.8","ff02::1","::1","fd03::6","fe80::1"))
            assertNull(value,candidate(value))
        assertNull(candidate("192.168.2.10","192.168.2.11"))
        val dual=requireNotNull(candidate("fd02::6",saved.host))
        assertEquals(saved.host,dual.host)
        assertEquals(listOf(saved.host),dual.unverified("test","tester").directAddresses())
        assertNotNull(candidate("fd02::6"))
    }
    @Test fun evenACollidingCodeMustMatchAllTwentyFourHexCharacters(){
        val found=checkNotNull(candidate(saved.host))
        val first=found.unverified("test","tester")
        assertEquals("",first.fingerprint)
        assertEquals("",first.pairedPhone)
        val verified=checkNotNull(found.verified(first,pin,emptyList()))
        assertEquals(pin,verified.fingerprint)
        assertEquals("",verified.pairedPhone)
        val collision=found.copy(label=label.dropLast(1)+"2")
        assertEquals(digits,DeviceCode.fromLabel(collision.label))
        assertNull(collision.verified(first,pin,emptyList()))
        assertNull(found.verified(first,pin,listOf(saved)))
        assertNull(found.verified(first,pin,listOf(saved.copy(fingerprint="SHA256:"+"a".repeat(43)))))
        assertNull(found.verified(first.copy(altHost="192.168.2.4"),pin,emptyList()))
        assertNull(found.verified(first.copy(host="192.168.2.4"),pin,emptyList()))
        assertNull(found.verified(first.copy(port=22),pin,emptyList()))
        assertNull(found.verified(first,"SHA256:"+"b".repeat(43),emptyList()))
    }
}
