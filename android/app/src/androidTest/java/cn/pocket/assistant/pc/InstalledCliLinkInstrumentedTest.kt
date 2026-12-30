package cn.pocket.assistant.pc

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.os.Process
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

/** Two debug emulator invocations. Only the local fixture supplies replies, prompts and SSH pin. */
class InstalledCliLinkInstrumentedTest {
    @Test(timeout = 300_000)
    fun installedToolRecoversAcrossDisconnectsAndProcessReplacement() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk", ignoreCase = true) && args.containsKey("cli_fixture"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val source = inst.targetContext
        val stage = args.getString("cli_stage")
        require(stage == "start" || stage == "return")
        val agent = AgentSpec.valueOf(requireNotNull(args.getString("cli_agent")))
        require(agent == AgentSpec.CODEX_CLI || agent == AgentSpec.CLAUDE_CLI)
        val trial = UUID.fromString(requireNotNull(args.getString("cli_trial")))
        val folder = String(Base64.getUrlDecoder().decode(requireNotNull(args.getString("cli_dir"))), Charsets.UTF_8)
            .replace('\\', '/')
        require(Regex("""[A-Za-z]:/(?:[^/\r\n]+/)*pangdu-local-cli-[A-Za-z0-9_-]+/project""").matches(folder))
        require(folder.split('/').none { it == "." || it == ".." })
        val bookmark = Computer(
            name = "隔离命令行测试", host = "10.0.2.2", user = "qa",
            port = requireNotNull(args.getString("cli_fixture")).toInt(),
            fingerprint = requireNotNull(args.getString("cli_pin")).also { require(it.isNotBlank()) }
        ).checked()
        val prefix = "installed-cli-${agent.name}-$trial"
        val prefs = source.getSharedPreferences(prefix, 0)
        val app = object : Application() {
            init { attachBaseContext(source) }
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                source.getSharedPreferences(prefix, mode)
        }
        val store = ViewModelStore()
        var handedOff = false
        var cleanupId: String? = null
        lateinit var vm: ComputerSession

        // Re-throw assertion failures on the test thread so cleanup still runs.
        fun <T> main(block: () -> T): T {
            var result: Result<T>? = null
            inst.runOnMainSync { result = runCatching(block) }
            return checkNotNull(result).getOrThrow()
        }

