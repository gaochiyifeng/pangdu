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
import cn.pocket.assistant.auth.OpenRouterAccess
import cn.pocket.assistant.auth.external.OpenRouterGrant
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

/** Empty emulator only. No actual external browser, account, key, network or bill.
 * All model traffic is intercepted before DNS; actual prices come from the shipped asset. */
@RunWith(AndroidJUnit4::class)
class OpenRouterConnectionInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vm get() = (context.applicationContext as PangduApplication).assistant

    @Test fun browserCodeIsExchangedOnceStoredAndTestedOnlyAfterChoosingAModel(): Unit = runBlocking {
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
        val calls = CopyOnWriteArrayList<String>()
        val fake = "sk-or-v1-" + "a".repeat(64)
        val client = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw IOException("No DNS")
        }).addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            calls += path
            if (req.url.host != "openrouter.ai") throw IOException("Wrong host")
            val result = when (path) {
                "/api/v1/auth/keys" -> {
                    val posted = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                    if (posted.getString("code") != "synthetic-grant-code" || posted.getString("code_challenge_method") != "S256")
                        throw IOException("Invalid exchange")
                    JSONObject().put("key", fake)
                }
                "/api/v1/models" -> {
                    if (req.header("Authorization") != "Bearer $fake") throw IOException("No key")
                    JSONObject().put("data", JSONArray().put(JSONObject().put("id", "first")).put(JSONObject().put("id", "second")))
                }
                "/api/v1/chat/completions" -> {
                    val posted = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                    if (posted.getString("model") != "second") throw IOException("Unselected model")
                    JSONObject().put("model", "second").put("choices", JSONArray().put(JSONObject().put("message",
                        JSONObject().put("role", "assistant").put("content", "OK")).put("finish_reason", "stop")))
                }
                else -> throw IOException("Wrong path")
            }
            Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(result.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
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
            val chosen = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val opened = CopyOnWriteArrayList<String>()
            ui.activityRule.scenario.onActivity { activity -> activity.setContent {
                PocketTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                    androidx.compose.foundation.layout.Column(Modifier.systemBarsPadding()) {
                        OpenRouterAccess(vm, openVendor = { v, id -> if (v == "openrouter") chosen.set(id) },
                            create = { OpenRouterGrant(client) }, launchBrowser = { opened += it })
                    }
                } }
            } }
            ui.onNodeWithTag("or-begin").performClick()
            assertTrue(opened.single().startsWith("https://openrouter.ai/auth?"))
            assertFalse(opened.single().contains("callback_url"))
            ui.onNodeWithTag("or-code").performTextInput("synthetic-grant-code")
            ui.onNodeWithTag("or-submit").performClick()
            ui.waitUntil(20_000) { chosen.get() != null }
            val id = requireNotNull(chosen.get())
            val stored = withContext(Dispatchers.IO) { SecureStore(context).load().connections.single { it.connection.id == id } }
            assertFalse(stored.ready)
            assertTrue(stored.connection.apiKey == fake)
            assertTrue(vm.data.sessions.values.all { it.isEmpty() })
            assertEquals(listOf("/api/v1/auth/keys"), calls.toList())
            val config = stored.connection.copy(streaming = false)
            withContext(Dispatchers.Main) {
                vm.saveAndSync(config.copy(baseUrl = "https://wrong.invalid"))
                assertFalse(vm.connectionBusy)
                vm.saveAndSync(config)
            }
            ui.waitUntil(20_000) { !vm.connectionBusy }
            assertEquals(listOf("/api/v1/auth/keys", "/api/v1/models"), calls.toList())
            assertFalse(vm.data.connections.single().ready)
            assertEquals(2, vm.data.connections.single().models.size)
            withContext(Dispatchers.Main) { vm.saveAndSync(config, "second") }
            ui.waitUntil(20_000) { !vm.connectionBusy }
            assertEquals("second", vm.data.connections.single().verifiedModel)
            assertEquals(1, calls.count { it.endsWith("completions") })
            assertEquals(1, ledger.state.value.entries.count { it.ticket.purpose == "api_test" })
            withContext(Dispatchers.Main) { assertTrue(vm.forgetLocalConnection(id)) }
            assertTrue(withContext(Dispatchers.IO) { SecureStore(context).load().connections.none { it.connection.id == id } })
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
    private fun field(name:String)=AssistantViewModel::class.java.getDeclaredField(name).apply { isAccessible=true }
    @Suppress("UNCHECKED_CAST") private fun delegate(name:String)=field("${name}\$delegate").get(vm) as MutableState<Any?>
    private suspend fun flushVm():Unit=suspendCancellableCoroutine { continuation ->
        try { val method=AssistantViewModel::class.java.getDeclaredMethod("flushState",Continuation::class.java).apply { isAccessible=true }
            if(method.invoke(vm,continuation)!==COROUTINE_SUSPENDED && continuation.isActive)continuation.resume(Unit)
        } catch(e:InvocationTargetException) { if(continuation.isActive)continuation.resumeWithException(e.targetException) }
        catch(e:Exception) { if(continuation.isActive)continuation.resumeWithException(e) }
    }
}
