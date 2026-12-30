package cn.pocket.assistant

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.usage.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/** Emulator-only synthetic scene. Never opens MainActivity, UsageLedger, or a network client. */
@RunWith(AndroidJUnit4::class)
class UsageDashboardInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun phoneDashboardShowsRealWidgetsAndFiltersSyntheticTotals() {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val state = fixture()
        var showFilters by mutableStateOf(true)
        ui.setContent {
            PocketTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("用量与费用 · 本地样例", style = MaterialTheme.typography.titleMedium)
                        val data = if (showFilters) UsageFilterPanel(state, mapOf("relay-a" to "样例中转 A", "relay-b" to "样例中转 B"))
                            else UsageAnalytics.dashboard(state)
                        UsageDashboardCards(data)
                        UsageDashboardCharts(data)
                    }
                }
            }
        }
        ui.onNodeWithText("请求次数").assertIsDisplayed()
        ui.onNodeWithText("6").assertIsDisplayed()
        ui.onNodeWithText("9000").assertIsDisplayed()
        ui.onNodeWithText("人民币参考费用").assertIsDisplayed()
        ui.onNodeWithText("约 ¥0.598759").assertIsDisplayed()
        ui.onNodeWithText("全部中转站").performClick()
        ui.onNodeWithText("样例中转 A").performClick()
        ui.onNodeWithText("3").assertIsDisplayed()
        ui.onNodeWithText("4500").assertIsDisplayed()
        ui.onNodeWithText("约 ¥0.199586").assertIsDisplayed()
        ui.onNodeWithText("全部模型").performClick()
        ui.onNodeWithText("sample-model-a").performClick()
        ui.onNodeWithText("约 ¥0.199586").assertIsDisplayed()
        ui.onNodeWithText("每日请求趋势").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("模型请求分布").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("sample-model-a：3 次").assertExists()

        // Capture the production cards/charts together, without extra fixture filter controls.
        ui.runOnIdle { showFilters = false }
        ui.onNodeWithText("用量与费用 · 本地样例").performScrollTo()
        ui.onNodeWithText("请求次数").assertIsDisplayed()
        ui.onNodeWithText("约 ¥0.598759").assertIsDisplayed()
        ui.onNodeWithText("每日请求趋势").assertIsDisplayed()
        ui.onNodeWithText("模型请求分布").assertIsDisplayed()
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "qa-v007").apply { mkdirs() }
        File(output, "usage-dashboard.png").outputStream().use {
            ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun fixture(): UsageLedgerState {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val entries = (0 until 6).map { i ->
            val first = i < 3
            val relay = if (first) "relay-a" else "relay-b"
            val name = if (first) "样例中转 A" else "样例中转 B"
            val model = if (first) "sample-model-a" else "sample-model-b"
            val started = today.minusDays(if (i % 2 == 0) 1 else 0).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            UsageEntry(
                UsageTicket("sample-$i", started, "sample", relay, name, "https://example.invalid:443", model, "RESPONSES", "chat", null, "sample-conversation", "sample-task"),
                ApiUsage(inputTokens = 1000, outputTokens = 500, totalTokens = 1500), "completed",
                CostAssessment("estimated", Money(BigDecimal(if (first) "0.01" else "0.02"), "USD"), "仅测试样例"),
                elapsedMillis = if (first) 1000 else 3000
            )
        }
        return UsageLedgerState(loaded = true, entries = entries)
    }
}
