package cn.pocket.assistant.pc

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.ComputerActivity
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Seed only the successful receipt. The real activity, provider, digest check and draft handling run locally. */
class UploadReceiptInstrumentedTest {
    companion object {
        @BeforeClass @JvmStatic fun dedicatedEmulatorOnly() {
            assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk", ignoreCase = true) &&
                InstrumentationRegistry.getArguments().getString("receipt_fixture") == "yes")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val prefs = context.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            assumeTrue(!prefs.contains("contacts") || prefs.getString("contacts", null) == "[]")
        }
    }

    @get:Rule val ui = createAndroidComposeRule<ComputerActivity>()

    private fun tap(tag: String) = ui.onNodeWithTag(tag).performScrollTo().performClick()

    private fun awaitTag(tag: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun withReceipt(checks: (ComputerSession, ConfirmedUpload, File, String) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
        val original = prefs.getString("contacts", null)
        val vm = ui.runOnIdle { ui.activity.sessionFor(1) }
        assumeTrue((original == null || original == "[]") && ui.runOnIdle {
            vm.computers.isEmpty() && vm.selected == null && !vm.connected && !vm.starting
        })
        val pc = Computer(name = "回执测试", host = "receipt.invalid", user = "qa",
            fingerprint = Computer.fingerprint("receipt-fixture".toByteArray()), pairedPhone = "a".repeat(64)).checked()
        val fixture = JSONArray(listOf(pc.bookmark())).toString()
        val directory = File(context.cacheDir, "desktop-pairing")
        check(directory.isDirectory || directory.mkdirs())
        val file = File.createTempFile("qa-receipt-", ".txt", directory)
        try {
            val body = "PANGDU LOG\nOK 2\nERROR 1\n"
            file.writeText(body, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
            val digest = file.inputStream().use { ResumableTransfer.hash(it, file.length()) { true } }
            val receipt = ConfirmedUpload(pc, uri, ResumableOffer(file.name, file.length(), digest))
            ui.runOnIdle { vm.remember(pc) }
            tap("pc-files")
            ui.runOnIdle {
                vm.keepUpload(receipt)
                assertSame(receipt, vm.uploadFor(pc))
                assertNull(vm.uploadFor(pc.copy(user = "someone-else")))
            }
            awaitTag("file-use-material")
            checks(vm, receipt, file, body)
            ui.runOnIdle { assertFalse(vm.connected || vm.starting) }
        } finally {
            // Never remove other cache files or replace a bookmark list that changed during the test.
            file.delete()
            if (prefs.getString("contacts", null) == fixture) {
                val edit = prefs.edit()
                if (original == null) edit.remove("contacts") else edit.putString("contacts", original)
                assertTrue(edit.commit())
            }
        }
    }

    @Test fun rotationKeepsReceiptUntilExplicitReadAndSwitchClearsIt() = withReceipt { vm, receipt, file, body ->
        ui.activityRule.scenario.recreate()
        awaitTag("file-use-material")
        ui.onNodeWithTag("pc-files").assertIsSelected()
        ui.runOnIdle {
            assertSame(vm, ui.activity.sessionFor(1))
            assertSame(receipt, vm.uploadFor(receipt.owner))
            assertNull(vm.material)
        }
        tap("file-use-material")
        awaitTag("pc-upload-chip")
        ui.onNodeWithTag("pc-ai").assertIsSelected()
        ui.onNodeWithText("PANGDU LOG", substring = true).assertDoesNotExist()
        ui.runOnIdle {
            val draft = checkNotNull(vm.material)
            assertEquals(file.name, draft.name)
            assertEquals(body, draft.text)
            assertTrue(draft.forComputer(receipt.owner))
            assertNull(vm.materialTarget)
        }
        tap("pc-files")
        ui.onNodeWithTag("file-use-material").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(vm.material)
            assertNull(vm.uploadFor(receipt.owner))
            vm.keepUpload(receipt)
        }
        awaitTag("file-use-material")
        ui.onNodeWithTag("pc-slot-2").performClick()
        ui.onNodeWithTag("pc-slot-2").assertIsSelected()
        ui.onNodeWithTag("file-use-material").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(vm.uploadFor(receipt.owner))
            assertNull(ui.activity.sessionFor(2).uploadFor(receipt.owner))
        }
        ui.onNodeWithTag("pc-slot-1").performClick()
        ui.onNodeWithTag("pc-files").assertIsSelected()
        ui.onNodeWithTag("file-use-material").assertDoesNotExist()
    }

    @Test fun sameLengthChangeAfterReceiptIsRejectedAndCannotBeReused() = withReceipt { vm, receipt, file, body ->
        file.writeText(body.replace("OK 2", "OK 3"), Charsets.UTF_8)
        assertEquals(receipt.offer.size, file.length())
        tap("file-use-material")
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText(VerifiedUploadText.CHANGED, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("pc-files").assertIsSelected()
        ui.onNodeWithTag("file-use-material").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(vm.material)
            assertNull(vm.uploadFor(receipt.owner))
        }
    }
}
