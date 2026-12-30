package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.core.*
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.usage.*
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigDecimal

@RunWith(AndroidJUnit4::class)
class PricingImportInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val connection = Connection("price-fixture", "openai", "测试中转站", "https://prices.example/v1", "test-key-not-real", Protocol.RESPONSES)
    private val savedConnection get() = SavedConnection(connection, listOf(ModelInfo("test-model", "Test")), "test-model")
    private fun rule(value: String) = PriceRule(connection.id, "test-model", "USD", BigDecimal(value), BigDecimal("12"),
        sourceKind = "sub2api", sourceLabel = "测试分组展示价", importedAt = 1794000000000L, connectionScope = PriceScope.forConnection(connection))
    private inner class FakePort : PricingImportPort {
        var fetched = 0
        var applied: List<PriceRule>? = null
        var replaceManual: Boolean? = null
        var failure = false
        var gate: CompletableDeferred<Unit>? = null
        var applyGate: CompletableDeferred<Unit>? = null
        val catalog = PricingCatalog("测试价格目录", listOf(
            PricingGroup("a", "标准组", listOf(rule("3")), BigDecimal.ONE),
            PricingGroup("b", "优惠组", listOf(rule("1.5")), BigDecimal("0.5"))
        ))
        override suspend fun upstream(connection: Connection, models: Set<String>): PricingCatalog {
            assertEquals(setOf("test-model"), models); fetched++
            gate?.await(); check(!failure) { "站点价格暂不可用" }; return catalog
        }
        override suspend fun reference(connection: Connection, models: Set<String>) = upstream(connection, models)
        override suspend fun apply(connectionId: String, rules: List<PriceRule>, replaceManual: Boolean): Boolean {
            assertEquals(connection.id, connectionId)
            applied = rules; this.replaceManual = replaceManual; applyGate?.await(); return true
        }
    }
    private fun show(port: PricingImportPort, connections: List<SavedConnection> = listOf(savedConnection), prices: List<PriceRule> = emptyList()) {
        ui.activityRule.scenario.onActivity { it.setContent { PocketTheme(dark = true) {
            Surface(Modifier.fillMaxSize()) { Box(Modifier.systemBarsPadding()) { PricingImportView(connections, prices, port = port) } }
        } } }
    }
    private fun click(tag: String) { ui.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun screenshot(name: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "qa-v006").also { it.mkdirs() }
        ui.waitForIdle()
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun fetchPreviewChooseGroupThenApplyWithoutChangingManualDefault() {
        val port = FakePort(); show(port)
        screenshot("price-import-entry")
        click("fetch-upstream-pricing")
        assertEquals(1, port.fetched); assertNull(port.applied)
        click("pricing-group-b")
        ui.onNodeWithText("优惠组 · 匹配 1 个模型").assertExists()
        ui.onNodeWithText("原币：1.5 / 12 / 未提供 / 未提供 USD").assertExists()
        ui.onNodeWithText("此组倍率 0.5，下方单价已包含，不会重复相乘。").performScrollTo().assertIsDisplayed()
        screenshot("price-preview")
        click("apply-prices")
        ui.runOnIdle { assertEquals(false, port.replaceManual); assertEquals(BigDecimal("1.5"), port.applied!!.single().inputPerMillion) }
        ui.onNodeWithTag("pricing-notice").performScrollTo().assertIsDisplayed()
        screenshot("price-applied")
    }

    @Test fun failedFetchRetainsSavedPricesAndCannotApplyANewTable() {
        val port = FakePort().apply { failure = true }; show(port, prices = listOf(rule("9")))
        click("fetch-upstream-pricing")
        ui.onNodeWithText("站点价格暂不可用").assertExists()
        ui.onNodeWithText("当前已保存价格").assertExists()
        ui.onNodeWithText("原币：9 / 12 / 未提供 / 未提供 USD").assertExists()
        ui.onNodeWithTag("apply-prices").assertDoesNotExist()
        assertNull(port.applied)
    }

    @Test fun cancellationAndUnverifiedConnectionNeverApplyPrices() {
        val port = FakePort().apply { gate = CompletableDeferred() }; show(port)
        click("fetch-reference-pricing")
        ui.onNodeWithText("取消读取").performScrollTo().performClick()
        port.gate!!.complete(Unit)
        ui.onNodeWithText("已取消，旧价格保留。").assertExists()
        ui.onNodeWithTag("apply-prices").assertDoesNotExist()
        assertNull(port.applied)
    }

    @Test fun savingDoesNotOfferReadCancellationOrClaimOldPricesRemain() {
        val port = FakePort().apply { applyGate = CompletableDeferred() }; show(port)
        click("fetch-upstream-pricing"); click("apply-prices")
        ui.onNodeWithText("正在保存价格…").assertExists()
        ui.onNodeWithText("取消读取").assertDoesNotExist()
        ui.onNodeWithTag("apply-prices").assertIsNotEnabled()
        port.applyGate!!.complete(Unit)
        ui.onNodeWithText("价格已应用。之后的新请求使用新价格，历史费用未改动。").assertExists()
    }

    @Test fun noVerifiedConnectionShowsSetupInsteadOfFetching() {
        val port = FakePort(); show(port, listOf(savedConnection.copy(verifiedModel = null)))
        ui.onNodeWithTag("fetch-upstream-pricing").assertIsNotEnabled()
        ui.onNodeWithTag("import-price-json").assertIsNotEnabled()
        assertEquals(0, port.fetched)
    }

    @Test fun productionUsagePageExposesPriceImportWithoutAnyAccount() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开会话侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        ui.onNodeWithText("用量与费用").performClick()
        ui.onNodeWithText("价格管理").performScrollTo().performClick()
        ui.onNodeWithText("自动价格 / 来源").performScrollTo().performClick()
        ui.onNodeWithText("模型价格").assertExists()
        ui.onNodeWithTag("fetch-upstream-pricing").assertExists()
        screenshot("production-price-settings")
    }
}
