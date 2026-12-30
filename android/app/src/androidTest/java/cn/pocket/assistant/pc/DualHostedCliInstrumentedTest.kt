package cn.pocket.assistant.pc

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.core.ToolCall
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Base64
import java.util.UUID

/** Debug emulator, two temporary mock executables, two different projects and one temporary phone key. */
class DualHostedCliInstrumentedTest {
    @Test(timeout = 100000) fun reconnectAndStopOneWhileTheOtherFinishesPrivately() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("dual_port"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val namespace = "dual-" + UUID.randomUUID()
        val app = object : Application() {
            init { attachBaseContext(context) }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(namespace, mode)
        }
        val folder = String(Base64.getUrlDecoder().decode(args.getString("dual_dir")!!), Charsets.UTF_8)
        require(folder.substringAfterLast('/').startsWith("pangdu-dual-fixture-"))
        val target = Computer(name="双任务回环",host="10.0.2.2",user="qa",
            port=args.getString("dual_port")!!.toInt(),fingerprint=args.getString("dual_pin")!!).checked()
        val lifecycle = ViewModelStore()
        lateinit var a: ComputerSession
        lateinit var b: ComputerSession
        fun waitFor(stage: String, condition: () -> Boolean) {
            val stop=SystemClock.elapsedRealtime()+24000
            while (SystemClock.elapsedRealtime()<stop) {
                var passed=false
                inst.runOnMainSync { passed=condition() }
                if (passed) return
                SystemClock.sleep(40)
            }
            fail("Timed out at $stage. First=" + a.status + " second=" + b.status)
        }
        try {
            val pc=target.copy(pairedPhone=PairingKey.get(target.id,true).id).checked()
            PhoneKey.get(pc.id,true)
            val payload=JSONObject().put("pc",pc.id).put("agent","CLAUDE_CLI")
                .put("slot",2).put("dir","$folder/beta").put("prompt","beta-wait")
            val start=JSONObject(PcRequests.execute(ToolCall("fixed","pc_run_agent",payload.toString()),namespace,true,listOf(pc)))
            val item=PcRequests.pending(pc.id).single { it.id == start.getString("session") }
            assertEquals(2,item.slot)
            inst.runOnMainSync {
                a=ComputerSession(app); b=ComputerSession(app,2)
                lifecycle.put("alpha",a);lifecycle.put("beta",b)
                a.linkSlots(b)
                a.remember(pc); b.select(pc)
                a.connect("",true,item.agent,item.dir,keep=true,request=item)
                assertFalse(a.starting)
                a.connect("",true,AgentSpec.CODEX_CLI,"$folder/alpha",keep=true,autoResume=true)
            }
            waitFor("first handshake") { a.ready && a.activeVisit!=null }
            val original = a.activeVisit
            inst.runOnMainSync { b.connect("",true,item.agent,item.dir,keep=true,request=item) }
            waitFor("second handshake") { b.ready && b.activeVisit!=null && b.proposal===item }
            val other=b.activeVisit
            inst.runOnMainSync {
                assertNotEquals(original,other)
                assertTrue(a.agentHistory.all { it.slot==1 } && b.agentHistory.all { it.slot==2 })
                a.send("alpha-wait")
                b.decideProposal(true,share=false)
                assertTrue(a.awaiting && b.awaiting)
            }
            // The harness detaches A only after both mock children are actually running.
            waitFor("rejoin") { a.ready && a.awaiting && a.status.contains("已接回") }
            inst.runOnMainSync {
                assertEquals(original,a.activeVisit)
                assertEquals(other,b.activeVisit)
                assertTrue(b.ready && b.awaiting)
                a.stop()
            }
            waitFor("cancel only A") { a.ready && !a.awaiting && a.terminal.contains("任务已停止") }
            waitFor("B report") { b.ready && !b.awaiting && b.report?.promptId==3 }
            inst.runOnMainSync {
                assertNull(a.report)
                assertFalse(a.terminal.contains("BETA-RESULT-5931"))
                assertFalse(b.terminal.contains("alpha-wait"))
                assertTrue(b.terminal.contains("BETA-RESULT-5931"))
                val statusCall = ToolCall("fixed","pc_agent_status",JSONObject().put("session",item.id).toString())
                val response=JSONObject(PcRequests.execute(statusCall,namespace,true,listOf(pc)))
                assertEquals("completed",response.getString("state"))
                assertFalse(response.has("reply"))
                assertFalse(response.toString().contains("BETA-RESULT-5931"))
                assertFalse(JSONObject(PcRequests.execute(statusCall,namespace+"-other",true,listOf(pc))).getBoolean("ok"))
                a.endHosted()
            }
            waitFor("A closed") { !a.connected && !a.starting }
            inst.runOnMainSync {
                assertTrue(b.connected && b.ready && b.activeVisit==other)
                assertEquals(3,b.report?.promptId)
                b.endHosted()
            }
            waitFor("B closed") { !b.connected && !b.starting }
        } finally {
            inst.runOnMainSync { lifecycle.clear() }
            PcRequests.discardConversation(namespace)
            context.deleteSharedPreferences(namespace)
            PairingKey.remove(target.id); PhoneKey.remove(target.id)
        }
    }
}
