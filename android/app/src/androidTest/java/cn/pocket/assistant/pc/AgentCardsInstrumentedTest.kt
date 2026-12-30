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
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.TaskTraceCard
import cn.pocket.assistant.tasks.TaskStep
import cn.pocket.assistant.tasks.TaskTrace
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentCardsInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun chatProposalHasOnlyAComputerPageEntryAndNoLocalDecision() {
        val trace = TaskTrace("pc", 1000L, "complete", steps = listOf(
            TaskStep("proposal", "pc_run_agent", "waiting_user", "槽 2 · 尚未发送", approval = "waiting")
        ), finishedAt = 2000L)
        ui.setContent { PocketTheme { TaskTraceCard(trace) } }
        ui.onNodeWithText("到电脑页核对任务").assertIsDisplayed()
        ui.onNodeWithText("电脑请求 · 当时待确认 · 1秒").performClick()
        ui.onNodeWithText("提请确认电脑任务").performClick()
        ui.onNodeWithText("槽 2 · 尚未发送").assertIsDisplayed()
        for (label in listOf("允许本次", "始终允许", "拒绝", "重试"))
            ui.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun narrowApprovalResolvesByKindOncePerRequestAndDoesNotTrustLabels() {
        val request = mutableStateOf(AgentPermission(1, "读取文件", listOf(
            AgentChoice("deny", "允许此操作", "reject_once"),
            AgentChoice("consent", "拒绝此操作", "allow_once")
        )))
        val answers = mutableListOf<String?>()
        ui.setContent {
            PocketTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                    Column(Modifier.width(240.dp)) {
                        AgentApproval(request.value) { answers.add(it) }
                    }
                }
            }
        }
        ui.onNodeWithText("允许此操作").assertDoesNotExist()
        ui.onNodeWithTag("agent-allow").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithTag("agent-allow").assertIsNotEnabled()
        ui.onNodeWithTag("agent-reject").assertIsNotEnabled()
        ui.onNodeWithTag("agent-cancel").assertIsNotEnabled()
        ui.runOnIdle { request.value = request.value.copy(rpcId = 2) }
        ui.onNodeWithTag("agent-reject").performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle { request.value = request.value.copy(rpcId = 3) }
        ui.onNodeWithTag("agent-cancel").performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf("consent", "deny", null), answers) }
    }

    @Test fun unsupportedOrAmbiguousOptionsLeaveOnlyCancellation() {
        val request = AgentPermission(4, "检查文件", listOf(
            AgentChoice("persist", "允许一次", "allow_always"),
            AgentChoice("a", "允许", "allow_once"),
            AgentChoice("b", "允许", "allow_once")
        ))
        val answers = mutableListOf<String?>()
        ui.setContent { PocketTheme { AgentApproval(request) { answers.add(it) } } }
        ui.onNodeWithTag("agent-allow").assertIsNotEnabled()
        ui.onNodeWithTag("agent-reject").assertIsNotEnabled()
        ui.onNodeWithTag("agent-cancel").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf<String?>(null), answers) }
    }

    @Test fun timelineStartsEmptyAndShowsMostRecentDiffOnlyWhenOpened() {
        val history = mutableStateOf(emptyList<AgentEvent>())
        ui.setContent { PocketTheme { AgentTimeline(history.value) } }
        ui.onNodeWithTag("agent-timeline").assertDoesNotExist()
        ui.runOnIdle {
            history.value = listOf(
                AgentEvent("1", "查看列表", "completed"),
                AgentEvent("2", "编辑", "in_progress", "README.md", "beforeText", "afterText")
            )
        }
        ui.onNodeWithText("工具记录 · 2").assertExists()
        ui.onNodeWithTag("agent-events").assertDoesNotExist()
        ui.onNodeWithTag("agent-timeline-toggle").performClick()
        ui.onNodeWithText("README.md").assertDoesNotExist()
        ui.onNodeWithTag("agent-tool-0").performClick()
        ui.onNodeWithText("README.md").assertExists()
        ui.onNodeWithText("beforeText", substring = true).assertExists()
        ui.onNodeWithText("afterText", substring = true).assertExists()
        ui.onNodeWithTag("agent-tool-0").performClick()
        ui.onNodeWithText("beforeText", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("agent-timeline-toggle").performClick()
        ui.onNodeWithTag("agent-events").assertDoesNotExist()
    }
}
