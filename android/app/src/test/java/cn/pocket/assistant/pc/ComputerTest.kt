package cn.pocket.assistant.pc

import com.jcraft.jsch.HostKeyRepository
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** No live transport. Every endpoint is a documentation address or a reserved test hostname. */
class ComputerTest {
    private fun qr() = JSONObject().put("type", "pangdu-pc").put("v", 1)
        .put("name", "  书房电脑  ").put("host", "192.0.2.10").put("user", "writer")

    @Test fun scanBuildsIndependentBookmarksAndRestoreRetainsOnlyConnectionMetadata() {
        val raw = qr().put("port", 2222).put("altHost", "backup.example")
            .put("desktopPort", 22118).put("fingerprint", Computer.fingerprint(byteArrayOf(1,2,3))).toString()
        val pc = Computer.decode(raw)
        assertEquals("书房电脑", pc.name)
        assertEquals("writer", pc.user)
        assertEquals(2222, pc.port)
        assertEquals("192.0.2.10:22118", pc.desktopAddress())
        assertEquals(0L, pc.lastConnected)
        assertNotEquals(pc.id, Computer.decode(raw).id)
        val saved = pc.copy(lastConnected = 1234)
        assertEquals(saved, Computer.restore(saved.bookmark()))
        assertEquals(setOf("id","name","host","user","port","desktopPort","fingerprint","altHost","lastConnected"),
            saved.bookmark().keys().asSequence().toSet())
    }

    @Test fun alternateIsOrderedOptionalAndDeduplicated() {
        val pc = Computer.decode(qr().toString())
        assertEquals(22, pc.port)
        assertEquals(21118, pc.desktopPort)
        assertEquals(listOf(pc.host), pc.directAddresses())
        assertEquals(listOf(pc.host), pc.copy(altHost = pc.host).directAddresses())
        assertEquals(listOf(pc.host, "backup.example"), pc.copy(altHost = "backup.example").directAddresses())
        assertEquals("[2001:db8::123]:21118", pc.copy(host = "2001:db8::123").checked().desktopAddress())
        assertThrows(IllegalArgumentException::class.java) { pc.copy(host = "desk.example").checked().desktopAddress() }
    }

    @Test fun malformedOrOverprivilegedBookmarksAreRejected() {
        assertThrows(JSONException::class.java) { Computer.decode("{") }
        assertThrows(IllegalArgumentException::class.java) { Computer.decode("x".repeat(2049)) }
        for ((key, value) in listOf(
            "type" to "other", "v" to "1", "v" to 2, "name" to " ", "name" to "a\u202eb",
            "port" to "22", "desktopPort" to 65536, "port" to 0, "host" to 2, "host" to JSONObject.NULL,
            "user" to "name/name", "fingerprint" to "sha256:abc", "altHost" to "https://desk.example",
            "id" to "fixed-id", "lastConnected" to 1, "grant" to true, "command" to "unexpected"
        )) {
            assertThrows(key, IllegalArgumentException::class.java) { Computer.decode(qr().put(key, value).toString()) }
        }
        for (bad in listOf("localhost","127.0.0.1","169.254.2.1","0.0.0.0","224.0.0.1","256.1.2.3",
            "1.02.3.4","::","::1","fe80::1","ff02::1","host.example:22","a..example","host/path")) {
            assertThrows(bad, IllegalArgumentException::class.java) { Computer.decode(qr().put("host", bad).toString()) }
        }
    }

    @Test fun unknownAndChangedKeysNeverBecomeTrustedOnPrimaryOrBackup() {
        val first = "abc".toByteArray()
        val changed = "xyz".toByteArray()
        val expected = "SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0"
        assertEquals(expected, Computer.fingerprint(first))
        val unknown = PcHostKeys("")
        assertEquals(HostKeyRepository.NOT_INCLUDED, unknown.check("desk.example", first))
        assertEquals(expected, unknown.presented)
        assertEquals(HostKeyRepository.NOT_INCLUDED, unknown.check("desk.example", first))
        val keys = PcHostKeys(expected)
        for (address in listOf("desk.example","backup.example")) {
            assertEquals(HostKeyRepository.OK, keys.check(address, first))
            assertEquals(HostKeyRepository.CHANGED, keys.check(address, changed))
            assertEquals(Computer.fingerprint(changed), keys.presented)
            assertEquals(HostKeyRepository.CHANGED, keys.check(address, changed))
        }
        assertTrue(pcError(IdentityReview(expected, true)).contains("拒绝"))
        assertTrue(pcError(IdentityReview(expected, false)).contains("首次"))
    }

    @Test fun closedTerminalCannotStartAnotherConnection() {
        val terminal = PcTerminal()
        terminal.close()
        terminal.close()
        assertFalse(terminal.connected)
        assertThrows(IllegalStateException::class.java) { terminal.write("unused") }
        assertThrows(IllegalStateException::class.java) { terminal.connect(Computer.decode(qr().toString()), null) }
    }
}
