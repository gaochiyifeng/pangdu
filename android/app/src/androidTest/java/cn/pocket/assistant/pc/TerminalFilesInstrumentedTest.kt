package cn.pocket.assistant.pc

import android.content.Context
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import android.content.ContextWrapper
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.core.app.ActivityOptionsCompat
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Emulator only. Synthetic picker and in-process metadata. No provider can yield file data or reach SSH. */
class TerminalFilesInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val pc = Computer(name = "电脑一", host = "one.test", user = "qa",
        fingerprint = Computer.fingerprint("one".toByteArray()), pairedPhone = "a".repeat(64))
    private val selected = mutableStateOf(pc)
    private lateinit var state: TerminalFilesState
    private var picks = 0

    @Before fun emulatorOnly() {
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk"))
    }

    private fun show(hasKey: Boolean = false, uploadResolver: ContentResolver? = null) {
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                             input: I, options: ActivityOptionsCompat?) {
                    if (uploadResolver != null) {
                        check(contract is ActivityResultContracts.OpenDocument)
                        dispatchResult(requestCode, Uri.parse("content://picker.invalid/qa"))
                        return
                    }
                    check(contract is ActivityResultContracts.OpenDocumentTree)
                    picks++
                    dispatchResult(requestCode, DocumentsContract.buildTreeDocumentUri("picker.invalid", "tree-$picks"))
                }
            }
        }
        // Keep the pending-transfer scan and its cleanup away from the app's real staging area.
        val emptyRoot = File(ui.activity.cacheDir, "terminal-files-" + UUID.randomUUID())
        val context = object : ContextWrapper(ui.activity) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir() = emptyRoot
            override fun getContentResolver(): ContentResolver = uploadResolver ?: super.getContentResolver()
        }
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides picker) {
                PocketTheme {
                    Column(Modifier.fillMaxSize()) {
                        val computer = selected.value
                        val files = remember(computer) { TerminalFilesState() }
                        SideEffect { state = files }
                        TerminalFiles(computer, hasKey = hasKey, preferKey = false, state = files)
                    }
                }
            }
        }
    }

    private fun toggle() = ui.runOnIdle { state.toggle() }

    private fun assertHidden() {
        for (tag in listOf("terminal-file-password", "terminal-file-key", "file-receive", "file-send",
                           "file-start", "file-legacy", "file-pending")) {
            ui.onNodeWithTag(tag).assertDoesNotExist()
        }
    }

    private fun assertEmptyPassword() {
        ui.onNodeWithTag("terminal-file-password").performScrollTo().assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    private fun typePassword() {
        ui.onNodeWithTag("terminal-file-password").performScrollTo().performTextInput("fixture-only")
    }

    private fun pickDirectory() {
        ui.onNodeWithTag("file-receive").performScrollTo().performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("file-start").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("file-receive").assertIsSelected()
    }

    @Test fun collapseKeepsDirectoryButDropsTheTransferPassword() {
        show()
        ui.runOnIdle {
            assertFalse(state.open)
            assertFalse(state.running)
            assertEquals("文件", state.label)
        }
        assertHidden()
        toggle()
        assertEmptyPassword()
        typePassword()
        pickDirectory()
        ui.onNodeWithTag("file-start").assertIsEnabled()

        toggle()
        assertHidden()
        toggle()
        assertEmptyPassword()
        ui.onNodeWithTag("file-receive").assertIsSelected()
        ui.onNodeWithTag("file-start").assertIsNotEnabled()
        typePassword()
        ui.onNodeWithTag("file-start").assertIsEnabled()
        ui.runOnIdle { assertEquals(1, picks) }
    }

    @Test fun availableKeyIsOptInAndSwitchingBackRequiresFreshPassword() {
        show(hasKey = true)
        toggle()
        assertEmptyPassword()
        val key = ui.onNodeWithTag("terminal-file-key")
        key.assertIsOff()
        pickDirectory()
        ui.onNodeWithTag("file-start").assertIsNotEnabled()
        key.performScrollTo().performClick()
        key.assertIsOn()
        ui.onNodeWithTag("terminal-file-password").assertDoesNotExist()
        ui.onNodeWithTag("file-start").assertIsEnabled()

        key.performScrollTo().performClick()
        typePassword()
        ui.onNodeWithTag("file-start").assertIsEnabled()
        key.performScrollTo().performClick()
        key.assertIsOn().performScrollTo().performClick()
        key.assertIsOff()
        assertEmptyPassword()
        ui.onNodeWithTag("file-start").assertIsNotEnabled()
        typePassword()
        ui.onNodeWithTag("file-start").assertIsEnabled()
    }

    @Test fun collapsePreservesActiveValidationAndFailureStillReachesTheTerminal() {
        // Block only the second metadata read, then refuse it. Not a byte can be sent.
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               args: Array<out String>?, order: String?): MatrixCursor? {
                if (calls.incrementAndGet() > 1) {
                    read.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    return null
                }
                return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                    addRow(arrayOf<Any>("synthetic.bin", 128L))
                }
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("no write")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("no delete")
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                                args: Array<out String>?) = error("no update")
        }
        show(uploadResolver = ContentResolver.wrap(provider))
        toggle()
        typePassword()
        ui.onNodeWithTag("file-send").performScrollTo().performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithTag("file-start").fetchSemanticsNodes().isNotEmpty() }
        try {
            ui.onNodeWithTag("file-start").performScrollTo().performClick()
            ui.waitUntil(8_000) { read.count == 0L && state.running && state.label == "校验中" }
            toggle()
            assertHidden()
            ui.onNodeWithTag("file-progress").assertDoesNotExist()
            ui.runOnIdle { check(state.running && state.label == "校验中") }
            toggle()
            ui.onNodeWithTag("file-progress").assertExists()
            toggle()
        } finally {
            release.countDown()
        }
        ui.waitUntil(8_000) { !state.running && state.label == "查结果" }
        toggle()
        ui.onNodeWithTag("file-result").assertExists()
        ui.onNodeWithText("无法校验手机文件").assertExists()
        assertEmptyPassword()
        assertEquals(2, calls.get())
    }

    @Test fun changingPairedComputerDropsDirectoryAndPassword() {
        show()
        toggle()
        pickDirectory()
        typePassword()
        ui.onNodeWithTag("file-start").assertIsEnabled()
        ui.runOnIdle {
            selected.value = Computer(name = "电脑二", host = "two.test", user = "qa",
                fingerprint = Computer.fingerprint("two".toByteArray()), pairedPhone = "b".repeat(64))
        }
        assertHidden()
        toggle()
        assertEmptyPassword()
        ui.onNodeWithTag("file-receive").assertIsNotSelected()
        ui.onNodeWithTag("file-start").assertDoesNotExist()
        pickDirectory()
        ui.onNodeWithTag("file-start").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(2, picks) }
    }

    @Test fun incompleteIdentityCannotExposeControlsEvenWhenToggledOpen() {
        show(hasKey = true)
        for (incomplete in listOf(pc.copy(pairedPhone = ""), pc.copy(fingerprint = ""), pc.copy(user = ""))) {
            ui.runOnIdle { selected.value = incomplete }
            toggle()
            assertHidden()
        }
        ui.runOnIdle { selected.value = pc }
        toggle()
        ui.onNodeWithTag("file-receive").assertHasClickAction()
        ui.runOnIdle { assertEquals(0, picks) }
    }
}
