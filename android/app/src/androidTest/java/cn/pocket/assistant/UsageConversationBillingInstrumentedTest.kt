package cn.pocket.assistant

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.usage.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal

/** Isolated widgets on an emulator. No saved accounts, ledger singleton, MainActivity or network. */
@RunWith(AndroidJUnit4::class)
class UsageConversationBillingInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun currentChatSeparatesRelaysSharingAModelAndResetsFiltersWhenScopeChanges() {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val state = fixture()
        var active by mutableStateOf<String?>("chat-a")
        ui.setContent {
            PocketTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val data = UsageFilterPanel(state, emptyMap(), active)
                        UsageDashboardCards(data)
                        UsageCostBreakdown(data)
                    }
                }
            }
        }
        ui.onNodeWithText("已知部分 约 ¥0.3").assertExists()
        ui.onNodeWithText("含 1 次归档请求").assertExists()
        ui.onNodeWithText("中转甲 · shared").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("中转乙 · shared").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("usage-relay").performScrollTo().performClick()
        ui.onNodeWithText("中转甲").performClick()
        ui.onNodeWithText("约 ¥0.1").assertExists()
        ui.onNodeWithText("上游报告 1 次 · 0.1 CNY").assertExists()
        ui.onNodeWithText("中转乙 · shared").assertDoesNotExist()
        ui.onNodeWithTag("usage-relay").performScrollTo().performClick()
        ui.onNodeWithText("中转乙").performClick()
        ui.onNodeWithText("已知部分 约 ¥0.2").assertExists()
        ui.onNodeWithTag("usage-model").performScrollTo().performClick()
        ui.onNodeWithText("other-chat-only").assertDoesNotExist()
        ui.onNodeWithText("shared").performClick()
        ui.onNodeWithText("约 ¥0.2").assertExists()
        ui.onNodeWithText("本地估算 1 次 · 0.2 CNY").assertExists()
        ui.onNodeWithText("费用未知 1 次 · 未计入金额").assertDoesNotExist()
        ui.onNodeWithTag("usage-all-chats").performScrollTo().performClick()
        ui.onNodeWithText("全部中转站").assertExists()
        ui.onNodeWithText("全部模型").assertExists()
        ui.onNodeWithText("已知部分 约 ¥0.7").assertExists()
        ui.onNodeWithTag("usage-current-chat").performScrollTo().performClick()
        ui.onNodeWithText("已知部分 约 ¥0.3").assertExists()
        ui.runOnIdle { active = "chat-b" }
        ui.onNodeWithText("约 ¥0.4").assertExists()
        ui.onNodeWithText("中转乙 · other-chat-only").assertExists()
        ui.runOnIdle { active = null }
        ui.onNodeWithTag("usage-current-chat").assertDoesNotExist()
        ui.onNodeWithText("已知部分 约 ¥0.7").assertExists()
    }

    private fun fixture(): UsageLedgerState {
        fun row(id: String, relay: String, model: String, chat: String?, amount: String?, upstream: Boolean = false): UsageEntry {
            val ticket = UsageTicket(id, 1L, "example", relay, if (relay == "a") "中转甲" else "中转乙",
                "https://$relay.invalid:443", model, "RESPONSES", if (chat == null) "api_test" else "chat", null, chat)
            val money = amount?.let { Money(BigDecimal(it), "CNY") }
            val usage = ApiUsage(inputTokens = 100, outputTokens = 5, totalTokens = 105, reportedCost = money.takeIf { upstream })
            val kind = when { money == null -> "unknown"; upstream -> "upstream"; else -> "estimated" }
            return UsageEntry(ticket, usage, "completed", CostAssessment(kind, money, "synthetic"))
        }
        return UsageLedgerState(loaded = true,
            archives = listOf(UsageArchive.from(row("1", "a", "shared", "chat-a", "0.1", true))),
            entries = listOf(row("2", "b", "shared", "chat-a", "0.2"),
                row("3", "b", "unknown-model", "chat-a", null),
                row("4", "b", "other-chat-only", "chat-b", "0.4", true),
                row("5", "a", "api-test", null, null)))
    }
}
