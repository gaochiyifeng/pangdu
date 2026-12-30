package cn.pocket.assistant

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production editor with in-memory callbacks only. No ViewModel, real accounts, API calls or browser. */
@RunWith(AndroidJUnit4::class)
class VendorEditorSafetyInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val vendor = manufacturers.first { it.id == "openrouter" }
    private val grant = Connection("or_grant_fixture", vendor.id, "授权样例", vendor.defaultBaseUrl,
        "sk-or-v1-" + "a".repeat(64), Protocol.CHAT_COMPLETIONS)
    private val manual = grant.copy(id = "manual", name = "手动样例", baseUrl = "https://sample.invalid/v1", apiKey = "synthetic-only")
    private val available = listOf(ModelInfo("sample-a", "型号甲"), ModelInfo("sample-b", "型号乙"))
    private var connections by mutableStateOf(listOf(SavedConnection(manual, available, "sample-a"), SavedConnection(grant)))
    private var busy by mutableStateOf(false)
    private val requests = mutableListOf<Pair<String, String?>>()
    private val saved = mutableListOf<String>()
    private val selected = mutableListOf<String>()

    private fun show(id: String) {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        ui.setContent {
            PocketTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    VendorEditorForm(vendor, id, connections, checking = false, available = true,
                        runningConnections = if (busy) setOf(manual.id) else emptySet(), chatBusy = busy,
                        onSelect = { selected.add(it) }, onSave = { saved.add(it.id) },
                        onTest = { c, model ->
                            requests.add(c.id to model)
                            if (c.id == grant.id && model == null) {
                                connections = connections.map { if (it.connection.id == grant.id) it.copy(models = available) else it }
                            }
                        },
                        onStop = {}, onError = { throw AssertionError(it) })
                }
            }
        }
    }

    @Test fun directGrantEntryLocksAddressAndRequiresSeparateSelectionAndTest() {
        show(grant.id)
        ui.onNodeWithText("中转站名称").assert(hasText(grant.name))
        ui.onNodeWithTag("connection-key").assertDoesNotExist()
        ui.onNodeWithText(grant.apiKey, substring = true).assertDoesNotExist()
        ui.onNodeWithText("API 基础地址").assertIsNotEnabled()
        ui.onNodeWithText("高级接口设置").performScrollTo().performClick()
        ui.onNodeWithText("模型列表路径").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("获取模型列表").performScrollTo().performClick()
        ui.onNodeWithText("测试所选型号（可能计费）").assertIsNotEnabled()
        ui.onNodeWithTag("connection-pick-model").performScrollTo().performClick()
        ui.onNodeWithText("型号乙").performClick()
        ui.runOnIdle {
            assertEquals(1, requests.size)
            assertEquals(grant.id, requests.first().first)
            assertNull(requests.first().second)
            assertTrue(selected.isEmpty())
        }
        ui.onNodeWithText("测试所选型号（可能计费）").performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(2, requests.size)
            assertEquals(grant.id to "sample-b", requests.last())
        }
        ui.onNodeWithText("添加中转站").performScrollTo().performClick()
        ui.onNodeWithTag("connection-key").assertExists()
        ui.onNodeWithText("保存、获取模型并测试").assertIsNotEnabled()
    }

    @Test fun callbackPasteCannotBeSavedOrTestedAndBusyChatCannotSwitch() {
        show(manual.id)
        ui.onNodeWithTag("connection-key").performScrollTo()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .performTextReplacement("http://127.0.0.1:18765/oauth/callback?code=fixture")
        ui.onNodeWithText("请填写 API Key，授权回调网址或参数不能用作密钥。").assertExists()
        ui.onNodeWithText("保存、获取模型并测试").assertIsNotEnabled()
        ui.onNodeWithText("保存草稿").assertIsNotEnabled()
        ui.onNodeWithTag("connection-key").performScrollTo().performTextReplacement("manual-sample-key")
        ui.onNodeWithText("保存、获取模型并测试").assertIsEnabled()
        ui.runOnIdle { busy = true }
        ui.onNodeWithText("使用").assertIsNotEnabled()
        ui.onNodeWithText("保存、获取模型并测试").assertIsNotEnabled()
        ui.onNodeWithText("保存草稿").assertIsNotEnabled()
        ui.runOnIdle { assertTrue(requests.isEmpty() && saved.isEmpty() && selected.isEmpty()) }
    }

    @Test fun staleRouteCannotEditTheFirstAccount() {
        show("already-removed")
        ui.onNodeWithText("找不到指定连接，请返回账号列表重新选择。").assertExists()
        ui.onNodeWithTag("connection-key").assertDoesNotExist()
        ui.onNodeWithText("保存、获取模型并测试").assertDoesNotExist()
    }
}
