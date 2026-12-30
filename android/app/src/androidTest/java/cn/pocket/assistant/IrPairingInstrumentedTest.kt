package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.home.*
import cn.pocket.assistant.ui.PocketTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class IrPairingInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private open class FakePort : IrPairingPort {
        val sent = mutableListOf<IrCommand>()
        var saved: IrProfile? = null
        var record: IrPairedDevice? = null
        var allowed: Boolean? = null
        var fail = false
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun index(kind: SmartIrKind) = listOf(1000, 1001).map { SmartIrEntry(kind, it, "Midea", "Hidden model $it") }
        override suspend fun preset(entry: SmartIrEntry) = SmartIrPreset(entry, "Midea", listOf("Hidden model"), listOf(
            SmartIrCommand("cool/auto/26", "制冷 · 自动 · 26", listOf(9000, 4500, 500, entry.code)),
            SmartIrCommand("off", "关闭", listOf(9000, 2250, 500, entry.code))
        ), emptyList())
        override suspend fun preview(command: IrCommand): Boolean {
            sent += command
            gate?.await()
            check(!fail) { "测试发送失败" }
            return true
        }
        override suspend fun save(profile: IrProfile, record: IrPairedDevice, allowAi: Boolean) {
            this.saved = profile; this.record = record; allowed = allowAi
        }
    }
    private fun show(port: IrPairingPort, names: Set<String> = emptySet(), onSaved: (Boolean) -> Unit = {}) {
        ui.activityRule.scenario.onActivity { it.setContent { PocketTheme(dark = true) {
            Surface(Modifier.fillMaxSize()) { Box(Modifier.systemBarsPadding().imePadding()) { IrPairingWizard(port, existingNames = names, onSaved = onSaved) } }
        } } }
        ui.waitUntil(8000) { ui.onAllNodesWithTag("brand-midea").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun click(tag: String) { ui.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun start() { click("brand-midea"); ui.onNodeWithTag("test-cool/auto/26").assertExists() }
    private fun confirm(path: String) { click("test-$path"); click("response-yes") }
    private fun screenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = File(inst.targetContext.filesDir, "qa-v005").also { it.mkdirs() }
        ui.waitForIdle()
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        File(target, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun pressConfirmSaveOnlyConfirmedKeyAndAuthorizeOnce() {
        val port = FakePort(); show(port)
        screenshot("pairing-brand")
        ui.onNodeWithText("Hidden model", substring = true).assertDoesNotExist()
        start(); assertEquals(0, port.sent.size)
        ui.onNodeWithTag("response-yes").assertDoesNotExist()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        screenshot("pairing-buttons")
        click("test-cool/auto/26")
        ui.onNodeWithTag("response-yes").assertIsDisplayed()
        assertEquals(1, port.sent.size)
        screenshot("pairing-response")
        click("response-yes"); click("continue-save")
        ui.onNodeWithTag("save-remote").assertExists()
        screenshot("pairing-save")
        click("save-remote")
        ui.runOnIdle {
            assertEquals(1, port.sent.size)
            assertEquals(1, port.saved!!.commands.size)
            assertEquals("客厅空调 · 制冷 26°", port.saved!!.commands.single().name)
            assertEquals(port.saved!!.commands.map { it.id }.toSet(), port.record!!.commandIds)
            assertEquals(true, port.allowed)
        }
        ui.onNodeWithTag("save-remote").assertIsNotEnabled()
    }

    @Test fun noResponseAndChangingCandidateDiscardEarlierConfirmation() {
        val port = FakePort(); show(port); start(); confirm("cool/auto/26")
        click("test-off"); click("response-no")
        ui.onNodeWithText("第 2 组 / 共 2 组").assertExists()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        assertEquals(2, port.sent.size) // Loading the next group never transmits.
        confirm("off"); click("continue-save"); click("allow-ai"); click("save-remote")
        ui.runOnIdle {
            assertEquals(false, port.allowed)
            assertEquals("客厅空调 · 关机", port.saved!!.commands.single().name)
            assertEquals(1001, port.record!!.code)
        }
    }

    @Test fun sendFailureCannotBeConfirmedOrSaved() {
        val port = FakePort().apply { fail = true }; show(port); start(); click("test-off")
        ui.onNodeWithText("测试发送失败").assertExists()
        ui.onNodeWithTag("response-yes").assertDoesNotExist()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        assertNull(port.saved)
    }

    @Test fun stoppingPendingSendAndChangingBrandCannotLeaveAConfirmation() {
        val port = FakePort().apply { gate = CompletableDeferred() }; show(port); start(); click("test-off")
        ui.onNodeWithText("停止", useUnmergedTree = true).performScrollTo().performClick()
        ui.onNodeWithTag("response-yes").assertDoesNotExist()
        port.gate!!.complete(Unit)
        click("change-brand"); start()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        assertNull(port.saved)
        assertEquals(1, port.sent.size)
    }

    @Test fun localBrandsRemainUsableWhileRefreshWaitsAndAfterItFails() {
        val refresh = CompletableDeferred<List<SmartIrEntry>>()
        val port = object : FakePort() {
            override suspend fun localIndex(kind: SmartIrKind) = super.index(kind)
            override suspend fun index(kind: SmartIrKind) = refresh.await()
        }
        show(port)
        ui.onNodeWithTag("brand-search").assertIsEnabled().performTextInput("美的")
        ui.onNodeWithTag("type-media_player").assertIsEnabled()
        refresh.completeExceptionally(java.io.IOException("offline fixture"))
        ui.waitUntil(5000) { ui.onAllNodesWithText("在线刷新未完成，已保留本地品牌和缓存。").fetchSemanticsNodes().isNotEmpty() }
        start()
        assertEquals(0, port.sent.size)
        click("test-off")
        assertEquals(1, port.sent.size)
    }

    @Test fun cancellingRefreshKeepsLocalSearchAndTypeSelectionAvailable() {
        val refresh = CompletableDeferred<List<SmartIrEntry>>()
        val port = object : FakePort() {
            override suspend fun localIndex(kind: SmartIrKind) = super.index(kind)
            override suspend fun index(kind: SmartIrKind) = refresh.await()
        }
        show(port)
        ui.onNodeWithText("停止在线刷新").performScrollTo().performClick()
        ui.onNodeWithTag("brand-search").assertIsEnabled()
        click("type-media_player")
        ui.waitUntil(5000) { ui.onAllNodesWithTag("brand-midea").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, port.sent.size)
        ui.onNodeWithTag("brand-search").assertIsEnabled()
    }

    @Test fun savingFinishesOnceAfterLeavingWithoutNavigatingBackOrOfferingRetry() {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val savedCalls = AtomicInteger()
        val navigationCalls = AtomicInteger()
        val port = object : FakePort() {
            override suspend fun save(profile: IrProfile, record: IrPairedDevice, allowAi: Boolean) {
                entered.complete(Unit)
                finish.await()
                super.save(profile, record, allowAi)
                savedCalls.incrementAndGet()
            }
        }
        show(port, onSaved = { navigationCalls.incrementAndGet() })
        start(); confirm("off"); click("continue-save"); click("save-remote")
        try {
            ui.waitUntil(5000) { entered.isCompleted }
            ui.onNodeWithTag("save-remote").assertIsNotEnabled()
            ui.onNodeWithText("停止").assertDoesNotExist()
            ui.activityRule.scenario.onActivity { it.setContent { androidx.compose.material3.Text("已离开配对") } }
            // setContent schedules recomposition; keep the durable save blocked until the
            // old wizard has actually left composition and its remembered scope is cancelled.
            ui.onNodeWithText("已离开配对").assertIsDisplayed()
            ui.onNodeWithTag("save-remote").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(0, savedCalls.get())
                assertEquals(0, navigationCalls.get())
            }
        } finally { finish.complete(Unit) }
        ui.waitUntil(5000) { savedCalls.get() == 1 }
        ui.onNodeWithText("已离开配对").assertIsDisplayed()
        ui.runOnIdle {
            assertNotNull(port.saved)
            assertEquals(1, savedCalls.get())
            assertEquals(0, navigationCalls.get())
        }
    }

    @Test fun duplicateDeviceNameRequiresAnExplicitDifferentName() {
        val port = FakePort(); show(port, setOf("客厅空调")); start(); confirm("off"); click("continue-save"); click("save-remote")
        ui.onNodeWithText("已有同名家电，请换个名字，例如卧室空调。").assertExists()
        assertNull(port.saved)
        ui.onNodeWithTag("remote-name").performScrollTo().performTextReplacement("卧室空调")
        click("save-remote")
        ui.runOnIdle { assertEquals("卧室空调", port.record!!.name) }
    }

    @Test fun realExecutorRejectsEmulatorWithNoEmitterWithoutSavingAnything() {
        val home = HomeTools(InstrumentationRegistry.getInstrumentation().targetContext)
        org.junit.Assume.assumeFalse(home.irCapabilities().optBoolean("has_ir_emitter"))
        val before = home.state.value
        val port = object : FakePort() {
            override suspend fun preview(command: IrCommand) = home.previewIr(command).optBoolean("signal_sent")
        }
        show(port); start(); click("test-off")
        ui.onNodeWithText("当前设备没有可用的原生红外发射器。").assertExists()
        ui.onNodeWithTag("response-yes").assertDoesNotExist()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        screenshot("pairing-no-hardware")
        assertEquals(before.irProfile, home.state.value.irProfile)
        assertEquals(before.allowedIr, home.state.value.allowedIr)
    }
}
