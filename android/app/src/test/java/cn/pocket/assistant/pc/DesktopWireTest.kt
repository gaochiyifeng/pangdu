package cn.pocket.assistant.pc
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopWireTest {
    private var now=0L
    private val peer=DesktopWire { now }
    private val ask="""{"type":"confirm","code":"345678"}"""
    private val attach="""{"type":"attached","control":false}"""
    private val enable="""{"type":"control","enabled":true}"""
    private val frame="""{"type":"frame","id":1,"width":960,"height":540,"jpeg":"/9j/2Q=="}"""
    private fun frameAt(id:Int)=JSONObject(frame).put("id",id).toString()
    private val share = """{"type":"sharedText","text":"从电脑发送"}"""
    private fun attachText() {
        peer.receive(ask)
        peer.receive(JSONObject(attach).put("sharedText", true).toString())
        peer.receive(frame)
        assertTrue(JSONObject(peer.ack(1)).getBoolean("sharedText"))
        peer.receive(enable)
        peer.receive(frameAt(2))
    }

    @Test fun sharedTextOnlyAfterHandshakeAndFreshConsent() {
        val old = DesktopWire { now }
        old.receive(ask); old.receive(attach); old.receive(enable); old.receive(frame)
        assertFalse(JSONObject(old.ack(1)).has("sharedText"))
        assertThrows(IllegalArgumentException::class.java) { old.receive(share) }
        attachText()
        peer.receive(share)
        val first = requireNotNull(peer.currentOffer())
        peer.receive(share.replace("从电脑发送","意外替换"))
        assertSame(first, peer.currentOffer())
        assertEquals("从电脑发送", peer.resolveOffer(first, true))
        assertNull(peer.resolveOffer(first, true))
        peer.receive(share)
        val second = requireNotNull(peer.currentOffer())
        assertNull(peer.resolveOffer(first, true))
        assertNull(peer.resolveOffer(second, false))
        assertNull(peer.currentOffer())
        for (bad in listOf("", "x".repeat(257), "a\nb", "a\u202eb")) {
            assertThrows(IllegalArgumentException::class.java) {
                peer.receive(JSONObject(share).put("text",bad).toString())
            }
        }
    }
    @Test fun textExpiresWithFrameGrantOrPreviewTimeout() {
        attachText()
        peer.receive(share)
        val candidate = requireNotNull(peer.currentOffer())
        peer.receive(enable.replace("true", "false")); peer.receive(share)
        assertNull(peer.resolveOffer(candidate,true))
        peer.receive(enable); peer.receive(share)
        assertNull(peer.currentOffer())
        peer.receive(frameAt(3)); peer.receive(share)
        now += DesktopWire.FRAME_TTL_MS
        peer.receive(frameAt(4))
        assertNull(peer.currentOffer())
        peer.receive(share)
        val pending = requireNotNull(peer.currentOffer())
        repeat(30) { now += 1000; peer.receive(frameAt(it+5)) }
        assertNull(peer.resolveOffer(pending,true))
        peer.receive(share)
        peer.receive("""{"type":"error","code":"REVOKED"}""")
        assertNull(peer.currentOffer())
    }
    @Test fun changingMonitorRequiresFreshChallengeAndInputGrant() {
        peer.receive(ask); peer.receive(attach); peer.receive(enable); peer.receive(frame)
        assertNotNull(peer.gesture(1,"tap"))
        peer.receive("""{"type":"error","code":"REVOKED"}""")
        assertTrue(peer.ended && !peer.control && peer.notice.contains("重新连接"))
        for (late in listOf(ask, attach, enable, frameAt(2))) assertNull(peer.receive(late))
        assertNull(peer.gesture(1,"tap"))
        assertNull(peer.gesture(2,"text",text="旧窗口"))
        val next=DesktopWire { now }
        next.receive(ask.replace("345678","654321")); next.receive(attach); next.receive(frame)
        assertNull(next.gesture(1,"tap"))
        next.receive(enable)
        assertNull(next.gesture(1,"tap"))
        next.receive(frameAt(2))
        assertNotNull(next.gesture(2,"tap"))
    }
    @Test fun textValidationMatchesPreviewAndWindowsUnicodeLimits() {
        peer.receive(ask); peer.receive(attach); peer.receive(enable); peer.receive(frame)
        for (bad in listOf("", "a\nb", "a\tb", "\u2028", "\u202e", "\u2067", "\uD800", "x".repeat(257))) {
            assertFalse(validDesktopText(bad))
            assertNull(peer.gesture(1,"text",text=bad))
        }
        val ok = "文本🙂".repeat(64)
        assertTrue(validDesktopText(ok))
        assertEquals(ok, JSONObject(peer.gesture(1,"text",text=ok)!!).getString("text"))
    }
    @Test fun motionAndShortcutsRequireCapabilityFreshFrameAndConsent() {
        val old = DesktopWire { now }
        old.receive(ask); old.receive(attach); old.receive(enable); old.receive(frame)
        assertTrue(old.canInteract(1))
        for (name in listOf("hover","drag","CTRL_A","SHIFT_TAB","CTRL_F")) {
            assertNull(old.gesture(1,name,20,30,"200,300"))
        }
        peer.receive(ask); peer.receive(JSONObject(attach).put("inputV2",true).toString())
        peer.receive(frame); peer.receive(enable)
        assertNull(peer.gesture(1,"hover"))
        peer.receive(frameAt(2))
        val drag = JSONObject(peer.gesture(2,"drag",20,30,"200,300")!!)
        assertEquals(200,drag.getInt("endX"))
        assertEquals(300,drag.getInt("endY"))
        for (end in listOf("20,30","-1,1","1,10001","1,3,5","1","a,4")) {
            assertNull(peer.gesture(2,"drag",20,30,end))
        }
        assertNotNull(peer.gesture(2,"hover",1,10000))
        assertNotNull(peer.gesture(2,"CTRL_F"))
        assertNull(peer.gesture(2,"CTRL_V"))
        now=1800L
        assertNull(peer.gesture(2,"SHIFT_TAB"))
        peer.receive(frameAt(3)); peer.receive(enable.replace("true","false"))
        assertNull(peer.gesture(3,"drag",12,13,"10,11"))
    }
    @Test fun oldAssistantUsesLegacyAcksAndNewAssistantAcceptsOnlyNegotiatedProfiles() {
        peer.receive(ask)
        peer.receive(attach)
        peer.receive(frame)
        assertFalse(JSONObject(peer.ack(1,DisplayProfile.SHARP)).has("profile"))
        val modern=DesktopWire()
        modern.receive(ask)
        modern.receive(JSONObject(attach).put("profiles",true).toString())
        modern.receive(frame)
        for(profile in DisplayProfile.entries) {
            val msg=JSONObject(modern.ack(1,profile))
            assertEquals(profile.code,msg.getString("profile"))
            assertFalse(modern.control)
        }
    }
    @Test fun explicitApprovalIsRequiredForEveryConnection(){
        for(invalid in listOf(attach,enable,frame,ask.replace("345678","wrong"))){
            assertThrows(IllegalArgumentException::class.java){DesktopWire().receive(invalid)}
        }
        peer.receive(ask)
        assertTrue(peer.notice.contains("345678"))
        assertThrows(IllegalArgumentException::class.java){peer.receive(attach.replace("false","true"))}
        peer.receive(attach)
        val first=peer.receive(frame)!!
        assertEquals(960,first.width)
        assertEquals("ack",JSONObject(peer.ack(first.id)).getString("type"))
        assertNull(peer.gesture(1,"tap"))
        peer.receive(enable)
        assertTrue(peer.control)
        assertTrue(peer.isFresh(1))
        assertFalse(peer.canInteract(1))
        assertNull(peer.gesture(1,"text",text="你好"))
        assertThrows(IllegalArgumentException::class.java){peer.receive(frame)}
        peer.receive(frameAt(2))
        assertTrue(peer.canInteract(2))
        assertEquals("pointer",JSONObject(peer.gesture(2,"right",10,20)!!).getString("type"))
        assertEquals("你好",JSONObject(peer.gesture(2,"text",text="你好")!!).getString("text"))
        assertEquals("ENTER",JSONObject(peer.gesture(2,"ENTER")!!).getString("key"))
        assertNull(peer.gesture(2,"text",text="你好\n"))
        assertNull(peer.gesture(2,"text",text="\u202e"))
        assertNull(peer.gesture(2,"right",0,-1))
        assertNull(peer.gesture(2,"OTHER"))
        assertNull(peer.gesture(1,"tap"))
        peer.receive(enable.replace("true","false"))
        assertNull(peer.gesture(2,"tap"))
        peer.receive("""{"type":"error","code":"LOCKED"}""")
        peer.receive(enable)
        assertFalse(peer.control)
        assertTrue(peer.ended)
    }
    @Test fun staleFramesRejectEveryInputUntilAFreshFrameArrives(){
        peer.receive(ask)
        peer.receive(attach)
        peer.receive(enable)
        assertFalse(peer.canInteract(0))
        assertFalse(peer.isFresh(0))
        peer.receive(frame)
        now=1799
        assertNotNull(peer.gesture(1,"tap"))
        now=1800
        assertTrue(peer.control)
        assertFalse(peer.isFresh(1))
        assertFalse(peer.canInteract(1))
        assertNull(peer.gesture(1,"tap"))
        assertNull(peer.gesture(1,"ENTER"))
        assertNull(peer.gesture(1,"text",text="你好"))
        peer.receive(frameAt(2))
        assertFalse(peer.isFresh(1))
        assertTrue(peer.canInteract(2))
        assertNotNull(peer.gesture(2,"tap"))
    }
    @Test fun slowDecodeAndLateAcknowledgementDoNotExtendTheInputWindow(){
        peer.receive(ask)
        peer.receive(attach)
        peer.receive(enable)
        now=10000
        val decoded=peer.receive(frame)!!
        now+=1800
        // Acknowledge even a late decode so Windows can send a new frame.
        assertEquals(decoded.id, JSONObject(peer.ack(decoded.id)).getInt("id"))
        assertFalse(peer.canInteract(decoded.id))
        assertNull(peer.gesture(decoded.id,"ENTER"))
        peer.receive(frameAt(2))
        now+=1799
        assertTrue(peer.canInteract(2))
        assertNull(peer.gesture(1,"tap"))
    }
    @Test fun regrantCannotReuseAReadOnlyFrameOrAFrameFromAnEarlierGrant(){
        peer.receive(ask)
        peer.receive(attach)
        peer.receive(enable)
        peer.receive(frame)
        assertTrue(peer.canInteract(1))
        peer.receive(enable.replace("true","false"))
        assertFalse(peer.canInteract(1))
        peer.receive(enable)
        assertFalse(peer.canInteract(1))
        peer.receive(frameAt(2))
        assertTrue(peer.canInteract(2))
        peer.receive(enable.replace("true","false"))
        peer.receive(frameAt(3))
        peer.receive(enable)
        assertTrue(peer.isFresh(3))
        assertFalse(peer.canInteract(3))
        peer.receive(frameAt(4))
        assertTrue(peer.canInteract(4))
        peer.receive("""{"type":"error","code":"REVOKED"}""")
        assertFalse(peer.isFresh(4))
        assertFalse(peer.canInteract(4))
        assertNull(peer.gesture(4,"tap"))
    }
    @Test fun frameLimitsAndMalformedImagesAreRejected(){
        for(bad in listOf(frame.replace("960","9999"),frame.replace("540","0"),frame.replace("/9j/2Q==","AAAAAA=="))){
            val v=DesktopWire()
            v.receive(ask)
            v.receive(attach)
            assertThrows(IllegalArgumentException::class.java){v.receive(bad)}
        }
    }
    @Test fun viewportDoesNotClickOutsideTheMonitor(){
        val view=DesktopViewport.fit(1000,1200,1600,800,1f,0f,0f)
        assertNull(view.pointer(250f,250f))
        assertEquals(5000 to 5000,view.pointer(500f,600f))
        val zoom=DesktopViewport.fit(1000,1200,1600,800,3f,99999f,-99999f)
        assertEquals(0 to 10000,zoom.pointer(0f,1200f))
    }
}
