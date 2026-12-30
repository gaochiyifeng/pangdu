package cn.pocket.assistant

import android.app.NotificationManager
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.core.RelayClient
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.attachments.*
import okio.Buffer
import java.util.concurrent.atomic.AtomicBoolean
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.usage.*
import cn.pocket.assistant.voice.VoiceState
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Empty emulator only. Two projects, two protocols, private storage, ledger and retry path.
 * All model traffic is intercepted before DNS; actual prices come from the shipped asset. */
@RunWith(AndroidJUnit4::class)
class ChatProjectRoutingInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = (context.applicationContext as PangduApplication).assistant

    @Test fun switchVendorRetryAttachmentOnlyAndBranchWithoutMixingDraftPaymentsOrTools(): Unit = runBlocking {
        assertTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk") || Build.MODEL.contains("Emulator")))
        ui.waitUntil(15_000) { !vm.loading }
        assertTrue(vm.data.connections.isEmpty() && vm.data.sessions.values.flatten().none { it.text.isNotBlank() || it.attachments.isNotEmpty() })
        assertTrue(vm.runningTaskCount == 0 && !vm.connectionBusy && !vm.device.manualTestActive && !VoiceState.active && !vm.importingAttachments)
        assertTrue(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        val cache=File(context.cacheDir,"cny-flow-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        val source=context.assets.open("pricing/sub2api-reference-20261107.json").bufferedReader().use { it.readText() }
        val defaults=DefaultPricingCatalog(File(cache,"catalog.json"),clock={1794009600000L},bundledSnapshot={ReferencePriceSnapshot(source,1794009600000L,null)})
        // Prevent the optional network refresh in this offline fixture; bundled lookup remains real.
        DefaultPricingCatalog::class.java.getDeclaredField("attemptedAt").apply { isAccessible=true }.set(defaults,1794009600000L)
        val ledger=UsageLedger(File(cache,"ledger.json"),defaultPricing=defaults)
        val requests = CopyOnWriteArrayList<String>()
        val fail = AtomicBoolean(false)
        fun provider(id: String, vendor: String, model: String, protocol: Protocol): SavedConnection {
            val connection = Connection(id, vendor, id, "https://$id.invalid/v1", "key-fixture-$id", protocol, streaming = false)
            val info = ModelInfo(model, model, 32768, JSONObject().put("tool_use", false).toString())
            return SavedConnection(connection, listOf(info), model)
        }
        val open = provider("open-fixture", "openai", "gpt-5.3-codex", Protocol.RESPONSES)
        val claude = provider("claude-fixture", "anthropic", "claude-sonnet-4-5", Protocol.ANTHROPIC)
        val client = OkHttpClient.Builder().dns(object: Dns {
            override fun lookup(hostname:String):List<InetAddress> = throw IOException("DNS disabled")
        }).addInterceptor { chain ->
            val req = chain.request()
            val posted = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            requests += posted
            val json = JSONObject(posted)
            val num = requests.size
            val result = when (req.url.host + req.url.encodedPath) {
                "open-fixture.invalid/v1/responses" -> {
                    if (json.optString("model") != open.verifiedModel || req.header("Authorization") != "Bearer key-fixture-open-fixture")
                        throw IOException("Incorrect Responses credentials")
                    JSONObject().put("id", "response-$num").put("status", "completed")
                        .put("output", JSONArray().put(JSONObject().put("type", "message").put("role", "assistant")
                            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "OPEN-$num")))))
                }
                "claude-fixture.invalid/v1/messages" -> {
                    if (json.optString("model") != claude.verifiedModel || req.header("x-api-key") != "key-fixture-claude-fixture")
                        throw IOException("Incorrect Anthropic credentials")
                    JSONObject().put("type", "message").put("role", "assistant").put("stop_reason", "end_turn")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "CLAUDE-$num")))
                }
                else -> throw IOException("Unknown fixture")
            }
            if (fail.get()) throw IOException("deliberate offline retry")
            val usage = JSONObject().put("input_tokens", 1000).put("output_tokens", 100)
            if (req.url.host == "claude-fixture.invalid") usage.put("cache_read_input_tokens", 0).put("cache_creation_input_tokens", 0)
            result.put("model", json.getString("model")).put("usage", usage)
            Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(result.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val copies = mutableListOf<File>()
        fun textFile(marker: String): AttachmentRef {
            val bytes = marker.toByteArray()
            val ref = AttachmentRef(UUID.randomUUID().toString(), "$marker.txt", "text/plain", AttachmentKind.TEXT,
                bytes.size, AttachmentLimits.sha256(bytes)).requireValid()
            val dir = File(context.filesDir, "chat-attachments").apply { mkdirs() }
            val file = File(dir, ref.id + ".blob")
            check(file.createNewFile())
            copies += file
            file.writeBytes(bytes)
            return ref
        }
        suspend fun submit(action: () -> Unit) {
            val count = requests.size
            withContext(Dispatchers.Main) { action() }
            ui.waitUntil(30_000) { vm.runningTaskCount == 0 }
            assertEquals("request count, " + vm.message, count + 1, requests.size)
        }
        val names=listOf("attachmentDrafts","data","drafts","efforts","idleMessages","idleEvents","taskRuntimes")
        val originals=withContext(Dispatchers.Main) { names.associateWith { delegate(it).value } }
        val oldRelay=field("relay\$delegate").get(vm);val oldUsage=field("usageTracker\$delegate").get(vm);val oldLedger=field("usageLedger\$delegate").get(vm)
        val ledgerSingleton=UsageLedger::class.java.getDeclaredField("instance").apply { isAccessible=true }
        val defaultsSingleton=DefaultPricingCatalog::class.java.getDeclaredField("instance").apply { isAccessible=true }
        val oldGlobalLedger=ledgerSingleton.get(null);val oldGlobalDefaults=defaultsSingleton.get(null)
        val oldTools=vm.toolsEnabled;val oldPreferenceTools=vm.preferences.toolsEnabled;val oldSpeak=vm.preferences.speakResults
        try {
            withContext(Dispatchers.Main) {
                flushVm();field("relay\$delegate").set(vm,lazyOf(RelayClient(client,false)));field("usageTracker\$delegate").set(vm,lazyOf(UsageTrackedRequest(ledger)));field("usageLedger\$delegate").set(vm,lazyOf(ledger))
                ledgerSingleton.set(null,ledger);defaultsSingleton.set(null,defaults)
                vm.toolsEnabled=false;vm.preferences.toolsEnabled=false;vm.preferences.speakResults=false
            }
            val sent = textFile("SENT-CONTENT-甲")
            val pending = textFile("UNSENT-CONTENT-乙")
            ui.activityRule.scenario.onActivity { it.setContent { Surface {} } }
            withContext(Dispatchers.Main) {
                delegate("data").value = ProjectState.create(ProjectState.create(
                    StoredState(connections = listOf(open, claude)), "甲项目", "a"), "乙项目", "b")
                vm.select(open.connection.id, open.verifiedModel)
            }
            val b = requireNotNull(vm.data.activeConversationKey)
            submit { vm.draft = "B-隔离-448"; vm.send() }
            assertEquals("OPEN-1", vm.history.last().text)
            withContext(Dispatchers.Main) { vm.selectProjectFilter("a"); vm.newChat() }
            val a = requireNotNull(vm.data.activeConversationKey)
            assertNotEquals(a, b)
            submit { vm.draft = "A-识别-937"; vm.send() }
            assertEquals("OPEN-2", vm.history.last().text)
            assertFalse(requests.last().contains("B-隔离-448"))
            withContext(Dispatchers.Main) {
                vm.select(claude.connection.id, "missing-model")
                assertEquals(open.verifiedModel, vm.model?.id)
                vm.select(claude.connection.id, claude.verifiedModel)
                assertEquals(a, vm.data.activeConversationKey)
            }
            submit {
                delegate("attachmentDrafts").value = mapOf(vm.inputTarget() to listOf(sent))
                vm.send()
            }
            assertEquals("CLAUDE-3", vm.history.last().text)
            assertEquals(claude.verifiedModel, vm.history.last().replyModel?.id)
            assertTrue(requests.last().contains("A-识别-937") && requests.last().contains("OPEN-2"))
            assertFalse(requests.last().contains("B-隔离-448"))
            val before = vm.history.toList()
            withContext(Dispatchers.Main) {
                vm.draft = "曾经输入的内容"
                vm.draft = ""
                vm.draft = "草稿不发送-954"
                delegate("attachmentDrafts").value = mapOf(vm.inputTarget() to listOf(pending))
                vm.select(open.connection.id, open.verifiedModel)
                assertEquals(a, vm.data.activeConversationKey)
                assertTrue(vm.canRegenerate)
            }
            fail.set(true)
            submit { vm.regenerateLastReply() }
            assertEquals(before, vm.history)
            assertEquals("草稿不发送-954", vm.draft)
            assertEquals(listOf(pending), vm.pendingAttachments)
            assertNull(vm.data.taskRuns.getValue(a).last().replyIndex)
            fail.set(false)
            submit { vm.regenerateLastReply() }
            assertEquals("OPEN-5", vm.history.last().text)
            assertEquals(before.dropLast(1), vm.history.dropLast(1))
            assertEquals(3, vm.data.conversationContextStarts[a])
            assertEquals(1, vm.data.taskRuns.getValue(a).count { it.replyIndex == 3 })
            for (payload in requests.takeLast(2)) {
                assertTrue(payload.contains("SENT-CONTENT-甲"))
                assertFalse(payload.contains("UNSENT-CONTENT-乙") || payload.contains("草稿不发送-954") || payload.contains("CLAUDE-3"))
                assertFalse(JSONObject(payload).has("tools"))
            }
            val disk = withContext(Dispatchers.IO) { SecureStore(context).load() }
            assertEquals("草稿不发送-954", disk.restoredDrafts[a])
            assertEquals("OPEN-5", disk.sessions.getValue(a).last().text)
            val entries = ledger.state.value.entries
            assertEquals(1, entries.count { it.ticket.conversationId == b })
            assertEquals(4, entries.count { it.ticket.conversationId == a })
            assertEquals(setOf(open.connection.id, claude.connection.id), entries.filter { it.ticket.conversationId == a }.map { it.ticket.connectionId }.toSet())
            assertEquals(entries.joinToString { it.ticket.modelId + " " + it.cost.note }, 4, entries.count { it.cost.money != null && it.cost.money!!.amount.signum() > 0 })
            withContext(Dispatchers.Main) {
                vm.selectProjectFilter("b")
                vm.branchConversationFromTurn(1)
                assertEquals("a", ProjectState.projectFor(vm.data, vm.data.activeConversationKey)?.id)
                assertEquals(before.take(2), vm.history)
                assertTrue(vm.draft.isEmpty() && vm.pendingAttachments.isEmpty())
                assertTrue(vm.openConversation(a))
                assertEquals("草稿不发送-954", vm.draft)
                assertEquals(listOf(pending), vm.pendingAttachments)
                assertTrue(vm.openConversation(b))
                assertEquals("OPEN-1", vm.history.last().text)
                assertEquals("b", ProjectState.projectFor(vm.data, b)?.id)
            }
            // Use the same offline client, but explicitly advertise tool support. A chat-only
            // channel must not inherit the local desktop, wallet, memory or phone tools.
            val toolProvider = open.copy(models = open.models.map { it.copy(metadata = """{"tool_use":true}""") })
            withContext(Dispatchers.Main) {
                delegate("data").value = vm.data.copy(connections = listOf(toolProvider, claude))
                vm.toolsEnabled = true
                vm.draft = "LOCAL-PRIVATE-DRAFT"
            }
            suspend fun incoming(platform: String, control: Boolean, text: String): JSONObject {
                val count = requests.size
                val result = withTimeout(30_000) { vm.handleChannelMessage(platform, "bound", "owner", text, control) }
                ui.waitUntil(30_000) { vm.runningTaskCount == 0 }
                assertEquals(result, count + 1, requests.size)
                assertEquals("OPEN-" + requests.size, result)
                val payload = requests.last()
                assertTrue(payload.contains(text))
                assertFalse(payload.contains("LOCAL-PRIVATE-DRAFT") || payload.contains("SENT-CONTENT-甲") || payload.contains("B-隔离-448"))
                assertEquals(b, vm.data.activeConversationKey)
                assertEquals("LOCAL-PRIVATE-DRAFT", vm.draft)
                return JSONObject(payload)
            }
            val feishu = incoming("feishu", false, "FEISHU-ONLY-374")
            assertEquals(0, feishu.optJSONArray("tools")?.length() ?: 0)
            val weixin = incoming("weixin", false, "WEIXIN-ONLY-208")
            assertEquals(0, weixin.optJSONArray("tools")?.length() ?: 0)
            assertFalse(weixin.toString().contains("FEISHU-ONLY-374"))
            val control = incoming("feishu", true, "CONTROL-ONLY-795")
            val tools = control.getJSONArray("tools")
            val namesInRequest = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
            assertTrue("direct tools missing: " + namesInRequest, "get_volume" in namesInRequest && "home_list_devices" in namesInRequest)
            assertFalse("Delayed actions can outlive channel permission", "home_schedule_scene" in namesInRequest)
            assertTrue(namesInRequest.all { name -> name in setOf("get_device_info", "get_volume", "set_volume", "get_flashlight", "set_flashlight")
                || name.startsWith("home_") || name.startsWith("ir_") })
            assertFalse(control.toString().contains("FEISHU-ONLY-374"))
            val afterRevoke = incoming("feishu", false, "REVOKED-ONLY-638")
            assertEquals(0, afterRevoke.optJSONArray("tools")?.length() ?: 0)
            assertFalse(afterRevoke.toString().contains("CONTROL-ONLY-795"))
            assertTrue(afterRevoke.toString().contains("FEISHU-ONLY-374"))
            ui.activityRule.scenario.onActivity { activity -> activity.setContent {
                PocketTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.systemBarsPadding(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        ChatAttachmentSummary(listOf(sent))
                    }
                } }
            } }
            ui.onNodeWithText(sent.name).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("SENT-CONTENT-甲").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("关闭").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("关闭").fetchSemanticsNodes().isEmpty() }
            copies.first().writeText("TAMPERED")
            ui.onNodeWithText(sent.name).performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("本地文件缺失或校验失败，请重新添加附件。").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("TAMPERED").assertDoesNotExist()
        } finally {
            withContext(NonCancellable) {
                ui.activityRule.scenario.onActivity { it.setContent { Surface {} } }
                val jobs=withContext(Dispatchers.Main) { val jobs=vm.runningTasks.mapNotNull { it.job };vm.stopAll();jobs }
                withTimeout(15_000) { jobs.forEach { it.join() };while(vm.connectionBusy)delay(25) }
                withContext(Dispatchers.Main) {
                    flushVm();originals.forEach { (name,value) -> delegate(name).value=value }
                    vm.toolsEnabled=oldTools;vm.preferences.toolsEnabled=oldPreferenceTools;vm.preferences.speakResults=oldSpeak
                    field("relay\$delegate").set(vm,oldRelay);field("usageTracker\$delegate").set(vm,oldUsage);field("usageLedger\$delegate").set(vm,oldLedger)
                    ledgerSingleton.set(null,oldGlobalLedger);defaultsSingleton.set(null,oldGlobalDefaults)
                    @Suppress("UNCHECKED_CAST")
                    (field("conversationContexts").get(vm) as MutableMap<String,*>).keys.retainAll(vm.data.sessions.keys)
                    flushVm()
                }
                copies.forEach { it.delete() }
                client.dispatcher.executorService.shutdownNow();client.connectionPool.evictAll()
                check(cache.canonicalFile.parentFile==context.cacheDir.canonicalFile);check(cache.deleteRecursively())
            }
        }
    }
    private fun field(name:String)=AssistantViewModel::class.java.getDeclaredField(name).apply { isAccessible=true }
    @Suppress("UNCHECKED_CAST") private fun delegate(name:String)=field("${name}\$delegate").get(vm) as MutableState<Any?>
    private suspend fun flushVm():Unit=suspendCancellableCoroutine { continuation ->
        try { val method=AssistantViewModel::class.java.getDeclaredMethod("flushState",Continuation::class.java).apply { isAccessible=true }
            if(method.invoke(vm,continuation)!==COROUTINE_SUSPENDED && continuation.isActive)continuation.resume(Unit)
        } catch(e:InvocationTargetException) { if(continuation.isActive)continuation.resumeWithException(e.targetException) }
        catch(e:Exception) { if(continuation.isActive)continuation.resumeWithException(e) }
    }
}
