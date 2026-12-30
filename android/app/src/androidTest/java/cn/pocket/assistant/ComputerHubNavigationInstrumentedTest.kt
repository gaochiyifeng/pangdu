package cn.pocket.assistant

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.AgentSpec
import cn.pocket.assistant.pc.Computer
import cn.pocket.assistant.pc.ComputerSession
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** A transient selection. Never register a machine or start a connection. */
class ComputerHubNavigationInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComputerActivity>()
    private fun button(tag:String) = ui.onNodeWithTag(tag)
    private fun tap(tag:String) = button(tag).performScrollTo().performClick()

    private fun sample():ComputerSession {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val vm = ui.runOnIdle { ViewModelProvider(ui.activity)[ComputerSession::class.java] }
        assumeTrue(ui.runOnIdle { vm.computers.isEmpty() && !vm.connected && !vm.starting })
        ui.runOnIdle {
            vm.select(Computer(name="工作电脑", host="desktop.test", user="studio",
                fingerprint=Computer.fingerprint("test-host".toByteArray()), pairedPhone="a".repeat(64)))
        }
        return vm
    }

    // Optional snapshots only for a clean emulator with a synthetic selection and empty credentials.
    private fun preview(name:String, vm:ComputerSession) {
        if (InstrumentationRegistry.getArguments().getString("hubPreview") != "yes") return
        ui.waitForIdle()
        ui.runOnIdle {
            check(vm.computers.isEmpty() && vm.selected?.host == "desktop.test" && !vm.hasKey && !vm.connected && !vm.starting)
            val view = ui.activity.window.decorView
            val image = Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(image))
                File(ui.activity.filesDir,"qa30-$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG,100,it))
                }
            } finally { image.recycle() }
        }
    }

    @Test fun unpairedBookmarkCannotStartHostedTools() {
        val vm = sample()
        ui.runOnIdle { vm.select(checkNotNull(vm.selected).copy(pairedPhone="")) }
        tap("pc-ai")
        button("pc-host-pair-first").assertExists()
        button("pc-connect").assertIsNotEnabled()
        ui.runOnIdle {
            vm.connect("",true,AgentSpec.CODEX_CLI,"C:\\demo",keep=true)
            check(!vm.starting && !vm.connected && vm.status.contains("扫码配对"))
        }
    }

    @Test fun filesAreAvailableWithoutDesktopOrShell() {
        val vm = sample()
        button("pc-terminal").assertIsSelected()
        button("pc-connect").assertIsNotEnabled()
        tap("pc-files")
        button("pc-files").assertIsSelected()
        button("file-send").assertHasClickAction()
        button("file-receive").assertHasClickAction()
        button("pc-connect").assertDoesNotExist()
        button("desktop-login").assertDoesNotExist()
        preview("files", vm)
        tap("pc-terminal")
        button("file-send").assertDoesNotExist()
        ui.runOnIdle { check(!vm.connected && !vm.starting && vm.computers.isEmpty()) }
    }

    @Test fun switchingToolsKeepsAgentAndWorkspaceWithoutOpeningASession() {
        val vm = sample()
        tap("pc-ai")
        button("pc-ai").assertIsSelected()
        button("pc-read-project").assertIsNotEnabled()
        tap("pc-agent-choice")
        ui.onNode(hasText("Codex CLI") and hasAnyAncestor(isPopup())).performClick()
        button("pc-agent-choice").assert(hasText("Codex CLI"))
        button("pc-connect").assertIsNotEnabled()
        val directory = "D:\\Projects\\分析"
        button("pc-workspace").performTextReplacement(directory)
        tap("pc-terminal")
        tap("desktop-open")
        button("desktop-login").assertExists()
        ui.onNodeWithContentDescription("返回").performClick()
        button("pc-terminal").assertIsSelected()
        tap("pc-ai")
        button("pc-agent-choice").assert(hasText("Codex CLI"))
        button("pc-workspace").assert(hasText(directory))
        button("pc-connect").assertIsNotEnabled()
        preview("ai", vm)
        ui.runOnIdle { check(!vm.connected && !vm.starting && vm.computers.isEmpty()) }
    }

    @Test fun switchingSlotsKeepsBothProjectsAndNeverOffersDirectLoginInSlotTwo() {
        val first=sample()
        tap("pc-ai")
        val alpha="C:\\Fixtures\\alpha"
        val beta="D:\\Fixtures\\beta"
        button("pc-workspace").performTextReplacement(alpha)
        button("pc-slot-2").performClick()
        button("pc-slot-2").assertIsSelected()
        button("pc-secondary-hosted").assertExists()
        button("pc-terminal").assertDoesNotExist()
        button("pc-files").assertDoesNotExist()
        button("desktop-open").assertDoesNotExist()
        button("pc-workspace").performTextReplacement(beta)
        val second=ui.runOnIdle { ui.activity.sessionFor(2) }
        ui.runOnIdle {
            check(first!==second && first.slot==1 && second.slot==2 && first.selected==second.selected)
            // Empty credentials keep this entirely local even if the slot guard regresses.
            second.connect("",false,AgentSpec.CODEX,beta,keep=false)
            check(second.status.contains("槽 2") && !second.starting && !first.starting)
        }
        button("pc-slot-1").performClick()
        button("pc-slot-1").assertIsSelected()
        button("pc-ai").assertIsSelected()
        button("pc-workspace").assert(hasText(alpha))
        button("pc-slot-2").performClick()
        button("pc-workspace").assert(hasText(beta))
        ui.runOnIdle { check(!first.connected && !second.connected && first.computers.isEmpty()) }
    }

    @Test fun switchingSlotsAndRecreatingActivityClearPasswordsButKeepInMemoryDrafts() {
        val first=sample()
        tap("pc-ai")
        button("pc-workspace").performTextReplacement("C:\\alpha")
        button("pc-password").performTextReplacement("fixture-first")
        button("pc-connect").assertIsEnabled()
        ui.runOnIdle { first.consoleDraft.value="alpha-draft" }
        button("pc-slot-2").performClick()
        button("pc-workspace").performTextReplacement("C:\\beta")
        button("pc-connect").assertIsNotEnabled()
        button("pc-password").performTextReplacement("fixture-second")
        button("pc-connect").assertIsEnabled()
        val second=ui.runOnIdle { ui.activity.sessionFor(2) }
        ui.runOnIdle {
            check(second.consoleDraft.value.isEmpty())
            second.consoleDraft.value="beta-draft"
        }
        ui.activityRule.scenario.recreate()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("pc-slot-2").fetchSemanticsNodes().isNotEmpty() }
        button("pc-slot-2").assertIsSelected()
        button("pc-workspace").assert(hasText("C:\\beta"))
        button("pc-connect").assertIsNotEnabled()
        button("pc-slot-1").performClick()
        button("pc-workspace").assert(hasText("C:\\alpha"))
        button("pc-connect").assertIsNotEnabled()
        ui.runOnIdle {
            check(ui.activity.sessionFor(1)===first && ui.activity.sessionFor(2)===second)
            check(first.consoleDraft.value=="alpha-draft" && second.consoleDraft.value=="beta-draft")
            second.disconnect()
            check(second.consoleDraft.value.isEmpty() && first.consoleDraft.value=="alpha-draft")
            check(!first.connected && !second.connected && first.computers.isEmpty())
        }
    }
}
