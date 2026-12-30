package cn.pocket.assistant.home

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real packaged assets and private disposable cache; no network or infrared transmission. */
@RunWith(AndroidJUnit4::class)
class SmartIrRepositoryInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun allBundledPresetsParseOfflineAndChineseBrandsRemainSearchable(): Unit = runBlocking {
        val calls = AtomicInteger()
        val catalog = SmartIrCatalog(OkHttpClient.Builder().addInterceptor { calls.incrementAndGet(); throw IOException("offline") }.build())
        val directory = File(context.cacheDir, "ir-offline-${UUID.randomUUID()}")
        try {
            val repository = SmartIrRepository(context, catalog, directory)
            var count = 0
            for (kind in SmartIrKind.entries) {
                val entries = repository.localIndex(kind)
                assertTrue(entries.isNotEmpty())
                for (entry in entries) {
                    val preset = repository.preset(entry)
                    assertEquals(entry, preset.entry)
                    assertTrue("${kind.directory}/${entry.code} must offer a test key", IrPairingPlanner.actions(preset).isNotEmpty())
                    count++
                }
            }
            val climate = repository.localIndex(SmartIrKind.CLIMATE)
            assertTrue(IrPairingPlanner.brands(climate, "美的").isNotEmpty())
            assertTrue(IrPairingPlanner.brands(climate, "格力").isNotEmpty())
            assertTrue(count >= 30)
            assertEquals(0, calls.get())
        } finally { directory.deleteRecursively() }
    }

    @Test fun verifiedOnlineIndexAndPresetSurviveRestartAndFailedRefresh(): Unit = runBlocking {
        val calls = AtomicInteger()
        var offline = false
        val raw = JSONObject().put("manufacturer", "Cache Test").put("supportedModels", org.json.JSONArray(listOf("T-1")))
            .put("supportedController", "Broadlink").put("commandsEncoding", "Base64")
            .put("commands", JSONObject().put("off", "JgAaAB0dOx4cHhweHR4cHhw8HR0dHhweOzsdAA0FAAAAAAAAAAAAAAAAAAA=")).toString()
        val catalog = SmartIrCatalog(OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            if (offline) throw IOException("offline")
            val body = if (chain.request().url.encodedPath.endsWith(".md"))
                "#### Cache Test\n| [900001](../codes/climate/900001.json) | T-1 | Broadlink |" else raw
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        val directory = File(context.cacheDir, "ir-cache-${UUID.randomUUID()}")
        try {
            val first = SmartIrRepository(context, catalog, directory)
            val entry = first.refreshIndex(SmartIrKind.CLIMATE).single()
            val expected = first.preset(entry)
            offline = true
            val restarted = SmartIrRepository(context, catalog, directory)
            assertTrue(entry in restarted.localIndex(SmartIrKind.CLIMATE))
            assertEquals(expected, restarted.preset(entry))
            assertEquals(2, calls.get())
            try { restarted.refreshIndex(SmartIrKind.CLIMATE); fail("Offline refresh must report failure") }
            catch (_: IOException) { }
            assertTrue(entry in restarted.localIndex(SmartIrKind.CLIMATE))
            assertEquals(expected, restarted.preset(entry))
        } finally { directory.deleteRecursively() }
    }
}
