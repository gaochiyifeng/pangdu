package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import java.net.InetAddress

class DefaultPricingCatalogTest {
    @get:Rule val folder = TemporaryFolder()
    private val connection = Connection("relay", "openai", "商家", "https://merchant.example/v1", "secret", Protocol.RESPONSES)
    private fun server() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun MockWebServer.localUrl(path: String) = url(path).newBuilder().host("127.0.0.1").build()
    private fun json(input: String = "0.000002") = """{"known-model":{"input_cost_per_token":$input,"output_cost_per_token":0.000004,"cache_read_input_token_cost":0,"cache_creation_input_token_cost":0}}"""

    @Test fun clientIsCreatedOnlyForNetworkRefreshAndReused() = runBlocking {
        server().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody(json())) }
            val file = File(folder.root, "lazy.json")
            var creations = 0
            val catalog = DefaultPricingCatalog(file, createClient = {
                creations++
                PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            }, bundledSnapshot = { ReferencePriceSnapshot(json(), 1000, null) })
            val models = setOf("known-model")
            assertNotNull(catalog.cachedRule(connection, "known-model"))
            assertNotNull(catalog.cachedCatalog(connection, models))
            assertNull(catalog.prepare(connection, emptySet()))
            assertEquals(0, creations)
            assertNotNull(catalog.prepare(connection, models))
            assertNotNull(catalog.prepare(connection, models, force = true))
            assertEquals(1, creations)
            assertEquals(2, server.requestCount)
            val reopened = DefaultPricingCatalog(file, createClient = { error("fresh disk cache must stay offline") })
            assertNotNull(reopened.prepare(connection, models))
            assertNull(reopened.state.value.warning)
        }
    }

    @Test fun automaticallyCachesExactModelsAndPreservesDirectoryProvenance() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(json()))
            val file = File(folder.root, "cache.json")
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            val catalog = DefaultPricingCatalog(file, client)
            val found = catalog.prepare(connection, setOf("known-model", "known-model-fast"))!!.groups.single().rules.single()
            assertEquals("known-model", found.modelId)
            assertEquals("sub2api_default", found.sourceKind)
            assertEquals(PricingCatalogClient.REFERENCE_URL, found.sourceUrl)
            assertEquals(BigDecimal.ONE, found.appliedMultiplier)
            assertEquals(0, BigDecimal("2").compareTo(found.inputPerMillion))
            assertNull(found.sourceUpdatedAt)
            assertNull(catalog.cachedRule(connection, "known-model-fast"))
            assertEquals(found, catalog.cachedRule(connection, "known-model"))
            catalog.prepare(connection, setOf("known-model"))
            assertEquals(1, server.requestCount)
            assertEquals(found, DefaultPricingCatalog(file, client).cachedRule(connection, "known-model"))
            assertFalse(file.readText().contains(connection.apiKey))
            val request = server.takeRequest()
            assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
        }
    }

    @Test fun manualOverrideWinsAndHistoricalSnapshotDoesNotChangeOnRefresh() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(json()))
            server.enqueue(MockResponse().setBody(json("0.000009")))
            val catalog = DefaultPricingCatalog(File(folder.root, "cache.json"), PricingCatalogClient.loopbackForTests(server.localUrl("/")))
            catalog.prepare(connection, setOf("known-model"))
            val ledger = UsageLedger(File(folder.root, "ledger.json"), defaultPricing = catalog)
            val first = ledger.begin(connection, "known-model")
            assertEquals(0, BigDecimal("2").compareTo(first.priceSnapshot!!.inputPerMillion))
            ledger.setPrice(PriceRule(connection.id, "known-model", "CNY", BigDecimal("3"), BigDecimal("6")))
            assertEquals("manual", ledger.begin(connection, "known-model").priceSnapshot!!.sourceKind)
            catalog.prepare(connection, setOf("known-model"), force = true)
            ledger.record(first, ApiUsage(inputTokens = 1000, outputTokens = 100, cacheReadTokens = 0, cacheWriteTokens = 0, totalTokens = 1100))
            assertEquals(0, BigDecimal("0.0024").compareTo(ledger.state.value.entries.single().cost.money!!.amount))
            assertEquals(0, BigDecimal("9").compareTo(catalog.cachedRule(connection, "known-model")!!.inputPerMillion))
        }
    }

    @Test fun failedRefreshRetainsLastGoodCacheAndComplexPricesStayUnknown() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody("""{"known-model":{"input_cost_per_token":0.000002,"output_cost_per_token":0.000004,"input_cost_per_token_above_200k_tokens":0.000004}}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            val catalog = DefaultPricingCatalog(File(folder.root, "cache.json"), PricingCatalogClient.loopbackForTests(server.localUrl("/")))
            val initial = catalog.prepare(connection, setOf("known-model"))!!
            val retained = catalog.prepare(connection, setOf("known-model"), force = true)!!
            assertEquals(initial.groups, retained.groups)
            assertNotNull(catalog.state.value.warning)
            val rule = catalog.cachedRule(connection, "known-model")!!
            assertNull(rule.estimationUnavailableReason)
            assertEquals("unknown", UsageAccounting.cost(ApiUsage(inputTokens = 10, outputTokens = 10, totalTokens = 20), rule).kind)
        }
    }

    @Test fun requestLookupDoesNotWaitBehindNetworkRefresh() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(json()))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val catalog = DefaultPricingCatalog(File(folder.root, "cache.json"), PricingCatalogClient.loopbackForTests(server.localUrl("/")))
            catalog.prepare(connection, setOf("known-model")); server.takeRequest()
            val refresh = launch(Dispatchers.Default) { catalog.prepare(connection, setOf("known-model"), force = true) }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            val rule = withTimeout(1000) { catalog.cachedRule(connection, "known-model") }
            assertNotNull(rule)
            refresh.cancelAndJoin()
        }
    }

    @Test fun bundledSnapshotPricesFirstRequestWithoutWaitingForNetworkAndCacheWinsLater() = runBlocking {
        val file = File(folder.root, "cold.json")
        val catalog = DefaultPricingCatalog(file, bundledSnapshot = { ReferencePriceSnapshot(json(), 1000, null) })
        val ledger = UsageLedger(File(folder.root, "cold-ledger.json"), defaultPricing = catalog)
        val ticket = ledger.begin(connection, "known-model")
        assertNotNull(ticket.priceSnapshot)
        assertTrue(catalog.state.value.bundled)
        assertEquals("sub2api_default", ticket.priceSnapshot!!.sourceKind)
        assertNull(catalog.cachedRule(connection, "unknown-alias"))
    }
}
