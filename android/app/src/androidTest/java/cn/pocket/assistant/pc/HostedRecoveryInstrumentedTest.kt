package cn.pocket.assistant.pc

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Emulator-only ACP loopback, temporary app preferences and Keystore alias. */
class HostedRecoveryInstrumentedTest {
    @Test(timeout=100000) fun interruptedSessionResumesOnceAndUserDisconnectStopsRecovery() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("recovery_fixture"))
        val test=InstrumentationRegistry.getInstrumentation()
        val source=test.targetContext
        val prefix="recovery-fixture-"+UUID.randomUUID()
        val bookmark=Computer(name="隔离测试", host="10.0.2.2", user="qa",port=args.getString("recovery_fixture")!!.toInt(),
            fingerprint=args.getString("recovery_pin")!!).checked()
        val app=object:Application(){
            init { attachBaseContext(source) }
            override fun getSharedPreferences(name:String,mode:Int):SharedPreferences =
                source.getSharedPreferences(prefix,mode)
        }
        val store=ViewModelStore()
        lateinit var vm:ComputerSession
        fun until(condition:()->Boolean) {
            val end=SystemClock.elapsedRealtime()+30000
            while(SystemClock.elapsedRealtime()<end){
                var ok=false
                test.runOnMainSync{ ok=condition() }
                if(ok)return
                SystemClock.sleep(40)
            }
            fail("timed out: "+vm.status)
        }
        try {
            val pc=bookmark.copy(pairedPhone=PairingKey.get(bookmark.id,true).id).checked()
            PhoneKey.get(pc.id,true)
            test.runOnMainSync{
                vm=ComputerSession(app)
                store.put("test",vm)
                vm.remember(pc)
                vm.connect("",true,AgentSpec.CODEX,"C:/fixture",keep=true,autoResume=true)
            }
            until{vm.ready && vm.activeVisit!=null}
            val original=vm.activeVisit
            test.runOnMainSync {vm.send("单次请求")}
            until{vm.ready && vm.status.contains("已接回") && vm.terminal.contains("恢复完成")}
            test.runOnMainSync {
                assertEquals(original,vm.activeVisit)
                assertEquals(1,vm.agentHistory.size)
                assertFalse(vm.awaiting)
                vm.disconnect()
            }
            SystemClock.sleep(2500)
            test.runOnMainSync{
                assertFalse(vm.connected || vm.starting)
                assertNull(vm.permission)
                assertNull(vm.activeVisit)
            }
        }finally{
            test.runOnMainSync{store.clear()}
            source.deleteSharedPreferences(prefix)
            PairingKey.remove(bookmark.id)
            PhoneKey.remove(bookmark.id)
        }
    }
}
