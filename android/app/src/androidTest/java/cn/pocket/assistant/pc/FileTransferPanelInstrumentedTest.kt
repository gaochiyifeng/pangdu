package cn.pocket.assistant.pc

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Synthetic directory only. Do not launch the system picker, connect or touch any shared document. */
class FileTransferPanelInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val pc = Computer(name = "测试电脑", user = "qa", host = "computer.test",
        fingerprint = Computer.fingerprint("fixture".toByteArray()), pairedPhone = "a".repeat(64))

    @Test fun directEntryNeedsPairingAndDropsDirectoryWhenIdentityChanges() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val selected = mutableStateOf(pc.copy(pairedPhone = ""))
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                             input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.OpenDocumentTree)
                    dispatchResult(requestCode, DocumentsContract.buildTreeDocumentUri("picker.invalid", "fixture"))
                }
            }
        }
        ui.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                PocketTheme(dark = true) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        FileTransferPanel(selected.value, false, "", inline = true) { error("unexpected login") }
                    }
                }
            }
        }
        ui.onNodeWithTag("file-unpaired").assertIsDisplayed()
        ui.onNodeWithTag("file-send").assertDoesNotExist()
        ui.onNodeWithTag("file-receive").assertDoesNotExist()
        ui.runOnIdle { selected.value = pc }
        ui.onNodeWithTag("file-send").assertHasClickAction()
        ui.onNodeWithTag("file-receive").performScrollTo().performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("file-start").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("file-start").assertIsNotEnabled().assertTextContains("向电脑请求文件")
        ui.runOnIdle { selected.value = pc.copy(pairedPhone = "b".repeat(64)) }
        ui.onNodeWithTag("file-start").assertDoesNotExist()
        ui.onNodeWithTag("file-receive").assertHasClickAction()
    }

    @Test fun collapsibleEntryStartsWithResumableModeAndSupportsLegacyToggle() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        ui.setContent {
            PocketTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FileTransferPanel(pc, true, "") { error("unexpected login") }
                }
            }
        }
        ui.onNodeWithTag("file-send").assertDoesNotExist()
        ui.onNodeWithText("文件互传").performClick()
        ui.onNodeWithText("选文件发送").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("选目录接收").assertIsDisplayed()
        ui.onNodeWithTag("file-legacy").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithTag("file-legacy").assertIsOn()
        ui.onNodeWithText("不支持续传", substring = true).assertExists()
        ui.onNodeWithTag("file-start").assertDoesNotExist()
    }

    @Test fun reopenShowsOnlyOwnPendingTransferAndRequiresReselectionAndConfirmedCleanup() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
        val root = File(ui.activity.cacheDir, "file-panel-" + UUID.randomUUID()).apply { check(mkdir()) }
        val app = object : ContextWrapper(ui.activity) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir() = root
        }
        val folder = DocumentsContract.buildTreeDocumentUri("picker.invalid", "original")
        val offer = ResumableOffer("private.bin", 8192, "1".repeat(64))
        val staging = ReceiveStaging(root)
        val part = staging.part(pc, folder.toString(), offer)
        val selected = mutableStateOf(pc)
        var launches = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                             input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.OpenDocumentTree)
                    launches++
                    dispatchResult(requestCode, if (launches == 1)
                        DocumentsContract.buildTreeDocumentUri("picker.invalid", "different") else folder)
                }
            }
        }
        fun awaitTag(tag: String) {
            ui.waitUntil(5000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        try {
            val wire = ResumableTransfer(("DATA\n".toByteArray() + ByteArray(1024)).inputStream(),
                {}, { _, _, _ -> error("unexpected send") }, { true }, {})
            val stopped = runCatching { staging.receive(pc, folder.toString(), offer, wire) { error("save") } }
            check(stopped.isFailure && part.length() == 1024L)
            ui.setContent {
                CompositionLocalProvider(LocalContext provides app, LocalActivityResultRegistryOwner provides owner) {
                    PocketTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            FileTransferPanel(selected.value, false, "", inline = true) { error("unexpected login") }
                        }
                    }
                }
            }
            awaitTag("file-pending")
            ui.onNodeWithText("手机暂存 1 KiB / 8 KiB").assertExists()
            ui.onNodeWithText("private.bin", substring = true).assertDoesNotExist()
            ui.onNodeWithTag("file-start").assertDoesNotExist()
            ui.runOnIdle { check(launches == 0); selected.value = pc.copy(port = 2222) }
            ui.onNodeWithTag("file-pending").assertDoesNotExist()
            ui.runOnIdle { selected.value = pc }
            awaitTag("file-reselect")
            ui.onNodeWithTag("file-reselect").performScrollTo().performClick()
            awaitTag("file-result")
            ui.onNodeWithText("请重选上次的目录").assertExists()
            ui.onNodeWithTag("file-start").assertDoesNotExist()
            ui.onNodeWithTag("file-reselect").performScrollTo().performClick()
            awaitTag("file-start")
            ui.onNodeWithTag("file-start").assertIsNotEnabled().assertTextContains("核对并续传")
            ui.onNodeWithTag("file-legacy").assertIsNotEnabled()
            ui.onNodeWithText("返回待核对列表").performScrollTo().performClick()
            ui.onNodeWithTag("file-clear").performScrollTo().performClick()
            ui.onNodeWithText("取消").performClick()
            ui.runOnIdle { check(part.length() == 1024L && launches == 2) }
            ui.onNodeWithTag("file-clear").performScrollTo().performClick()
            ui.onNodeWithTag("file-confirm-clear").performClick()
            awaitTag("file-result")
            ui.onNodeWithText("已清理手机暂存").assertExists()
            ui.onNodeWithTag("file-pending").assertDoesNotExist()
            check(!part.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
