package cn.pocket.assistant

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentStore
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextCompactor
import cn.pocket.assistant.context.ContextEstimate
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.RelayClient
import cn.pocket.assistant.memory.MemoryDbHelper
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.usage.UsageLedger
import cn.pocket.assistant.voice.VoiceState
import kotlinx.coroutines.*
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Empty debug emulator only. Real VM, importer, encrypted writer and Compose history reader.
 * The application interceptor always returns a synthetic response and never calls proceed().
 */
@RunWith(AndroidJUnit4::class)
class ChatCompactionFlowInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = (context.applicationContext as PangduApplication).assistant

    private class FixtureContext(base: Context, val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "private").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(root, File(name).name)
    }

    @Test fun automaticSummaryKeepsPrivateAttachmentsAndOriginalsAfterReload(): Unit = runBlocking {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") ||
            Build.MODEL.contains("sdk") || Build.MODEL.contains("Emulator")))
        ui.waitUntil(15_000) { !vm.loading }
        assumeTrue(vm.chatAvailable && vm.data.connections.isEmpty() && vm.data.sessions.values.all { it.isEmpty() })
        assumeTrue(!vm.connectionBusy && vm.runningTaskCount == 0 && !vm.importingAttachments &&
            vm.pendingAttachments.isEmpty() && !vm.device.manualTestActive && !VoiceState.active &&
            vm.compactingConversation == null && !vm.preferences.speakResults)
        assertTrue(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())

        val id = UUID.randomUUID().toString()
        val key = "compaction-$id"
        val root = File(context.cacheDir, key).apply { check(mkdirs()) }
        val isolated = FixtureContext(context, root)
        val attachments = AttachmentStore(isolated)
        val memory = MemoryDbHelper(isolated)
        val ledger = UsageLedger(File(root, "ledger.json")) // No reference price client.
        val model = ModelInfo("compact-fixture", "合成压缩模型", contextWindow = 65_536,
            metadata = """{"supports_vision":true,"tool_use":false}""")
        val connection = Connection(id, "fixture-$id", "合成中转", "https://compaction.invalid/v1/",
            "synthetic-only-key", Protocol.RESPONSES, maxOutputTokens = 2048, streaming = false)
        val initial = StoredState(
            connections = listOf(SavedConnection(connection, listOf(model), model.id)),
            selectedConnection = id, selectedModel = model.id, activeConversationKey = key,
            sessions = mapOf(key to emptyList()),
            conversationRoutes = mapOf(key to ConversationRoute(id, model.id, false))
        )
        val requests = CopyOnWriteArrayList<JSONObject>()
        val replies = AtomicInteger()
        val dnsLookups = AtomicInteger()
        val summary = "合成摘要标记 A03，附件仅作历史资料。"
        val client = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dnsLookups.incrementAndGet()
                    throw IOException("DNS disabled in compaction fixture")
                }
            })
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.method != "POST" || req.url.host != "compaction.invalid" || req.url.encodedPath != "/v1/responses") {
                    throw IOException("Unexpected request in compaction fixture")
                }
                val buffer = Buffer()
                (req.body ?: throw IOException("Missing fixture request")).writeTo(buffer)
                val body = JSONObject(buffer.readUtf8())
                requests.add(body)
                val isSummary = body.getJSONArray("input").getJSONObject(0).optString("content").startsWith("你只负责压缩")
                val answer = if (isSummary) summary else "合成回复-" + replies.incrementAndGet()
                val message = JSONObject().put("type", "message").put("role", "assistant")
                    .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", answer)))
                val payload = JSONObject().put("id", UUID.randomUUID().toString()).put("model", model.id)
                    .put("status", "completed").put("output", JSONArray().put(message))
                    .put("usage", JSONObject().put("input_tokens", 100).put("output_tokens", 20).put("total_tokens", 120))
                Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200)
                    .message("Synthetic fixture").body(payload.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
        val states = listOf("data", "drafts", "efforts", "idleMessages", "idleEvents", "taskRuntimes",
            "attachmentDrafts", "memoryRevision")
        val original = withContext(Dispatchers.Main) { states.associateWith { state(it).value } }
        val fakes = mapOf("relay" to RelayClient(client, false), "usageLedger" to ledger,
            "usageTracker" to UsageTrackedRequest(ledger), "store" to SecureStore(isolated),
            "attachmentStore" to attachments, "memoryDb" to memory)
        val oldFields = fakes.keys.associateWith { field(it + "\$delegate").get(vm) }
        val oldTools = vm.toolsEnabled
        try {
            withContext(Dispatchers.Main) {
                flush()
                fakes.forEach { (name, value) -> field(name + "\$delegate").set(vm, lazyOf(value)) }
                vm.toolsEnabled = false
                state("data").value = initial
            }
            ui.activityRule.scenario.onActivity { activity ->
                activity.setContent { PocketTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.systemBarsPadding()) { CompressedHistoryAccess(vm) }
                    }
                } }
            }
            ui.onNodeWithTag("context-history-open").assertDoesNotExist()
            withContext(Dispatchers.Main) {
                val uris = listOf("sample.png", "notes.md").map {
                    Uri.parse("content://cn.pocket.assistant.test.attachment-fixtures/$it")
                }
                vm.addAttachments(vm.inputTarget(), uris)
            }
            ui.waitUntil(20_000) { !vm.importingAttachments }
            val refs = vm.pendingAttachments
            assertEquals(vm.message, listOf(AttachmentKind.IMAGE, AttachmentKind.TEXT), refs.map { it.kind })
            val note = attachments.text(refs.last())
            assertTrue(note.contains("测试奶茶 🧋"))
            val first = "第一条原文开头。" + "核对旧记录".repeat(255) + "原文末尾标记。"
            send(first, 1)
            assertEquals(1, requests.size)
            val imageTurn = requests.single().getJSONArray("input").getJSONObject(1).getJSONArray("content")
            assertTrue(imageTurn.getJSONObject(0).getString("text").contains(note))
            assertEquals("input_image", imageTurn.getJSONObject(1).getString("type"))
            assertTrue(imageTurn.getJSONObject(1).getString("image_url").startsWith("data:image/webp;base64,"))
            assertTrue(vm.data.conversationSummaries.isEmpty())

            // The hydrated oldest turn exceeds the optional original-goal allowance.
            // The second turn crosses the automatic threshold but fits by itself.
            val next = "新问题开始 " + "abcde ".repeat(5900) + "本轮问题结尾"
            val plan = ContextBudget.resolve(connection, model)
            val hydrated = attachments.hydrate(vm.history)
            assertTrue(ContextEstimate.turn(hydrated.first()) > plan.historyBudget / 5)
            assertTrue(ContextEstimate.turns(hydrated) + ContextEstimate.text(next) > plan.compactionThreshold)
            send(next, 2)
            assertEquals(3, requests.size)
            val digestRequest = requests[1]
            assertEquals(plan.summaryOutputTokens, digestRequest.getInt("max_output_tokens"))
            assertFalse(digestRequest.has("tools"))
            assertFalse(digestRequest.has("reasoning"))
            val digestInput = digestRequest.getJSONArray("input")
            assertEquals(2, digestInput.length())
            assertEquals("system", digestInput.getJSONObject(0).getString("role"))
            val digestText = digestInput.getJSONObject(1).getString("content")
            assertTrue(digestText.contains(first))
            assertTrue(digestText.contains(note))
            assertFalse(digestText.contains("本轮问题结尾"))
            assertFalse(digestText.contains("base64,"))
            val compressed = requests[2].getJSONArray("input")
            assertTrue(compressed.getJSONObject(1).getString("content").contains(summary))
            assertEquals(next, compressed.getJSONObject(compressed.length() - 1).getString("content"))
            assertFalse(compressed.toString().contains("input_image"))
            assertFalse(compressed.toString().contains(first))

            withContext(Dispatchers.Main) { flush() }
            val restored = withContext(Dispatchers.IO) { SecureStore(isolated).load() }
            val saved = restored.sessions.getValue(key)
            val snapshot = restored.conversationSummaries.getValue(key)
            assertEquals(vm.data.conversationSummaries.getValue(key), snapshot)
            assertEquals(summary, snapshot.summary)
            assertEquals(listOf(first, "合成回复-1", next, "合成回复-2"), saved.map { it.text })
            assertEquals(refs, saved.first().attachments)
            assertTrue(saved.all { it.attachmentText == null && it.attachmentImageDataUrls.isEmpty() })
            assertEquals(note, attachments.text(saved.first().attachments.last()))
            val reread = attachments.hydrate(saved)
            assertEquals(hydrated.first().attachmentImageDataUrls, reread.first().attachmentImageDataUrls)
            val check = ContextCompactor()
            assertTrue(check.restore(key, snapshot))
            assertTrue(check.matchesPrefix(saved))
            assertTrue(check.matchesPrefix(reread))
            withContext(Dispatchers.Main) {
                forgetSummary(key)
                state("data").value = restored
            }

            ui.onNodeWithTag("context-history-open").performClick()
            waitForTag("context-history-boundary")
            ui.onNodeWithTag("context-history-boundary").assert(hasText("前 " + snapshot.prefixCount + " 条请求记录", substring = true))
            ui.onNodeWithTag("context-history-list").performScrollToIndex(0)
            ui.onNodeWithTag("context-history-original-0").assert(hasText("第一条原文开头", substring = true))
            ui.onNodeWithTag("context-history-summary").assertDoesNotExist()
            ui.onNodeWithText("测试奶茶", substring = true).assertDoesNotExist()
            ui.onNodeWithTag("context-history-expand-0").performScrollTo().performClick()
            waitForTag("context-history-reading")
            ui.onNodeWithText("原文末尾标记", substring = true).assertExists()
            ui.onNodeWithText("测试奶茶", substring = true).assertDoesNotExist()
            ui.onNodeWithTag("context-history-close").performClick()
            waitForTag("context-history-list")
            ui.onNodeWithTag("context-history-close").performClick()
            ui.onNodeWithTag("context-history-list").assertDoesNotExist()

            // Force the next send to consume the decoded snapshot, not the live compactor.
            send("复用上次摘要并继续。", 3)
            assertEquals(4, requests.size)
            assertTrue(requests.last().getJSONArray("input").getJSONObject(1).getString("content").contains(summary))
            assertEquals(snapshot, vm.data.conversationSummaries.getValue(key))
            assertEquals(saved, vm.history.take(saved.size))
            val tickets = ledger.state.value.entries.map { it.ticket }
            assertEquals(1, tickets.count { it.purpose == "context_summary" && it.conversationId == key })
            assertEquals(3, tickets.count { it.purpose == "chat" && it.conversationId == key })
            assertEquals(0, dnsLookups.get())
        } finally {
            withContext(NonCancellable) {
                ui.activityRule.scenario.onActivity { it.setContent { Surface {} } }
                val jobs = withContext(Dispatchers.Main) {
                    val jobs = vm.runningTasks.mapNotNull { it.job }
                    vm.stopAll()
                    jobs
                }
                try {
                    withTimeout(20_000) { jobs.forEach { it.join() }; while (vm.importingAttachments) delay(25) }
                    withContext(Dispatchers.Main) { flush() }
                } finally {
                    withContext(Dispatchers.Main) {
                        forgetSummary(key)
                        original.forEach { (name, value) -> state(name).value = value }
                        vm.toolsEnabled = oldTools
                        oldFields.forEach { (name, value) -> field(name + "\$delegate").set(vm, value) }
                    }
                    client.dispatcher.executorService.shutdownNow()
                    client.connectionPool.evictAll()
                    memory.close()
                    check(root.canonicalFile.parentFile == context.cacheDir.canonicalFile && root.name == key)
                    check(root.deleteRecursively())
                }
            }
        }
    }

    private suspend fun send(text: String, expected: Int) {
        withContext(Dispatchers.Main) { vm.draft = text; vm.send() }
        ui.waitUntil(30_000) { vm.runningTaskCount == 0 }
        assertEquals(vm.message, "合成回复-$expected", vm.history.lastOrNull()?.text)
    }

    private fun waitForTag(tag: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun field(name: String) = AssistantViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun state(name: String) = field(name + "\$delegate").get(vm) as MutableState<Any?>

    @Suppress("UNCHECKED_CAST")
    private fun forgetSummary(key: String) {
        (field("conversationContexts").get(vm) as MutableMap<String, *>).remove(key)
    }

    private suspend fun flush(): Unit = suspendCancellableCoroutine { continuation ->
        try {
            val method = AssistantViewModel::class.java.getDeclaredMethod("flushState", Continuation::class.java)
                .apply { isAccessible = true }
            if (method.invoke(vm, continuation) !== COROUTINE_SUSPENDED && continuation.isActive) continuation.resume(Unit)
        } catch (e: InvocationTargetException) {
            if (continuation.isActive) continuation.resumeWithException(e.targetException)
        } catch (e: Exception) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    }
}
