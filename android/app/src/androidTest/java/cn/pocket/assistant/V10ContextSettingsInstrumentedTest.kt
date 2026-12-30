package cn.pocket.assistant

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.context.ContextCompactor
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextOptions
import cn.pocket.assistant.context.ContextPreferences
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.Turn
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/** Real production UI/VM with isolated fixture storage. No provider request, credentials or phone action. */
@RunWith(AndroidJUnit4::class)
class V10ContextSettingsInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var app: IsolatedApplication
    private lateinit var vm: AssistantViewModel
    private val viewModels = ViewModelStore()
    private val model = ModelInfo("v10-context-a", "离线上下文 A", contextWindow = 128000,
        metadata = """{"supports_vision":true,"tool_use":false}""", inputTokenLimit = 120000, outputTokenLimit = 8192)
    private val alternate = model.copy(id = "v10-context-b", name = "离线上下文 B")
    private val connection = Connection("v10-relay-a", "v10-provider", "离线测试中转", "https://invalid.example/v1", "", Protocol.RESPONSES, maxOutputTokens = 2048)
    private val secondConnection = connection.copy(id = "v10-relay-b", name = "离线测试中转 B")

    private class IsolatedApplication(private val source: Context) : Application() {
        private val prefix = "v10-context-${UUID.randomUUID()}-"
        private val fixtureRoot = File(source.cacheDir, prefix).apply { mkdirs() }
        private val preferenceNames = mutableSetOf<String>()
        init { attachBaseContext(source) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(fixtureRoot, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(fixtureRoot, "no-backup").apply { mkdirs() }
        override fun getCacheDir(): File = File(fixtureRoot, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val key = prefix + name
            synchronized(preferenceNames) { preferenceNames += key }
            return source.getSharedPreferences(key, mode)
        }
        fun clean() {
            synchronized(preferenceNames) { preferenceNames.toList() }.forEach { source.getSharedPreferences(it, MODE_PRIVATE).edit().clear().commit() }
            fixtureRoot.deleteRecursively()
        }
    }

    @Before fun fixture() {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk")))
        app = IsolatedApplication(InstrumentationRegistry.getInstrumentation().targetContext)
        ui.runOnUiThread { vm = AssistantViewModel(app); viewModels.put("v10-context", vm) }
        ui.waitUntil(15000) { !vm.loading }
        // Seed after loading an empty private store, so ready-model initialization never syncs prices.
        val route = ConversationRoute(connection.id, model.id, false)
        val data = StoredState(
            connections = listOf(SavedConnection(connection, listOf(model, alternate), model.id), SavedConnection(secondConnection, listOf(model, alternate), model.id)),
            selectedConnection = connection.id, selectedModel = model.id,
            sessions = mapOf("v10-chat-a" to listOf(Turn("user", "会话 A 的记录")), "v10-chat-b" to listOf(Turn("user", "会话 B 的记录"))),
            activeConversationKey = "v10-chat-a", conversationRoutes = mapOf("v10-chat-a" to route, "v10-chat-b" to route),
        )
        ui.runOnUiThread {
            setState(data)
            vm.toolsEnabled = false
            ui.activity.setContent { PangduApp(vm, "", 0) }
        }
        ui.waitUntil(15000) { ui.onAllNodesWithText("上下文 ≈", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun setState(state: StoredState) {
        AssistantViewModel::class.java.getDeclaredMethod("setData", StoredState::class.java).apply { isAccessible = true }.invoke(vm, state)
    }
    private fun contextLabel(): String = ui.onNodeWithText("上下文 ≈", substring = true).fetchSemanticsNode()
        .config[SemanticsProperties.Text].joinToString { it.text }

    // The footer computes on Dispatchers.Default after the import coroutine has finished.
    // Compose idleness alone cannot establish that the new estimate is on screen.
    private fun awaitContextLabel(): String {
        val (plan, tokens) = ui.runOnIdle { requireNotNull(vm.contextPreview()) }
        fun compact(value: Int) = if (value < 1000) value.toString()
            else String.format(java.util.Locale.ROOT, "%.1fK", value / 1000.0)
        val expected = "上下文 ≈${compact(tokens)} / ${compact(plan.inputBudget)} ▾"
        ui.waitUntil(10000) { ui.onAllNodesWithText(expected).fetchSemanticsNodes().size == 1 }
        return contextLabel().also { assertEquals(expected, it) }
    }

    @After fun cleanup() {
        if (::vm.isInitialized) ui.runOnUiThread {
            ui.activity.setContent { Text("上下文离线测试结束") }
            viewModels.clear()
        }
        if (::app.isInitialized) app.clean()
    }

    private fun awaitErrorVisibility() {
        // The IME and sheet can still be resizing after Compose has become idle.
        val feedback = ui.onNodeWithTag("context-error")
        try {
            ui.waitUntil(5000) { feedback.isDisplayed() }
        } catch (timeout: ComposeTimeoutException) {
            // Record only layout coordinates. Never dump the form or its semantics tree.
            val bounds = runCatching {
                ui.onAllNodesWithTag("context-error").fetchSemanticsNodes().map {
                    "root=${it.boundsInRoot}, window=${it.boundsInWindow}"
                }.toString()
            }.getOrDefault("unavailable")
            throw AssertionError("context-error not visible within 5000 ms, bounds=$bounds", timeout)
        }
    }

    private fun saveAndVerifyDismissal(expected: ContextOptions) {
        val revision = ui.runOnIdle { vm.contextRevision }
        // The action bar is outside the scrollable form and must be visible without scrolling.
        ui.onNodeWithTag("context-save").assertIsDisplayed().assertIsEnabled().performClick()
        ui.onNodeWithTag("context-error").assertDoesNotExist()
        ui.waitUntil(5000) {
            vm.contextRevision > revision && ui.onAllNodesWithTag("context-save").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(expected, ContextPreferences(app).get(connection.id, model.id, connection.platformId))
        ui.runOnIdle {
            assertEquals(revision + 1, vm.contextRevision)
            assertEquals(expected, vm.contextOptions(connection.id, model.id))
        }
    }

    @Test fun footerClickSavesModelBudgetAndAnotherChatSharesItWithoutSharingHistory() {
        ui.onNodeWithText("上下文 ≈", substring = true).performClick()
        val input = ui.onNodeWithTag("context-window-input")
        input.performScrollTo().performClick().performTextReplacement("24000")
        input.assertTextContains("24000").performImeAction()
        input.assertIsNotFocused()
        ui.onNodeWithTag("context-auto-compress").performScrollTo().assertIsOn().performClick().assertIsOff()
        saveAndVerifyDismissal(ContextOptions(24000, false, 82))
        ui.runOnIdle {
            assertEquals(ContextOptions(24000, false, 82), vm.contextOptions(connection.id, model.id))
            assertEquals(24000, vm.contextPreview()!!.first.contextWindow)
            assertTrue(vm.openConversation("v10-chat-b"))
            assertEquals(ContextOptions(24000, false, 82), vm.contextOptions(connection.id, model.id))
            assertEquals(listOf(Turn("user", "会话 B 的记录")), vm.history)
            assertEquals(listOf(Turn("user", "会话 A 的记录")), vm.data.sessions["v10-chat-a"])
        }
    }

    @Test fun invalidLimitKeepsTheSheetAndCorrectedValueSavesWithTheInputFocused() {
        val before = ui.runOnIdle { vm.contextRevision }
        ui.onNodeWithText("上下文 ≈", substring = true).performClick()
        val input = ui.onNodeWithTag("context-window-input")
        input.performScrollTo().performClick().performTextReplacement("200000")
        ui.onNodeWithTag("context-save").assertIsDisplayed().performClick()
        awaitErrorVisibility()
        ui.onNodeWithTag("context-error").assertIsDisplayed().assertTextContains("不能超过", substring = true)
        input.assertTextContains("200000")
        ui.runOnIdle { assertEquals(before, vm.contextRevision) }
        assertFalse(ContextPreferences(app).has(connection.id, model.id))
        input.performScrollTo().performClick().performTextReplacement("32000")
        input.assertIsFocused()
        ui.onNodeWithTag("context-error").assertDoesNotExist()
        saveAndVerifyDismissal(ContextOptions(32000, true, 82))
    }

    @Test fun unwritableStorageShowsFailureWithoutDiscardingInputOrClaimingSuccess() {
        val unavailable = AssistantViewModel::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }
        val before = ui.runOnIdle { vm.contextRevision }
        ui.onNodeWithText("上下文 ≈", substring = true).performClick()
        ui.onNodeWithTag("context-window-input").performScrollTo().performTextReplacement("36000")
        ui.runOnIdle { unavailable.setBoolean(vm, true) }
        try {
            ui.onNodeWithTag("context-save").assertIsDisplayed().performClick()
            awaitErrorVisibility()
            ui.onNodeWithTag("context-error").assertIsDisplayed().assertTextContains("未能保存", substring = true)
            ui.onNodeWithTag("context-saved").assertDoesNotExist()
            ui.onNodeWithTag("context-window-input").assertTextContains("36000")
            ui.runOnIdle { assertEquals(before, vm.contextRevision) }
            assertFalse(ContextPreferences(app).has(connection.id, model.id))
        } finally {
            ui.runOnIdle { unavailable.setBoolean(vm, false) }
        }
        saveAndVerifyDismissal(ContextOptions(36000, true, 82))
    }

    @Test fun followUpstreamClearsOnlyTheManualWindowAndReadsBackOtherOptions() {
        val previous = ContextOptions(24_000, false, 71)
        ui.runOnIdle { vm.saveContextOptions(connection.id, model.id, previous) }
        ui.onNodeWithText("上下文 ≈", substring = true).performClick()
        ui.onNodeWithTag("context-window-input").performScrollTo().assertTextContains("24000")
        ui.onNodeWithTag("context-follow-upstream").performScrollTo().performClick()
        ui.onNodeWithTag("context-budget-preview").performScrollTo().assertTextContains("预算 128000", substring = true)
        ui.onNodeWithTag("context-auto-compress").assertIsOff()
        saveAndVerifyDismissal(previous.copy(manualContextWindow = null))
        ui.runOnIdle { assertEquals(model.contextWindow, vm.contextPreview()!!.first.contextWindow) }
    }

    @Test fun clearedAndInheritedPreferencesDoNotResurrectConversationCopiesOnReload() {
        val preferences = ContextPreferences(app)
        assertTrue(preferences.shouldMigrate(connection.id, model.id, connection.platformId))
        preferences.set(connection.id, model.id, ContextOptions(12_000, false, 55))
        preferences.clear(connection.id, model.id)
        val reloaded = ContextPreferences(app)
        assertFalse(reloaded.has(connection.id, model.id))
        assertFalse(reloaded.shouldMigrate(connection.id, model.id, connection.platformId))
        assertEquals(ContextOptions(), reloaded.get(connection.id, model.id, connection.platformId))
        assertTrue(reloaded.shouldMigrate(connection.id, alternate.id, connection.platformId))
        val providerOptions = ContextOptions(96_000, true, 79)
        reloaded.set("provider:${connection.platformId}", "", providerOptions)
        assertFalse(reloaded.shouldMigrate(connection.id, alternate.id, connection.platformId))
        assertEquals(providerOptions, ContextPreferences(app).get(connection.id, model.id, connection.platformId))
        val defaults = ContextOptions(16_000, false, 63)
        reloaded.set(connection.id, "", defaults)
        assertFalse(reloaded.shouldMigrate(connection.id, alternate.id, null))
        assertEquals(defaults, ContextPreferences(app).get(connection.id, model.id, connection.platformId))
        assertEquals(providerOptions, ContextPreferences(app).get(secondConnection.id, model.id, connection.platformId))
    }

    @Test fun providerConnectionAndModelInheritanceHaveDeterministicPrecedence() {
        ui.runOnIdle {
            vm.saveContextOptions(connection.id, model.id, ContextOptions(48000, true, 75), "provider")
            assertEquals(48000, vm.contextOptions(secondConnection.id, model.id).manualContextWindow)
            vm.saveContextOptions(connection.id, model.id, ContextOptions(32000, false, 80), "connection")
            assertEquals(ContextOptions(32000, false, 80), vm.contextOptions(connection.id, alternate.id))
            assertEquals(ContextOptions(48000, true, 75), vm.contextOptions(secondConnection.id, alternate.id))
            vm.saveContextOptions(connection.id, model.id, ContextOptions(16000, true, 65))
            assertEquals(ContextOptions(16000, true, 65), vm.contextOptions(connection.id, model.id))
            assertEquals(ContextOptions(32000, false, 80), vm.contextOptions(connection.id, alternate.id))
            vm.inheritContextOptions(connection.id, model.id)
            assertEquals(ContextOptions(32000, false, 80), vm.contextOptions(connection.id, model.id))
        }
    }

    @Test fun draftAndRealFixtureAttachmentRefreshFooterPreviewWithoutSending() {
        val initialLabel = awaitContextLabel()
        var initial = 0
        ui.runOnIdle { initial = vm.contextPreview()!!.second }
        ui.onNode(hasSetTextAction()).performTextInput("预算预览".repeat(200))
        ui.runOnIdle { assertTrue(vm.contextPreview()!!.second > initial) }
        val draftLabel = awaitContextLabel()
        assertNotEquals(initialLabel, draftLabel)
        var withDraft = 0
        ui.runOnIdle {
            withDraft = vm.contextPreview()!!.second
            vm.addAttachments(vm.inputTarget(), listOf(Uri.parse("content://cn.pocket.assistant.test.attachment-fixtures/sample.png")))
        }
        ui.waitUntil(15000) { !vm.importingAttachments }
        ui.runOnIdle {
            assertEquals(1, vm.pendingAttachments.size)
            assertTrue(vm.contextPreview()!!.second >= withDraft + 8192)
            assertFalse(vm.busy)
        }
        assertNotEquals(draftLabel, awaitContextLabel())
        ui.runOnIdle {
            vm.removeAttachment(vm.pendingAttachments.single())
            assertTrue(vm.pendingAttachments.isEmpty())
            assertEquals(withDraft, vm.contextPreview()!!.second)
        }
        assertEquals(draftLabel, awaitContextLabel())
    }

    @Test fun identicalHistoryUsesEachConversationsOwnContextStart() {
        // Old transient image frames are not replayed across a model transition.
        val turns = listOf(Turn("user", "", imageDataUrl = "data:image/png;base64,AA=="),
            Turn("assistant", "收到"), Turn("user", "新问题"))
        ui.runOnIdle {
            setState(vm.data.copy(
                sessions = mapOf("v10-chat-a" to turns, "v10-chat-b" to turns),
                conversationContextStarts = mapOf("v10-chat-b" to 2)
            ))
        }
        val full = awaitContextLabel()
        ui.runOnIdle { assertTrue(vm.openConversation("v10-chat-b")) }
        assertNotEquals(full, awaitContextLabel())
        ui.runOnIdle { assertTrue(vm.openConversation("v10-chat-a")) }
        assertEquals(full, awaitContextLabel())
    }

    @Test fun changingSharedSettingsDoesNotMoveConversationSummaryToAnotherChat() {
        val history = listOf(Turn("user", "A 的专属目标")) + (1..20).flatMap { i ->
            listOf(Turn("assistant", "A 专属内容 $i " + "a".repeat(700)), Turn("user", "继续 A $i"))
        }
        val compactor = ContextCompactor()
        val budget = ContextBudget.resolve(connection.copy(maxOutputTokens = 512), model, ContextOptions(8192, true, 65))
        assertNull(compactor.deterministicWindow(history, "继续 A", budget).blockedReason)
        val snapshot = requireNotNull(compactor.snapshot("v10-chat-a"))
        ui.runOnIdle {
            setState(vm.data.copy(sessions = vm.data.sessions + ("v10-chat-a" to history), conversationSummaries = mapOf("v10-chat-a" to snapshot)))
            vm.saveContextOptions(connection.id, model.id, ContextOptions(24000, true))
            assertTrue(vm.openConversation("v10-chat-b"))
            assertEquals(snapshot, vm.data.conversationSummaries["v10-chat-a"])
            assertNull(vm.data.conversationSummaries["v10-chat-b"])
            assertEquals(listOf(Turn("user", "会话 B 的记录")), vm.history)
            assertFalse(vm.contextPreview()!!.second <= 0)
        }
    }

    @Test fun restoredSummaryShowsOnlyItsVerifiedOriginalsWithLongTextOnDemand() {
        val history = listOf(Turn("user", "第一条公开消息"), Turn("assistant", "x".repeat(6_400) + "可以核对的结尾"),
            Turn("user", "边界外的新消息"))
        val compactor = ContextCompactor()
        val budget = ContextBudget.resolve(connection, model, ContextOptions(8_192))
        compactor.deterministicWindow(history, "边界外的新消息", budget).requireReady()
        val snapshot = requireNotNull(compactor.snapshot("v10-chat-a"))
        val restored = ui.runOnIdle {
            val stored = vm.data.copy(sessions = vm.data.sessions + ("v10-chat-a" to history),
                conversationSummaries = mapOf("v10-chat-a" to snapshot))
            StateJson.decode(StateJson.encode(stored))
        }
        val verified = requireNotNull(verifiedCompressedHistory(restored)) { "读回后无法核对本对话的摘要前缀" }
        assertEquals(listOf(0, 1), verified.originals.map { it.sourceIndex })
        ui.runOnIdle { setState(restored) }
        ui.onNodeWithText("上下文 ≈", substring = true).performClick()
        // The last action sits at the edge of a scrolling modal sheet. Invoke its actual
        // accessibility click after it is visible, independently of the sheet's animated offset.
        ui.onNodeWithTag("context-history-open").performScrollTo().assertIsDisplayed().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick) { click -> assertTrue(click()) }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("context-history-close").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) {
            ui.onAllNodes(hasTestTag("context-history-boundary") or hasTestTag("context-history-invalid"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("context-history-invalid").assertDoesNotExist()
        ui.onNodeWithTag("context-history-boundary").assertTextContains("前 2 条请求记录", substring = true)
        ui.onNodeWithTag("context-history-original-0").assertTextContains("第一条公开消息")
        ui.onNodeWithTag("context-history-original-2").assertDoesNotExist()
        ui.onNodeWithTag("context-history-list").performScrollToIndex(1)
        ui.onNodeWithTag("context-history-expand-1").performScrollTo().assertIsDisplayed().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("context-history-reading").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("context-history-reading").performScrollToIndex(4)
        ui.onNode(hasAnyAncestor(hasTestTag("context-history-reading")) and
            hasText("可以核对的结尾", substring = true)).assertExists()
        ui.onNodeWithTag("context-history-close").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("context-history-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("context-history-close").performClick()
        ui.onNodeWithTag("context-history-boundary").assertDoesNotExist()
        ui.runOnIdle { assertEquals(history, vm.history) }
    }
}
