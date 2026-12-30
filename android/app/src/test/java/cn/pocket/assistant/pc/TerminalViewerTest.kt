package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class TerminalViewerTest{
    private val session="a".repeat(32)
    private val peer="b".repeat(32)
    private val grant="c".repeat(32)
    private fun scoped(frame:String)=JSONObject(frame).put("session",session).put("peer",peer).toString()
    private val allow=scoped("""{"type":"input-granted","grant":"$grant"}""")
    private val ack=scoped("""{"type":"ack","seq":1}""")
    private val revoke=scoped("""{"type":"readonly"}""")
    private val challenge="""{"type":"confirm","code":"001234"}"""
    private val ok="""{"type":"attached"}"""
    private val output="""{"type":"output","text":"本机内容\n"}"""
    @Test fun requiresOwnerApprovalAndHonorsRevocation() {
        val viewer=TerminalViewer()
        val out=StringBuilder()
        fun receive(s:String)=viewer.accept(s){out.append(it)}
        assertThrows(IllegalArgumentException::class.java){receive(ok)}
        assertThrows(IllegalArgumentException::class.java){receive(output)}
        receive(challenge)
        receive(" ")
        assertTrue(viewer.notice.contains("001234"))
        assertThrows(IllegalArgumentException::class.java){receive(output)}
        receive(ok)
        assertTrue(viewer.connected)
        receive(output)
        receive("""{"type":"error","code":"REVOKED"}""")
        receive(output)
        assertTrue(viewer.ended)
        assertFalse(viewer.connected)
        assertEquals("本机内容\n",out.toString())
        assertFalse(viewer.notice.contains("001234"))
    }
    @Test fun noUntrustedDiagnosticsOrBadChallenge() {
        for(code in listOf("TIMEOUT","DENIED","NOT_READY","user-supplied text")){
            val v=TerminalViewer()
            assertThrows(IllegalArgumentException::class.java){v.accept(challenge.replace("001234","x")){}}
            v.accept("""{"type":"error","code":"$code"}"""){fail()}
            assertTrue(v.ended)
            assertFalse(v.notice.contains(code))
        }
    }
    @Test fun scopedPermissionAndExactlyOneOutstandingLine(){
        val v=TerminalViewer()
        assertNull(v.requestInput())
        v.accept(scoped(challenge)){}
        assertNull(v.line("test"))
        v.accept(scoped(ok)){}
        assertTrue(v.canAsk)
        assertThrows(IllegalArgumentException::class.java){v.accept(allow){}}
        val request=JSONObject(v.requestInput()!!)
        assertEquals("request-input",request.getString("type"))
        assertEquals(session,request.getString("session"))
        assertEquals(peer,request.getString("peer"))
        assertNull(v.requestInput())
        assertNull(v.line("fixture-peer"))
        v.accept(allow){}
        val first=JSONObject(v.line("fixture-peer")!!)
        assertEquals(1,first.getInt("seq"))
        assertEquals(grant,first.getString("grant"))
        assertEquals(peer,first.getString("peer"))
        assertEquals("fixture-peer",first.getString("text"))
        assertTrue(v.sending)
        assertNull(v.line("fixture-peer"))
        assertThrows(IllegalArgumentException::class.java){v.accept(ack.replace(":1",":2")){}}
        assertThrows(IllegalArgumentException::class.java){v.accept(ack.replace(peer,grant)){}}
        v.accept(ack){}
        assertEquals(2,JSONObject(v.line("")!!).getInt("seq"))
        v.accept(revoke){}
        assertTrue(v.canAsk)
        assertFalse(v.sending)
        assertNull(v.line("fixture-peer"))
    }
    @Test fun reconnectOnlyToSameTerminalWithNewApproval(){
        val other=TerminalViewer(session)
        other.accept(scoped(challenge).replace(session,peer)){}
        assertTrue(other.ended)
        assertFalse(other.notice.contains("001234"))
        val legacy=TerminalViewer(session)
        legacy.accept(challenge){}
        assertTrue(legacy.ended)
        val v=TerminalViewer(session)
        v.accept(scoped(challenge)){}
        assertThrows(IllegalArgumentException::class.java){v.accept(ok){}}
        assertThrows(IllegalArgumentException::class.java){v.accept(scoped(ok).replace(peer,grant)){}}
        v.accept(scoped(ok)){}
        assertTrue(v.notice.contains("接回"))
        assertNull(v.line("fixture-peer"))
        v.requestInput()
        assertThrows(IllegalArgumentException::class.java){v.accept(allow.replace(peer,session)){}}
        v.accept(revoke){}
        assertTrue(v.canAsk)
        v.requestInput()
        v.accept(allow){}
        v.close()
        assertNull(v.line("fixture-peer"))
        assertFalse(v.writable)
        assertFalse(v.pending)
    }
    @Test fun rejoinedHostedTerminalNeverRelaysDirectSshKeySequences() {
        val viewer = TerminalViewer(session)
        viewer.accept(scoped(challenge)) {}
        viewer.accept(scoped(ok)) {}
        assertFalse(viewer.writable)
        assertNotNull(viewer.requestInput())
        viewer.accept(allow) {}
        val shell = TerminalBuffer()
        for (mode in listOf("\u001b[?1h", "\u001b[?1l")) {
            shell.append(mode)
            for (key in TerminalKey.entries) assertNull(viewer.line(shell.keyBytes(key)))
            assertFalse(viewer.sending)
        }
        val line = JSONObject(checkNotNull(viewer.line("中文")))
        assertEquals(1, line.getInt("seq"))
        assertEquals("中文", line.getString("text"))
    }

    @Test fun oldViewerAndInvalidLinesRemainReadOnly(){
        val v=TerminalViewer()
        v.accept(challenge){}
        v.accept(ok){}
        assertNull(v.requestInput())
        assertNull(v.line("x"))
        for(text in listOf("x\n","x\r","x\u001b","x\u0000","x\u202e","x\u2028","x".repeat(4097),"\ud801"))
            assertFalse(TerminalViewer.validLine(text))
        assertTrue(TerminalViewer.validLine("测试 🧪"))
        assertTrue(TerminalViewer.validLine("x".repeat(4096)))
    }
}
