@file:Suppress("DEPRECATION")

package cn.pocket.assistant

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

/**
 * Two separately invoked stages on the dedicated QA emulator. The host force-stops
 * the target between stages. Only an explicitly labelled synthetic feedback item is
 * submitted; no model requests, contact details, OS opt-in or third-party messages.
 * Tests use accessibility semantics and platform APIs, not feedback implementation ABI.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class FeedbackReleaseInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val prefs get() = instrumentation.context.getSharedPreferences("feedback-release-qa", Context.MODE_PRIVATE)
    private val automation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    @Test(timeout = 120_000)
    fun submitFeedbackThroughSettingsAndRetainReceipt() {
        checked("feedback_submit_ui_and_encrypted_receipt") { report ->
            val timestamp = System.currentTimeMillis()
            val message = "SYNTHETIC QA ONLY - Pangdu v0.012 feedback UI integration test $timestamp. Please delete this automated test record after verification."
            openFeedback().use {
                val fields = findEditableNodes()
                try {
                    assertTrue("Feedback form must expose the message input", fields.size >= 1)
                    val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message) }
                    assertTrue("The real message editor must accept accessibility text input",
                        fields[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
                } finally { for (node in fields) node.recycle() }
                waitFor(10_000, "Message text did not reach the real feedback form") {
                    val node = findNode { it.isEditable && it.text?.toString() == message }
                    val found = node != null
                    node?.recycle()
                    found
                }
                val systemCheckbox = findNode { it.className?.toString() == "android.widget.CheckBox" }
                assertNotNull("The OS-version opt-in must be accessible", systemCheckbox)
                try { assertFalse("System information must be off by default", systemCheckbox!!.isChecked) }
                finally { systemCheckbox?.recycle() }

                clickTextWithScroll("提交反馈")
                var receiptId: String? = null
                waitFor(40_000, "The production feedback submission did not display its receipt") {
                    receiptId = readSubmittedReceipt()
                    if (receiptId == null) scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    receiptId != null
                }
                val id = receiptId!!
                val encryptedFile = File(target.noBackupFilesDir, "feedback-v1.bin")
                assertTrue("Successful submission must persist an encrypted receipt", encryptedFile.isFile)
                val bytes = encryptedFile.readBytes()
                assertTrue("The encrypted store must have an IV and authentication tag", bytes.size > 29)
                assertEquals("Encrypted store format marker", 1, bytes[0].toInt())
                val raw = String(bytes, StandardCharsets.ISO_8859_1)
                assertFalse("Synthetic message must not be present in plaintext storage", raw.contains(message))
                assertFalse("Receipt JSON must not be stored as plaintext", raw.contains("lookupToken"))
                // Only the public receipt ID and synthetic QA metadata are retained by the test.
                // The private lookup token stays inside the production encrypted store.
                assertTrue("Save test receipt metadata for the post-restart stage", prefs.edit()
                    .putString("receipt_id", id).putString("synthetic_message", message)
                    .putInt("submit_pid", Process.myPid()).putLong("submitted_at", timestamp).commit())
                report.put("receiptId", id).put("syntheticQa", true).put("contactEntered", false)
                    .put("systemInfoSelected", false).put("encryptedStoreBytes", bytes.size)
            }
        }
    }

    @Test(timeout = 120_000)
    fun restoreReceiptAfterProcessRestartAndRefresh() {
        checked("feedback_restore_after_restart_and_refresh") { report ->
            val id = prefs.getString("receipt_id", null)
            val message = prefs.getString("synthetic_message", null)
            assertNotNull("Run the submission stage before force-stopping and invoking this stage", id)
            assertNotNull("Synthetic QA metadata must survive across stages", message)
            assertTrue("The host must restart the app process between test stages", prefs.getInt("submit_pid", -1) != Process.myPid())
            openFeedback().use {
                waitForTextWithScroll("回执 $id")
                assertTrue("The restored receipt must preserve its synthetic summary", containsText(message!!))
                assertTrue("The production encrypted store must survive process restart", File(target.noBackupFilesDir, "feedback-v1.bin").isFile)
                clickReceiptRefresh(id!!)
                waitFor(40_000, "Refreshing the restored receipt did not complete successfully") {
                    val refreshed = containsText("已更新处理进度")
                    if (!refreshed) scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                    refreshed
                }
                report.put("receiptId", id).put("restartedProcess", true).put("queriedProductionService", true)
            }
        }
    }

    private fun openFeedback(): ActivityScenario<MainActivity> {
        val intent = Intent(target, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val scenario = ActivityScenario.launch<MainActivity>(intent)
        try {
            instrumentation.waitForIdleSync()
            waitFor(30_000, "The release chat UI did not expose Settings") {
                val button = findNode { it.contentDescription?.toString() == "打开设置" }
                if (button == null) false else try { clickNodeOrParent(button) } finally { button.recycle() }
            }
            clickTextWithScroll("反馈与建议")
            waitFor(20_000, "Feedback screen did not load") { containsText("让胖嘟更好用") }
            return scenario
        } catch (error: Throwable) {
            scenario.close()
            throw error
        }
    }

    private fun clickTextWithScroll(text: String) {
        waitFor(20_000, "Unable to reach UI action: $text") {
            val node = findNode { it.isVisibleToUser && it.text?.toString() == text }
            val clicked = if (node == null) false else try { clickNodeOrParent(node) } finally { node.recycle() }
            if (!clicked) scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            clicked
        }
        instrumentation.waitForIdleSync()
    }

    private fun waitForTextWithScroll(text: String) {
        waitFor(15_000, "The expected receipt was not visible after restarting") {
            val node = findNode { it.isVisibleToUser && it.text?.toString() == text }
            val visible = node != null
            node?.recycle()
            if (!visible) scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            visible
        }
    }

    private fun clickReceiptRefresh(id: String) {
        waitFor(15_000, "Unable to find Refresh within the restored receipt card") {
            var parent = findNode { it.isVisibleToUser && it.text?.toString() == "回执 $id" }
            var clicked = false
            var depth = 0
            try {
                while (parent != null && depth < 7 && !clicked) {
                    val button = findInTree(parent, { it.isVisibleToUser && it.text?.toString() == "刷新" }, 0)
                    if (button != null) {
                        try { clicked = clickNodeOrParent(button) } finally { button.recycle() }
                    }
                    val next = if (clicked) null else parent.parent
                    parent.recycle()
                    parent = next
                    depth++
                }
            } finally { parent?.recycle() }
            if (!clicked) scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            clicked
        }
    }

    private fun readSubmittedReceipt(): String? {
        val node = findNode { it.text?.toString()?.contains("已收到 · 回执 ") == true } ?: return null
        try {
            val match = Pattern.compile("已收到 · 回执 ([A-Za-z0-9_-]{1,128})").matcher(node.text?.toString().orEmpty())
            return if (match.find()) match.group(1) else null
        } finally { node.recycle() }
    }

    private fun containsText(text: String): Boolean {
        val node = findNode { it.text?.toString()?.contains(text) == true }
        val result = node != null
        node?.recycle()
        return result
    }

    private fun findEditableNodes(): ArrayList<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val root = automation.rootInActiveWindow ?: return result
        try { collectEditables(root, result, 0) } finally { root.recycle() }
        return result
    }

    private fun collectEditables(node: AccessibilityNodeInfo, result: ArrayList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 80) return
        if (node.isEditable && node.isVisibleToUser) result.add(AccessibilityNodeInfo.obtain(node))
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { collectEditables(child, result, depth + 1) } finally { child.recycle() }
        }
    }

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = automation.rootInActiveWindow ?: return null
        try {
            if (root.packageName?.toString() != target.packageName) return null
            return findInTree(root, predicate, 0)
        } finally { root.recycle() }
    }

    private fun findInTree(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean, depth: Int): AccessibilityNodeInfo? {
        if (depth > 80) return null
        if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                val found = findInTree(child, predicate, depth + 1)
                if (found != null) return found
            } finally { child.recycle() }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        var depth = 0
        try {
            while (current != null && depth < 8) {
                if (current.isClickable && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val next = current.parent
                current.recycle()
                current = next
                depth++
            }
            return false
        } finally { current?.recycle() }
    }

    private fun scroll(action: Int): Boolean {
        val node = findNode { it.isScrollable && !it.isEditable && it.isVisibleToUser } ?: return false
        try { return node.performAction(action) } finally { node.recycle() }
    }

    private fun waitFor(timeoutMillis: Long, failure: String, condition: (Unit) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition(Unit)) return
            SystemClock.sleep(200)
        }
        fail(failure)
    }

    private fun checked(name: String, action: (JSONObject) -> Unit) {
        val report = JSONObject().put("test", name).put("passed", false)
        val started = SystemClock.elapsedRealtime()
        try {
            assertEquals("Feedback test must use the optimized non-debuggable target", 0,
                target.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
            action(report)
            report.put("passed", true)
        } catch (error: Throwable) {
            report.put("errorType", error.javaClass.name).put("error", error.message.orEmpty())
            throw error
        } finally {
            report.put("durationMillis", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(0, Bundle().apply { putString("feedback_release_report", report.toString()) })
        }
    }
}
