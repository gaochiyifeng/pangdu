package cn.pocket.assistant.extensions.mcp

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpScreenInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private fun summary(tools: List<McpToolInfo> = emptyList(), verified: Boolean = false) = McpServerSummary(
        "test-server", "Test service", "https://example.test/mcp", false, false, false, verified,
        if (verified) 1 else 0, "2025-11-25", tools, emptySet(), null, 0)

    @Test fun unverifiedServiceCannotBeEnabled() {
        var changed = false
        ui.setContent { MaterialTheme {
            McpServerCard(summary(), false, { changed = true }, {}, {}, {}, {}, {})
        } }
        ui.onNodeWithTag("mcp-enable-test-server").assertIsNotEnabled().assertIsOff()
        ui.runOnIdle { assertFalse(changed) }
    }

    @Test fun checkboxChangesStayLocalUntilExplicitSave() {
        val tool = McpToolInfo("write_note", "Write a note", "{\"type\":\"object\"}", "a".repeat(64), false)
        var saved: Set<String>? = null
        ui.setContent { MaterialTheme {
            McpToolGrantDialog(summary(listOf(tool), true), {}, { saved = it })
        } }
        ui.onNodeWithTag("mcp-grant-write_note").assertIsOff().performClick().assertIsOn()
        ui.runOnIdle { assertNull(saved) }
        ui.onNodeWithTag("mcp-save-grants").performClick()
        ui.runOnIdle { assertEquals(setOf("write_note"), saved) }
    }

    @Test fun requiredAsyncTaskToolCannotBeAuthorized() {
        val tool = McpToolInfo("async_tool", "Requires asynchronous execution", "{\"type\":\"object\"}", "a".repeat(64), false, "此工具要求尚未支持的 MCP 异步任务协议。")
        var saved: Set<String>? = null
        ui.setContent { MaterialTheme {
            McpToolGrantDialog(summary(listOf(tool), true), {}, { saved = it })
        } }
        ui.onNodeWithTag("mcp-grant-async_tool").assertIsNotEnabled().assertIsOff()
        ui.onNodeWithTag("mcp-save-grants").performClick()
        ui.runOnIdle { assertEquals(emptySet<String>(), saved) }
    }
}
