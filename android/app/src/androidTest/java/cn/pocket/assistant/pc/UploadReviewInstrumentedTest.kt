package cn.pocket.assistant.pc

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class UploadReviewInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val item = checkNotNull(UploadDraft.create(Computer(name="测试电脑",host="192.168.5.49",user="qa",
        fingerprint="SHA256:"+"D".repeat(43), pairedPhone="a".repeat(64)), "测试材料.txt", "测试正文\n".repeat(500)))

    @Test fun compactChipDoesNotExposeBodyAndCanBeRemoved() {
        var removed = 0
        ui.setContent {
            PocketTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density,1.5f)) {
                    Column(Modifier.width(255.dp)) {
                        UploadDraftChip(item,"仅本次") { removed++ }
                    }
                }
            }
        }
        ui.onNodeWithText("测试材料.txt").assertIsDisplayed()
        ui.onNodeWithText("测试正文",substring=true).assertDoesNotExist()
        ui.onNodeWithTag("pc-drop-upload").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1,removed) }
    }

    @Test fun longPreviewHasExplicitConfirmationAndBackDoesNotSend() {
        var sent = 0
        val open = mutableStateOf(true)
        ui.setContent { PocketTheme {
            if(open.value) UploadReview(item,"概括异常","Codex CLI","测试电脑",
                dismiss = { open.value = false }, confirm = { sent++; open.value = false })
        } }
        ui.onNodeWithText("测试电脑 · 测试材料.txt").assertIsDisplayed()
        ui.onNodeWithText("概括异常").assertIsDisplayed()
        ui.onNodeWithText("测试正文",substring=true).assertExists()
        ui.onNodeWithTag("pc-edit-upload").assertIsDisplayed().performClick()
        ui.onNodeWithTag("pc-send-upload").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0,sent); open.value = true }
        ui.onNodeWithTag("pc-send-upload").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1,sent) }
    }
}
