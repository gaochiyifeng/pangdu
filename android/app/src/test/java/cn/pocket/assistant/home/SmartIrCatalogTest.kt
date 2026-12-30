package cn.pocket.assistant.home

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

class SmartIrCatalogTest {
    private fun packet(payload: IntArray, kind: Int = 0x26, repeat: Int = 0, padding: Int = 0): String {
        val bytes = byteArrayOf(kind.toByte(), repeat.toByte(), (payload.size and 255).toByte(), (payload.size shr 8).toByte()) + payload.map { it.toByte() }.toByteArray() + ByteArray(padding)
        return Base64.getEncoder().encodeToString(bytes)
    }
    private fun rejected(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) { } }
    private val entry = SmartIrEntry(SmartIrKind.CLIMATE, 1000, "Test", "T-1")
    private fun preset(commands: JSONObject) = JSONObject().put("manufacturer", "Test").put("supportedModels", JSONArray(listOf("T-1")))
        .put("supportedController", "Broadlink").put("commandsEncoding", "Base64").put("commands", commands).toString()

    @Test fun decodesShortAndExtendedTicksAndPreservesTheLongTailGap() {
        val data = packet(intArrayOf(10, 20, 0, 0x0d, 0x05), padding = 10)
        assertEquals(listOf(328, 656, 109455), BroadlinkIrDecoder.decode(data))
    }
    @Test fun decodesARealPublicTvPacketWithoutTreatingItsGapAsAFileMarker() {
        // SmartIR media_player/1000.json, off (MIT): the final 00 0D 05 is inside declared payload.
        val data = "JgAaAB0dOx4cHhweHR4cHhw8HR0dHhweOzsdAA0FAAAAAAAAAAAAAAAAAAA="
        val result = BroadlinkIrDecoder.decode(data)
        assertEquals(24, result.size)
        assertEquals((3333 * 32.84).toInt(), result.last())
        assertEquals((29 * 32.84).toInt(), result.first())
    }
    @Test fun rejectsRfRepeatUnknownTrailingDataAndTruncatedExtendedTicks() {
        rejected { BroadlinkIrDecoder.decode(packet(intArrayOf(10, 20), kind = 0xb2)) }
        rejected { BroadlinkIrDecoder.decode(packet(intArrayOf(10, 20), repeat = 1)) }
        rejected { BroadlinkIrDecoder.decode(packet(intArrayOf(10, 0, 1))) }
        rejected { BroadlinkIrDecoder.decode(packet(intArrayOf(10, 0, 0, 0))) }
        val bytes = Base64.getDecoder().decode(packet(intArrayOf(10, 20))) + byteArrayOf(1)
        rejected { BroadlinkIrDecoder.decode(Base64.getEncoder().encodeToString(bytes)) }
    }
    @Test fun rejectsBadBase64WrongLengthAndExcessiveTotalDuration() {
        rejected { BroadlinkIrDecoder.decode("not base64!") }
        val bytes = Base64.getDecoder().decode(packet(intArrayOf(10, 20))); bytes[2] = 8
        rejected { BroadlinkIrDecoder.decode(Base64.getEncoder().encodeToString(bytes)) }
        rejected { BroadlinkIrDecoder.decode(packet(IntArray(250) { 255 })) }
        rejected { BroadlinkIrDecoder.decode(packet(intArrayOf(10, 20), padding = 17)) }
    }
    @Test fun parsesOnlyMatchingBroadlinkIndexRowsAndSearchesChineseBrandAliases() {
        val markdown = """
            #### Gree
            | [1000](../codes/climate/1000.json) | KFR-1<br>KFR-2 | Broadlink |
            | [1001](../codes/climate/1000.json) | Wrong link | Broadlink |
            | [8000](../codes/climate/8000.json) | Another | ESPHome |
            #### Sony
            [1020](../codes/media_player/1020.json)|TV-1|Broadlink
        """.trimIndent()
        val index = SmartIrCatalog.parseIndex(SmartIrKind.CLIMATE, markdown)
        assertEquals(1, index.size)
        assertEquals("KFR-1 / KFR-2", index.single().models)
        assertEquals(index, SmartIrCatalog.search(index, "格力 KFR-2"))
        assertTrue(SmartIrCatalog.search(index, "").isEmpty())
        assertEquals(1020, SmartIrCatalog.parseIndex(SmartIrKind.MEDIA_PLAYER, markdown).single().code)
    }
    @Test fun parsesModeFanTemperatureAndRejectsCompositeSequencesWithoutLosingSingleCommands() {
        val code = packet(intArrayOf(10, 20))
        val commands = JSONObject().put("off", code).put("cool", JSONObject().put("auto", JSONObject().put("26", code)))
            .put("composite", JSONArray(listOf(code, code)))
        val parsed = SmartIrCatalog.parsePreset(entry, preset(commands))
        assertEquals(2, parsed.commands.size)
        assertTrue(parsed.commands.any { it.label == "制冷 · 自动 · 26" })
        assertEquals(1, parsed.rejected.size)
        val raw = SmartIrCatalog.profile(parsed, setOf("cool/auto/26"), "客厅空调", 38000)
        assertEquals("客厅空调 · 制冷 · 自动 · 26", raw.commands.single().name)
        assertEquals(38000, raw.commands.single().carrierHz)
        assertEquals(listOf(328, 656), raw.commands.single().pattern)
        assertTrue(raw.commands.single().id.startsWith("sir_climate_1000_"))
        assertEquals(raw, IrProfileParser.parse(raw.json().toString()))
    }
    @Test fun requiresExplicitValidSelectionFrequencyAndAtMostTwentyCommands() {
        val commands = (1..21).map { SmartIrCommand("path$it", "Test $it", listOf(100, 100)) }
        val parsed = SmartIrPreset(entry, "Test", listOf("T-1"), commands, emptyList())
        rejected { SmartIrCatalog.profile(parsed, emptySet(), "空调", 38000) }
        rejected { SmartIrCatalog.profile(parsed, commands.map { it.path }.toSet(), "空调", 38000) }
        rejected { SmartIrCatalog.profile(parsed, setOf("unknown"), "空调", 38000) }
        rejected { SmartIrCatalog.profile(parsed, setOf("path1"), "空调", 0) }
        assertEquals(20, SmartIrCatalog.profile(parsed, commands.take(20).map { it.path }.toSet(), "空调", 38000).commands.size)
    }
    @Test fun twoRoomsWithTheSameModelKeepSeparateStableCommandIds() {
        val parsed = SmartIrCatalog.parsePreset(entry, preset(JSONObject().put("off", packet(intArrayOf(10, 20)))))
        val living = SmartIrCatalog.profile(parsed, setOf("off"), "客厅空调", 38000).commands.single()
        val bedroom = SmartIrCatalog.profile(parsed, setOf("off"), "卧室空调", 38000).commands.single()
        assertNotEquals(living.id, bedroom.id)
        assertEquals(living.id, SmartIrCatalog.profile(parsed, setOf("off"), " 客厅空调 ", 38000).commands.single().id)
        assertTrue(living.id.length <= 64)
    }
    @Test fun rejectsUnsupportedControllerRatherThanGuessingEncoding() {
        val value = JSONObject(preset(JSONObject().put("off", packet(intArrayOf(10, 20))))).put("supportedController", "Xiaomi")
        rejected { SmartIrCatalog.parsePreset(entry, value.toString()) }
    }
    private fun client(server: MockWebServer): SmartIrCatalog = SmartIrCatalog(OkHttpClient.Builder().addInterceptor { chain ->
        assertEquals("raw.githubusercontent.com", chain.request().url.host)
        assertEquals("https", chain.request().url.scheme)
        assertNull(chain.request().header("Authorization"))
        chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
    }.build())
    @Test fun downloadsOnlyTheSelectedFixedSourceAndRejectsRedirects() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("#### Test\n| [1000](../codes/climate/1000.json) | T-1 | Broadlink |"))
            val catalog = client(server)
            assertEquals(1000, catalog.index(SmartIrKind.CLIMATE).single().code)
            assertEquals("/smartHomeHub/SmartIR/master/docs/CLIMATE.md", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://untrusted.invalid/code"))
            try { catalog.preset(entry); fail("redirect must fail") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("重定向")) }
            assertEquals("/smartHomeHub/SmartIR/master/codes/climate/1000.json", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
            assertEquals(2, server.requestCount)
        }
    }
    @Test fun cancellationStopsWaitingForCatalogHttpResponse() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val catalog = client(server)
            val job = launch { catalog.index(SmartIrKind.CLIMATE) }
            assertNotNull(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) })
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun oversizedCatalogAndInvalidCodeNeverBecomeRemoteControlData() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setBody("x".repeat(SmartIrCatalog.MAX_INDEX_BYTES + 1)))
            val catalog = client(server)
            try { catalog.index(SmartIrKind.CLIMATE); fail("oversized must fail") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("大小限制")) }
            try { catalog.preset(entry.copy(code = -1)); fail("bad code must fail") } catch (_: IllegalArgumentException) { }
            assertEquals(1, server.requestCount)
        }
    }
}
