package cn.pocket.assistant.pc

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.ComputerActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.util.Base64
import java.util.UUID

/** The runner pins an ephemeral localhost SSH server. Only the disposable emulator has a test identity. */
class InstalledCliUiInstrumentedTest {
    companion object {
        private val args get() = InstrumentationRegistry.getArguments()
        private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
        @BeforeClass @JvmStatic fun isolated() {
            assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk", true) &&
                args.getString("cli_ui") == "yes" && args.getString("cli_stage") == "ui")
            val prefs = target.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            assumeTrue(prefs.getString("contacts", "[]") == "[]")
        }
    }
    @get:Rule val ui = createAndroidComposeRule<ComputerActivity>()
    private lateinit var vm: ComputerSession
    private fun mark(step: String) { Log.i("PangduUiCheck", step) }

    private fun await(label: String, ready: () -> Boolean) {
        mark(label)
        val end = SystemClock.elapsedRealtime() + 32_000
        while (SystemClock.elapsedRealtime() < end) {
            if (ui.runOnUiThread(ready)) {
                ui.waitForIdle()
                return
            }
            SystemClock.sleep(80)
        }
        fail("No transition at $label")
    }

    private fun tag(id: String) = ui.onNodeWithTag(id)
    private fun tap(id: String, scroll: Boolean = true) {
        mark(id)
        ui.waitUntil(12_000) { ui.onAllNodes(hasTestTag(id) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val node = tag(id)
        if (scroll) node.performScrollTo()
        node.assertIsDisplayed().performClick()
    }

    private fun chooseKey() {
        if (ui.onAllNodesWithTag("pc-password").fetchSemanticsNodes().isNotEmpty()) tap("pc-use-key")
        tag("pc-use-key").assertIsOn()
        tag("pc-password").assertDoesNotExist()
    }

    private fun sendAndLoseConnection(n: Int) {
        tag("pc-console-draft").performTextReplacement("胖嘟本地联调 第"+n+"轮 仅返回测试消息")
        tap("pc-send-task", false)
        await("drop-$n") { !vm.connected && !vm.starting && vm.activeVisit == null && vm.report == null }
        chooseKey()
        tag("pc-rejoin").assertIsEnabled()
    }

    @Test fun fileToHostedAiFromPhoneUi() {
        val directory = String(Base64.getUrlDecoder().decode(requireNotNull(args.getString("cli_dir"))), Charsets.UTF_8)
            .replace('\\', '/')
        require(Regex("""[A-Za-z]:/(?:[^/\r\n]+/)*pangdu-local-cli-[A-Za-z0-9_-]+/project""").matches(directory))
        require(directory.split('/').none { it == "." || it == ".." })
        UUID.fromString(requireNotNull(args.getString("cli_trial")))
        val agent = AgentSpec.valueOf(requireNotNull(args.getString("cli_agent")))
        require(agent == AgentSpec.CODEX_CLI || agent == AgentSpec.CLAUDE_CLI)
        val bookmark = Computer(name = "隔离工作区", host = "10.0.2.2", user = "qa",
            port = requireNotNull(args.getString("cli_fixture")).toInt(),
            fingerprint = requireNotNull(args.getString("cli_pin")).also { require(it.isNotBlank()) }).checked()
        val docs = InstalledCliDocuments(target)
        vm = ui.runOnIdle { ui.activity.sessionFor(1) }
        check(ui.runOnIdle { vm.computers.isEmpty() && vm.selected == null && !vm.connected && !vm.starting })
        val pc = bookmark.copy(pairedPhone = PairingKey.get(bookmark.id, true).id).checked()
        try {
            mark("seed")
            docs.seed()
            PhoneKey.get(pc.id, true)
            ui.runOnIdle { vm.remember(pc) }
            await("phone-key") { vm.hasKey }
            tap("pc-files")
            chooseKey()
            tap("pc-check-open")
            ui.waitUntil(18_000) { ui.onAllNodesWithTag("pc-check-CHANGED_IDENTITY").fetchSemanticsNodes().isNotEmpty() }
            tag("pc-check-login").assertDoesNotExist()
            tap("pc-check-close", false)
            ui.runOnIdle { assertEquals(pc, vm.selected); assertTrue(vm.agentHistory.isEmpty()) }
            tap("pc-check-open")
            tap("pc-check-login", false)
            ui.waitUntil(18_000) { ui.onAllNodesWithTag("pc-check-PAIRED").fetchSemanticsNodes().isNotEmpty() }
            tap("pc-check-close", false)
            ui.runOnIdle {
                assertFalse(vm.connected || vm.starting)
                assertEquals(pc, vm.selected)
                assertTrue(vm.agentHistory.isEmpty())
            }
            tap("pc-ai")
            chooseKey()
            tap("pc-read-project")
            await("first-review") { vm.projectReview != null }
            tag("pc-review-directory").assertExists()
            if (agent == AgentSpec.CODEX_CLI) {
                tap("pc-project-fill", false)
            } else {
                mark("background-before-consent")
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            }
            await("closed-without-attach") { !vm.starting && vm.projectReview == null }
            ui.runOnIdle {
                assertFalse(vm.connected)
                assertTrue(vm.agentHistory.isEmpty())
                assertEquals(directory, vm.loginForm(null).directory.replace('\\', '/'))
            }
            tap("pc-files")
            chooseKey()
            tap("file-send")
            mark("system-picker")
            docs.pick()
            tap("file-start")
            await("verified-upload") { vm.uploadFor(pc) != null }
            ui.activityRule.scenario.recreate()
            tap("file-use-material")
            await("draft") { vm.material?.forComputer(pc) == true }
            tag("pc-upload-chip").assertExists()
            chooseKey()
            val byKey = agent == AgentSpec.CODEX_CLI
            if (!byKey) {
                tap("pc-use-key")
                tag("pc-password").performScrollTo().performTextReplacement(requireNotNull(args.getString("cli_trial")))
            }
            tap("pc-read-project")
            await("workspace") { vm.projectReview?.project?.agent == agent && vm.material != null }
            ui.runOnIdle {
                assertEquals(directory, vm.detectedWorkspace!!.directory.replace('\\', '/'))
                assertEquals(agent, vm.loginForm(null).agent)
                assertEquals(byKey, vm.preferKey)
                assertEquals(byKey, vm.projectReview?.byKey)
                assertFalse(vm.projectReview!!.reconnect)
                assertFalse(vm.connected)
            }
            tag("pc-password").assertDoesNotExist()
            tag("pc-review-directory").assertExists()
            tap("pc-project-join", false)
            await("connected") { vm.ready && vm.mode == agent && vm.materialTarget != null }
            val visit = ui.runOnIdle { checkNotNull(vm.activeVisit) }
            val grant = ui.runOnIdle { checkNotNull(vm.materialTarget) }
            val question = "胖嘟本地联调 第3轮 仅返回测试消息"
            tag("pc-console-draft").performTextReplacement(question)
            tap("pc-review-upload", false)
            ui.onNodeWithText("PANGDU LOG", substring = true).assertExists()
            tap("pc-edit-upload", false)
            ui.runOnIdle { assertFalse(vm.awaiting); assertNull(vm.report); assertNotNull(vm.material) }
            tap("pc-review-upload", false)
            tap("pc-send-upload", false)
            fun save(n: Int) {
                await("report-$n") { vm.ready && !vm.awaiting && vm.report?.promptId == n }
                val report = ui.runOnIdle {
                    assertEquals(visit, vm.activeVisit)
                    assertEquals(grant, vm.report?.instance)
                    assertFalse(vm.terminal.contains("PANGDU LOG"))
                    assertNull(vm.material)
                    checkNotNull(vm.report)
                }
                tap("pc-save-report", false)
                await("published-$n") { !vm.savingReport && vm.reportReceipt.startsWith("已核验") }
                docs.assertSaved(report)
            }
            save(3)
            sendAndLoseConnection(4)
            tap("pc-rejoin")
            await("no-helper") { !vm.starting && !vm.connected && vm.status.contains("助手未响应") }
            ui.runOnIdle {
                assertEquals(visit, vm.agentHistory.single().id)
                assertEquals(HostedRejoin.tag(grant), vm.agentHistory.single().resumeTag)
            }
            tap("pc-rejoin")
            await("busy-rejoin") { vm.activeVisit == visit && vm.ready && vm.awaiting }
            tap("pc-stop-task", false)
            await("cancelled") { vm.ready && !vm.awaiting && vm.report == null && vm.terminal.contains("任务已停止") }
            sendAndLoseConnection(5)
            mark("background")
            ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            tap("pc-rejoin")
            save(5)
            ui.onNodeWithText("结束托管").performClick()
            ui.onNodeWithText("结束会话").performClick()
            await("closed") { !vm.connected && !vm.starting }
            ui.runOnIdle { assertTrue(vm.agentHistory.single().resumeTag.isEmpty()) }
            mark("passed")
        } finally {
            try {
                ui.runOnUiThread {
                    if (vm.computers.singleOrNull()?.sameSessionOwner(pc) == true) vm.forget(pc)
                }
            } finally {
                docs.cleanup()
            }
        }
    }
}
