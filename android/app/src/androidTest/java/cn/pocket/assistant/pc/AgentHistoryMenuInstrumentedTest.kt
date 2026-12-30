package cn.pocket.assistant.pc

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentHistoryMenuInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    // All storage, identifiers and callbacks are local to the test. No ComputerSession is created.
    private val disk = mutableMapOf<String, String>()
    private val store = AgentHistory({ disk[it] }) { pc, value ->
        if (value == null) disk.remove(pc) else disk[pc] = value
    }
    private val pc = mutableStateOf("a")
    private val busy = mutableStateOf(false)
    private val selected = mutableListOf<Pair<String, String>>()
    private val removed = mutableListOf<Pair<String, String>>()

    private fun show(activeId: String? = null) {
        val revision = mutableStateOf(0)
        ui.setContent {
            PocketTheme {
                val history = androidx.compose.runtime.remember(pc.value, revision.value) {
                    store.recent(pc.value)
                }
                AgentHistoryMenuContent(
                    pcId = pc.value, history = history, currentId = activeId,
                    connected = activeId != null, hosted = false, busy = busy.value,
                    onUse = { device, id -> selected.add(device to id) },
                    onRemove = { device, id ->
                        removed.add(device to id)
                        store.remove(device, id)
                        revision.value++
                    }
                )
            }
        }
    }

    @Test fun resumeShortcutIsManualAndRequiresLogin() {
        val previous = store.record("paired", AgentSpec.CODEX_CLI, true, "D:\\Test", "a".repeat(32)).single()
        val login = mutableStateOf(false)
        var taps = 0
        ui.setContent { PocketTheme { ResumeHostedAction(previous,login.value) { taps++ } } }
        ui.onNodeWithTag("pc-rejoin").assertIsNotEnabled()
        ui.onNodeWithText("Codex CLI").assertExists()
        ui.runOnIdle { login.value=true }
        ui.onNodeWithTag("pc-rejoin").assertIsEnabled()
        ui.runOnIdle { assertEquals(0,taps) }
        ui.onNodeWithTag("pc-rejoin").performClick()
        ui.runOnIdle { assertEquals(1,taps) }
    }

    private fun open() { ui.onNodeWithTag("agent-history").performClick() }
    private fun click(label: String) { ui.onNodeWithText(label).performClick() }

    @Test fun changingComputerDropsOpenConfirmationAndRemovalOnlyAffectsSelectedDevice() {
        val first = store.record("a", AgentSpec.CODEX, false, "/alpha").single()
        val second = store.record("b", AgentSpec.CLAUDE, true, "/beta").single()
        show()
        open()
        ui.onNodeWithText("/alpha").assertExists()
        ui.onNodeWithText("/beta").assertDoesNotExist()
        click("移除")
        ui.onNodeWithText("移除这条记录？").assertExists()
        ui.runOnIdle { pc.value = "b" }
        ui.onNodeWithText("移除这条记录？").assertDoesNotExist()
        open()
        ui.onNodeWithText("/alpha").assertDoesNotExist()
        ui.onNodeWithText("/beta").assertExists()
        click("移除")
        click("返回")
        ui.runOnIdle { assertTrue(removed.isEmpty()) }
        click("移除")
        ui.onNodeWithText("移除这条记录？").assertExists()
        click("移除")
        ui.onNodeWithText("还没有连接过智能体").assertExists()
        ui.runOnIdle {
            assertEquals(listOf("b" to second.id), removed)
            assertEquals(listOf(first), store.recent("a"))
            assertTrue(store.recent("b").isEmpty())
            assertTrue(selected.isEmpty())
            pc.value = "a"
        }
        open()
        ui.onNodeWithText("/alpha").assertExists()
    }

    @Test fun directVisitRequiresConfirmationAndExplainsItWillStartFresh() {
        val first = store.record("a", AgentSpec.CODEX, false, "/alpha").single()
        show()
        open()
        click("用此配置新建")
        ui.onNodeWithText("直连将新建会话，之前的对话不会恢复。").assertExists()
        click("返回")
        ui.runOnIdle { assertTrue(selected.isEmpty()) }
        click("用此配置新建")
        click("使用配置")
        ui.onNodeWithText("最近的智能体会话").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf("a" to first.id), selected)
            assertTrue(removed.isEmpty())
        }
    }

    @Test fun switchingFromActiveVisitWarnsAboutDisconnectAndInvalidatesPendingChoiceWhenBusy() {
        val current = store.record("a", AgentSpec.CODEX, false, "/alpha").single()
        val other = store.record("a", AgentSpec.CLAUDE, true, "/beta").first()
        show(current.id)
        open()
        ui.onNodeWithText("当前会话").assertExists()
        ui.onNodeWithText("用此配置新建").assertDoesNotExist()
        ui.onAllNodesWithText("移除").assertCountEquals(1)
        click("选择托管配置")
        ui.onNodeWithText("断开并切换会话？").assertExists()
        ui.onNodeWithText("当前直连任务可能中止", substring = true).assertExists()
        ui.onNodeWithText("只有电脑仍在托管", substring = true).assertExists()
        ui.runOnIdle { busy.value = true }
        ui.onNodeWithTag("agent-history").assertIsNotEnabled()
        ui.onNodeWithText("断开并切换").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(selected.isEmpty())
            busy.value = false
        }
        ui.onNodeWithText("断开并切换").assertDoesNotExist()
        open()
        click("选择托管配置")
        click("断开并切换")
        ui.runOnIdle {
            assertEquals(listOf("a" to other.id), selected)
            assertTrue(removed.isEmpty())
        }
    }
}