        fun until(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 75_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (main(condition)) return
                SystemClock.sleep(25)
            }
            fail("Timeout at $label (connected, starting, ready, awaiting) = " +
                main { listOf(vm.connected, vm.starting, vm.ready, vm.awaiting) })
        }

        fun answer(n: Int) = "# 胖嘟报告\n\n第${n}次验证通过 ✓"

        fun send(n: Int) = main {
            require(n in 4..7)
            assertTrue(vm.connected && vm.ready && vm.hosted && !vm.awaiting)
            assertEquals(agent, vm.mode)
            vm.send("胖嘟本地联调 第${n}轮 仅返回测试消息")
            assertTrue(vm.awaiting)
            assertNull(vm.report)
        }

        fun download(n: Int): HostedReport {
            until("round $n report") {
                vm.ready && !vm.awaiting && vm.report?.promptId == n && vm.terminal.contains(answer(n))
            }
            var delivered: ByteArray? = null
            var calls = 0
            var onMain = false
            val report = main {
                val current = checkNotNull(vm.report)
                assertEquals(n, current.promptId)
                assertEquals(vm.agentHistory.single().resumeTag, HostedRejoin.tag(current.instance))
                assertTrue(vm.fetchReport(current) { bytes ->
                    calls++
                    onMain = Looper.myLooper() == Looper.getMainLooper()
                    delivered = bytes?.copyOf()
                })
                current
            }
            until("round $n download") { calls != 0 }
            val bytes = checkNotNull(delivered)
            assertTrue(onMain)
            assertEquals(1, calls)
            assertEquals(report.bytes, bytes.size)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(report.sha256, digest)
            // The installed programs differ in trailing line endings. Integrity covers every original byte.
            assertEquals(answer(n), bytes.toString(Charsets.UTF_8).trimEnd('\r', '\n'))
            return report
        }

        fun assertUnavailable(previous: HostedReport) {
            assertNull(vm.report)
            assertFalse(vm.fetchReport(previous) { fail("stale report callback") })
        }

        fun awaitDrop(n: Int, clearBeforeRetry: Boolean = false) {
            // Observe the disconnect itself. The prior attachment can already have a recovery status.
            until("round $n SSH loss") {
                if (!vm.starting || vm.connected || !vm.status.contains("连接中断")) return@until false
                assertFalse(vm.ready || vm.awaiting)
                assertNull(vm.report)
                if (clearBeforeRetry) store.clear()
                true
            }
        }

        fun awaitRecovery(n: Int, visit: String, busy: Boolean) {
            until("round $n automatic rejoin") {
                vm.connected && vm.ready && vm.awaiting == busy && vm.status.contains("已接回原会话") &&
                    vm.terminal.contains("已恢复电脑上的会话") && vm.terminal.contains(answer(3))
            }
            main {
                assertEquals(visit, vm.activeVisit)
                assertEquals(visit, vm.agentHistory.single().id)
                assertFalse(vm.terminal.contains("胖嘟本地联调 第${n}轮"))
                assertFalse(vm.terminal.contains("private-local-error") || vm.terminal.contains("pangdu-loopback-only"))
            }
        }

        try {
            main {
                vm = ComputerSession(app)
                store.put("installed-cli", vm)
            }
            if (stage == "start") {
                check(prefs.all.isEmpty())
                cleanupId = bookmark.id
                val pc = bookmark.copy(pairedPhone = PairingKey.get(bookmark.id, true).id).checked()
                PhoneKey.get(pc.id, true)
                main {
                    vm.remember(pc)
                    vm.inspectWorkspace(password = "", useKey = true)
                    assertTrue(vm.starting)
                    assertFalse(vm.connected)
                }
                until("workspace lookup") {
                    assertFalse(vm.connected)
                    !vm.starting && vm.detectedWorkspace != null
                }
                main {
                    val workspace = checkNotNull(vm.detectedWorkspace)
                    assertEquals(agent, workspace.agent)
                    assertEquals(folder, workspace.directory.replace('\\', '/'))
                    assertNull(vm.activeVisit)
                    assertTrue(vm.agentHistory.isEmpty())
                }
                val log = "PANGDU LOG\nOK 2\nERROR 1\n"
                val bytes = log.toByteArray(Charsets.UTF_8)
                val size = bytes.size.toLong()
                val digest = bytes.inputStream().use { ResumableTransfer.hash(it, size) { true } }
                val offer = ResumableOffer("qa-log.txt", size, digest)
                PcTerminal().use { session ->
                    PhoneLoginChoice.connect(session, app, pc, null, PhoneKey.get(pc.id))
                    val proof = PairingKey.get(pc.id, false)
                    val channel = session.fileTransfer().buffered()
                    proof.exchange(channel, session::write, pc, "")
                    var saved = false
                    val wire = ResumableTransfer(channel, session::write, session::writeFileBlock, { true }) {
                        // Only a matching SAVED receipt completes the upload.
                        if (it == 100) saved = true
                    }
                    wire.send(offer) { bytes.inputStream() }
                    assertTrue("missing SAVED receipt", saved)
                }
                val body = bytes.inputStream().use { VerifiedUploadText.read(offer, it) {} }
                assertEquals(log, body)
                main {
                    assertTrue(vm.prepareMaterial(pc, "qa-log.txt", body))
                    vm.connect("", true, agent, folder, keep = true, autoResume = true)
                }
                until("initial grant") { vm.ready && vm.activeVisit != null && vm.terminal.contains("已接入电脑托管会话") }
                val visit = main { checkNotNull(vm.activeVisit) }
                main {
                    assertTrue(vm.connected && vm.ready && vm.hosted && !vm.awaiting)
                    assertEquals(agent, vm.mode)
                    val material = checkNotNull(vm.material)
                    val grant = checkNotNull(vm.materialTarget)
                    assertFalse(vm.sendMaterial(material, "wrong-grant", "stale"))
                    assertFalse(vm.sendMaterial(material, grant, "x".repeat(16000)))
                    assertTrue(vm.sendMaterial(material, grant, "胖嘟本地联调 第3轮 仅返回测试消息"))
                    assertFalse(vm.sendMaterial(material, grant, "duplicate"))
                    assertNull(vm.material)
                    assertFalse(vm.terminal.contains("PANGDU LOG"))
                    assertTrue(vm.awaiting)
                    assertNull(vm.report)
                }
                val first = download(3)
                main { assertFalse(vm.terminal.contains("PANGDU LOG")) }
                send(4)
                awaitDrop(4)
                awaitRecovery(4, visit, busy = true)
                main {
                    assertUnavailable(first)
                    vm.stop()
                }
                until("round 4 cancelled") { vm.ready && !vm.awaiting && vm.terminal.contains("任务已停止") }
                main {
                    assertUnavailable(first)
                    assertFalse(vm.terminal.contains(answer(4)))
                }
                send(5)
                awaitDrop(5, clearBeforeRetry = true)
                val history = checkNotNull(prefs.getString("visits_" + pc.id, null))
                assertFalse(history.contains(first.instance) || history.contains("pangdu-local-cli-") ||
                    history.contains("胖嘟本地联调") || history.contains("胖嘟报告"))
                // Synchronously flush the saved contact and visit before the first process exits.
                assertTrue(prefs.edit().putInt("origin_pid", Process.myPid()).putString("visit", visit)
                    .putString("fixture_pc", pc.id).commit())
                handedOff = true
                return
            }

            val pc = main { vm.computers.single() }
            require(pc.id == prefs.getString("fixture_pc", null))
            require(pc.host == bookmark.host && pc.altHost.isEmpty() && pc.port == bookmark.port &&
                pc.user == bookmark.user && pc.fingerprint == bookmark.fingerprint)
            cleanupId = pc.id
            val previousPid = prefs.getInt("origin_pid", -1)
            assertTrue(previousPid > 0 && previousPid != Process.myPid())
            val visit = checkNotNull(prefs.getString("visit", null))
            val previous = main {
                vm.select(pc)
                val saved = vm.agentHistory.single()
                assertEquals(agent, saved.agent)
                assertEquals(visit, saved.id)
                assertTrue(saved.hosted && saved.directory.isEmpty() && saved.resumeTag.isNotEmpty())
                vm.rejoin(pc.id, visit, "", useKey = true, autoResume = true)
                assertTrue(vm.starting)
                saved
            }
            until("rejoin after process replacement") {
                vm.ready && !vm.awaiting && vm.status.contains("已接回上次托管") &&
                    vm.terminal.contains("已恢复电脑上的会话") && vm.terminal.contains(answer(3))
            }
            val fifth = download(5)
            assertEquals(previous.resumeTag, HostedRejoin.tag(fifth.instance))
            main { assertEquals(visit, vm.activeVisit) }
            send(6)
            awaitDrop(6)
            awaitRecovery(6, visit, busy = false)
            main {
                assertTrue(vm.terminal.contains(answer(5)))
                assertTrue(vm.terminal.contains("电脑工具暂不可用"))
                assertFalse(vm.terminal.contains(answer(6)))
                assertUnavailable(fifth)
            }
            send(7)
            val seventh = download(7)
            assertEquals(fifth.instance, seventh.instance)
            main {
                assertEquals(visit, vm.activeVisit)
                assertEquals(1, vm.agentHistory.size)
                vm.endHosted()
            }
            until("end hosted grant") { !vm.connected && !vm.starting }
            assertFalse(prefs.getString("visits_" + pc.id, null).orEmpty().contains("resumeTag"))
        } finally {
            main { store.clear() }
            if (!handedOff && cleanupId != null) {
                source.deleteSharedPreferences(prefix)
                try { PairingKey.remove(cleanupId) } finally { PhoneKey.remove(cleanupId) }
            }
        }
    }
}
