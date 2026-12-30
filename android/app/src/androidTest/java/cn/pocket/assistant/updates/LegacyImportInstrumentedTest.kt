package cn.pocket.assistant.updates

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic shared text only. No clipboard, files, network or real account state. */
@RunWith(AndroidJUnit4::class)
class LegacyImportInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val body = "胖嘟对话记录.md\n\n# 胖嘟对话记录\n\n### 用户\n\n问\n\n### 胖嘟\n\n答\n\n### 用户\n\n标题"

    @Test fun explicitPasteRequiresPreview() {
        var observed: String? = null
        ui.setContent { MaterialTheme { LegacyPasteDialog({}, { observed = it }) } }
        ui.onNodeWithText("预览").assertIsNotEnabled()
        ui.onNodeWithTag("legacy-text").performTextReplacement(body)
        ui.runOnIdle { assertNull(observed) }
        ui.onNodeWithText("预览").performClick()
        ui.runOnIdle { assertEquals(body, observed) }
    }

    @Test fun reviewCanUndoJoinAndSubmitOnlyOnce() {
        val preview = PortableBackup.previewPaste(body)
        val confirms = mutableListOf<Set<Int>>()
        ui.setContent { MaterialTheme { LegacyReviewDialog(preview, true, {}, { confirms += it }) } }
        ui.onNodeWithText("核对对话 · 3 条").assertExists()
        fun toggle() {
            ui.onNodeWithTag("legacy-sections").performScrollToNode(hasTestTag("legacy-join-2"))
            ui.onNodeWithTag("legacy-join-2").performClick()
        }
        toggle()
        ui.onNodeWithText("核对对话 · 2 条").assertExists()
        ui.onNodeWithText("已合并 · ### 用户").assertExists()
        toggle()
        ui.onNodeWithText("核对对话 · 3 条").assertExists()
        toggle()
        ui.runOnIdle { assertTrue(confirms.isEmpty()) }
        ui.onNodeWithText("确认导入").performClick()
        ui.onNodeWithText("确认导入").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(listOf(setOf(2)), confirms) }
    }

    @Test fun stalePreviewCannotWrite() {
        val preview = PortableBackup.previewPaste(body)
        var cancelled = false
        ui.setContent { MaterialTheme { LegacyReviewDialog(preview, false, { cancelled = true }, { fail("unexpected merge") }) } }
        ui.onNodeWithText("确认导入").assertIsNotEnabled()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertTrue(cancelled) }
    }
}
