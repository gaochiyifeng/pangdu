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
import org.junit.Assume.assumeTrue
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

/** Empty emulator only. Real editor, model sync, VM send, ledger, compact chat cost and price page.
 * All model traffic is intercepted before DNS; actual prices come from the shipped asset. */
@RunWith(AndroidJUnit4::class)
class PricingCnyFlowInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = (context.applicationContext as PangduApplication).assistant

    @Test fun addSyncSendAndOpenPricingShowsAutomaticCnyWithOriginalSource(): Unit = runBlocking {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk") || Build.MODEL.contains("Emulator")))
        ui.waitUntil(15_000) { !vm.loading }
        assumeTrue(vm.data.connections.isEmpty() && vm.data.sessions.values.flatten().none { it.text.isNotBlank() || it.attachments.isNotEmpty() })
        assumeTrue(vm.runningTaskCount == 0 && !vm.connectionBusy && !vm.device.manualTestActive && !VoiceState.active && !vm.importingAttachments)
        assertTrue(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        val cache=File(context.cacheDir,"cny-flow-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        val source=context.assets.open("pricing/sub2api-reference-20261107.json").bufferedReader().use { it.readText() }
        val defaults=DefaultPricingCatalog(File(cache,"catalog.json"),clock={1794009600000L},bundledSnapshot={ReferencePriceSnapshot(source,1794009600000L,null)})
        // Prevent the optional network refresh in this offline fixture; bundled lookup remains real.
        DefaultPricingCatalog::class.java.getDeclaredField("attemptedAt").apply { isAccessible=true }.set(defaults,1794009600000L)
        val ledger=UsageLedger(File(cache,"ledger.json"),defaultPricing=defaults)
        val requests=CopyOnWriteArrayList<String>()
        val client=OkHttpClient.Builder().dns(object: Dns { override fun lookup(hostname:String):List<InetAddress> = throw IOException("No DNS allowed in pricing fixture") })
            .addInterceptor { chain ->
                val req=chain.request()
                if(req.url.host!="pricing-flow.invalid") throw IOException("Unexpected synthetic API host")
                requests+=req.url.encodedPath
                val body=when(req.url.encodedPath) {
                    "/v1/models" -> JSONObject().put("data",JSONArray().put(JSONObject().put("id","gpt-5.3-codex").put("context_window",32768).put("tool_use",false)))
                    "/v1/responses" -> JSONObject().put("id",UUID.randomUUID().toString()).put("model","gpt-5.3-codex").put("status","completed")
                        .put("output",JSONArray().put(JSONObject().put("type","message").put("role","assistant").put("content",JSONArray().put(JSONObject().put("type","output_text").put("text","计费链路已回复")))))
                        .put("usage",JSONObject().put("input_tokens",1000).put("input_tokens_details",JSONObject().put("cached_tokens",800)).put("output_tokens",100)
                            .put("output_tokens_details",JSONObject().put("reasoning_tokens",60)).put("total_tokens",1100))
                    else -> throw IOException("Unexpected synthetic API path: ${req.url.encodedPath}")
                }
                val payload = if (req.header("Accept") == "text/event-stream") {
                    val event=JSONObject().put("type","response.completed").put("response",body)
                    "event: response.completed\ndata: $event\n\n".toResponseBody("text/event-stream".toMediaType())
                } else body.toString().toResponseBody("application/json".toMediaType())
                Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Synthetic fixture")
                    .body(payload).build()
            }.build()
        val names=listOf("data","drafts","efforts","idleMessages","idleEvents","taskRuntimes")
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
            ui.activityRule.scenario.onActivity { activity -> activity.setContent { PocketTheme(dark=true) { Surface(Modifier.fillMaxSize()) {
                Box(Modifier.systemBarsPadding()) { VendorEditor(vm,manufacturers.first { it.id=="openai" }) }
            } } } }
            ui.onNodeWithText("中转站名称").performScrollTo().performTextReplacement("Synthetic billing")
            ui.onNodeWithText("API 基础地址").performScrollTo().performTextReplacement("https://pricing-flow.invalid/v1https://api.openai.com/v1")
            ui.onNodeWithText("地址中包含多个网址，请只填写一个 HTTPS 基础地址。").assertExists()
            ui.onNodeWithText("保存、获取模型并测试").assertIsNotEnabled()
            assertTrue(requests.isEmpty())
            ui.onNodeWithText("API 基础地址").performScrollTo().performTextReplacement("https://pricing-flow.invalid/v1")
            ui.onNodeWithText("API 基础地址").assert(hasText("https://pricing-flow.invalid/v1"))
            ui.onNodeWithText("API Key").performScrollTo().performTextInput("synthetic-only-key")
            // Explicitly choose the wire protocol, independent of future manufacturer defaults.
            ui.onNodeWithText("OpenAI Responses ▾").performScrollTo().assertExists()
            ui.onNodeWithText("保存、获取模型并测试").performScrollTo().performClick()
            ui.waitUntil(15_000) { !vm.connectionBusy && vm.data.connections.any { it.ready } }
            assertEquals("gpt-5.3-codex",vm.model?.id)
            ui.activityRule.scenario.onActivity { activity -> activity.setContent { PocketTheme(dark=true) { PangduApp(vm,"",0) } } }
            ui.onNode(hasSetTextAction()).performTextInput("这是一条合成计费回归消息")
            ui.onNodeWithContentDescription("发送").performClick()
            ui.waitUntil(15_000) { vm.runningTaskCount==0 && ledger.state.value.entries.size==2 }
            val key=requireNotNull(vm.data.activeConversationKey)
            val chat=ledger.state.value.entries.single { it.ticket.conversationId==key }
            assertEquals(0,BigDecimal("0.00189").compareTo(chat.cost.money!!.amount));assertFalse(chat.cost.partial)
            assertEquals("计费链路已回复",vm.history.last().text)
            val cny=CnyDisplay.money(chat.cost.money!!)
            ui.onNode(hasText(cny,substring=true)).assertExists()
            screenshot("chat-cny")
            ui.onNodeWithContentDescription("打开会话侧栏").performClick()
            ui.onNodeWithText("用量与费用").performClick()
            ui.onNodeWithText("人民币参考费用").assertExists()
            ui.onNodeWithText("价格管理").performScrollTo().performClick()
            ui.onNodeWithText("自动价格 / 来源").performScrollTo().performClick()
            ui.onNodeWithText("模型价格").assertExists()
            ui.waitUntil(10_000) {
                ui.onAllNodesWithText("当前连接精确匹配 1 个目录型号。").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("当前连接精确匹配 1 个目录型号。").performScrollTo().assertExists()
            ui.onNode(hasText("计费型号：gpt-5.3-codex",substring=true)).performScrollTo().assertExists()
            ui.onNode(hasText("原币：1.75 / 14 / 0.175 / 未提供 USD")).assertExists()
            screenshot("automatic-price-source")
            assertEquals(listOf("/v1/models","/v1/responses","/v1/responses"),requests.toList())
            assertTrue(ledger.state.value.prices.isEmpty()) // Nothing was manually entered or imported.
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
                client.dispatcher.executorService.shutdownNow();client.connectionPool.evictAll()
                check(cache.canonicalFile.parentFile==context.cacheDir.canonicalFile);check(cache.deleteRecursively())
            }
        }
    }
    private fun screenshot(name:String) {
        ui.waitForIdle();val dir=File(context.filesDir,"qa-v010-pricing").also { it.mkdirs() }
        File(dir,"$name.png").outputStream().use { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG,100,it) }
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
