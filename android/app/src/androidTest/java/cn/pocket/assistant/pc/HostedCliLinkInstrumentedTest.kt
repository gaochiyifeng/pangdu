package cn.pocket.assistant.pc

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Only emulator_hosted_cli.py supplies these arguments. No real CLI, desktop grant or account. */
class HostedCliLinkInstrumentedTest {
    @Test(timeout = 110000) fun singleTurnThenDisconnectResumeCancelAndStopHost() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("cli_fixture"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val source = inst.targetContext
        val stage = args.getString("cli_stage")
        require(stage == "start" || stage == "return")
        val prefix = "cli-fixture-" + UUID.fromString(args.getString("cli_trial"))
        val prefs = source.getSharedPreferences(prefix, 0)
        var handedOff = false
        val app = object : Application() {
            init { attachBaseContext(source) }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                source.getSharedPreferences(prefix, mode)
        }
        val bookmark = Computer(name = "临时回环", host = "10.0.2.2", user = "qa",
            port = args.getString("cli_fixture")!!.toInt(), fingerprint = args.getString("cli_pin")!!).checked()
        val expectedFolder = String(Base64.getUrlDecoder().decode(args.getString("cli_dir")!!), Charsets.UTF_8)
        require(expectedFolder.substringAfterLast('/').startsWith("pangdu-cli-fixture-"))
        val store = ViewModelStore()
        lateinit var vm: ComputerSession
        fun until(stage: String, condition: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 25000
            while (SystemClock.elapsedRealtime() < end) {
                var ok = false
                inst.runOnMainSync { ok = condition() }
                if (ok) return
                SystemClock.sleep(40)
            }
            fail("timeout at $stage, status=" + vm.status)
        }
        fun download(number: Int, body: String): HostedReport {
            val expected = body.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
            lateinit var report: HostedReport
            var delivered: ByteArray? = null
            var calls = 0
            var onMain = false
            inst.runOnMainSync {
                report = checkNotNull(vm.report)
                assertEquals(number, report.promptId)
                assertEquals(expected.size, report.bytes)
                assertEquals(digest, report.sha256)
                assertTrue(vm.fetchReport(report) {
                    calls++
                    onMain = Looper.myLooper() == Looper.getMainLooper()
                    delivered = it?.copyOf()
                })
            }
            until("report $number download") { calls > 0 }
            assertTrue(onMain)
            assertEquals(1, calls)
            assertArrayEquals(expected, delivered)
            return report
        }
        lateinit var cwd: String
        try {
            if (stage == "start") {
                val pc = bookmark.copy(pairedPhone = PairingKey.get(bookmark.id, true).id).checked()
                PhoneKey.get(pc.id, true)
                inst.runOnMainSync {
                    vm = ComputerSession(app)
                    store.put("test", vm)
                    vm.remember(pc)
                    vm.inspectWorkspace(password = "", useKey = true)
                    assertTrue(vm.starting)
                    assertFalse(vm.connected)
                }
                until("workspace lookup") {
                    assertFalse(vm.connected)
                    !vm.starting && vm.detectedWorkspace != null
                }
                inst.runOnMainSync {
                    val detected = checkNotNull(vm.detectedWorkspace)
                    assertEquals(AgentSpec.CODEX_CLI, detected.agent)
                    cwd = detected.directory.replace('\\', '/')
                    assertEquals(expectedFolder, cwd)
                    assertNull(vm.activeVisit)
                    assertTrue(vm.agentHistory.isEmpty())
                    vm.connect("", true, detected.agent, cwd, keep = true, autoResume = true)
                }
                until("ready") { vm.ready && vm.activeVisit != null }
                val original = vm.activeVisit
                inst.runOnMainSync { vm.send("首轮测试") }
                until("first reply") { !vm.awaiting && vm.report?.promptId == 3 && vm.terminal.contains("本机答复 首轮测试") }
                val first = download(3, "本机答复 首轮测试")
                inst.runOnMainSync {
                    vm.send("slow")
                    assertTrue(vm.awaiting)
                    assertNull(vm.report)
                }
                // The harness drops SSH only after the simulated executable confirms it is running.
                until("same busy grant") { vm.ready && vm.awaiting && vm.status.contains("已接回") &&
                    vm.terminal.contains("本机答复 首轮测试") }
                inst.runOnMainSync {
                    assertEquals(original, vm.activeVisit)
                    assertEquals(1, vm.agentHistory.size)
                    assertNull(vm.report)
                    vm.stop()
                }
                until("cancelled") { vm.ready && !vm.awaiting && vm.terminal.contains("任务已停止") }
                inst.runOnMainSync {
                    assertNull(vm.report)
                    assertFalse(vm.fetchReport(first) { fail("stale report callback") })
                    vm.send("停止后重试")
                }
                until("next reply") { !vm.awaiting && vm.report?.promptId == 5 && vm.terminal.contains("本机答复 停止后重试") }
                inst.runOnMainSync {
                    vm.send("离线报告")
                    assertTrue(vm.awaiting)
                    assertNull(vm.report)
                }
                // The fixture withholds the answer until both transports are closed and the host is detached.
                until("second disconnect") { vm.starting && !vm.connected }
                inst.runOnMainSync { store.clear() }
                val entry = prefs.getString("visits_" + pc.id, null)!!
                assertFalse(entry.contains(first.instance) || entry.contains("离线报告") || entry.contains("pangdu-cli-fixture-"))
                assertTrue(prefs.edit().putInt("origin_pid", android.os.Process.myPid()).putString("visit",original).commit())
                handedOff = true
                return
            }
            // A second instrumentation invocation must actually run in a fresh application process.
            assertNotEquals(prefs.getInt("origin_pid", -1), android.os.Process.myPid())
            val original = requireNotNull(prefs.getString("visit", null))
            lateinit var pc: Computer
            lateinit var prev: AgentVisit
            inst.runOnMainSync {
                vm = ComputerSession(app)
                store.put("test", vm)
                pc = vm.computers.single()
                assertTrue(pc.host==bookmark.host && pc.port==bookmark.port && pc.fingerprint==bookmark.fingerprint)
                vm.select(pc)
                prev = vm.agentHistory.single()
                assertEquals(original, prev.id)
                assertTrue(prev.directory.isEmpty() && prev.resumeTag.isNotEmpty())
                vm.rejoin(pc.id, original, "", useKey = true)
                assertTrue(vm.starting)
            }
            until("report on resume") {
                vm.ready && !vm.awaiting && vm.report?.promptId == 6 && vm.status.contains("已接回")
            }
            val longBody = "# 离线报告\n\n" + "- 断网期间继续处理，完整保留中文报告内容。\n".repeat(320) + "\n末行校验通过 ✓\n"
            assertTrue(longBody.length > 4000)
            val restored = download(6, longBody)
            assertEquals(prev.resumeTag, HostedRejoin.tag(restored.instance))
            val beforeStop = prefs.getString("visits_" + pc.id, null)!!
            cwd = expectedFolder
            inst.runOnMainSync {
                assertEquals(original, vm.activeVisit)
                assertEquals(1, vm.agentHistory.size)
                vm.endHosted()
            }
            until("end hosted") { !vm.connected && !vm.starting }
            // Simulate another phone process still holding the old shortcut, after a new grant starts.
            assertFalse(prefs.getString("visits_" + pc.id, null)!!.contains("resumeTag"))
            prefs.edit().putString("visits_" + pc.id, beforeStop).commit()
            inst.runOnMainSync {
                vm.select(pc)
                vm.rejoin(pc.id, original, "", useKey = true)
            }
            until("reject replaced grant") { !vm.starting && !vm.connected && vm.status.contains("已结束或已更换") }
            // The fixture starts a separate grant for active revocation and denies the former phone afterwards.
            inst.runOnMainSync {
                assertTrue(vm.agentHistory.single().resumeTag.isEmpty())
                assertFalse(vm.ready || vm.awaiting)
                assertNull(vm.report)
                vm.connect("", true, AgentSpec.CODEX_CLI, cwd, keep = true)
            }
            until("new grant") { vm.ready && vm.connected }
            inst.runOnMainSync { vm.send("撤销测试") }
            until("revocation closes channel") { !vm.connected && !vm.starting }
            inst.runOnMainSync { vm.connect("", true, AgentSpec.CODEX_CLI, cwd, keep = true) }
            until("revoked phone denied") { !vm.connected && !vm.starting && vm.status == PairingRejected.Reason.DENIED.hint }
            inst.runOnMainSync {
                assertFalse(vm.ready || vm.awaiting)
                assertNull(vm.report)
            }
        } finally {
            inst.runOnMainSync { store.clear() }
            if (!handedOff) {
                val cleanupId = runCatching { vm.computers.single().id }.getOrDefault(bookmark.id)
                source.deleteSharedPreferences(prefix)
                PairingKey.remove(cleanupId)
                PhoneKey.remove(cleanupId)
            }
        }
    }
}
