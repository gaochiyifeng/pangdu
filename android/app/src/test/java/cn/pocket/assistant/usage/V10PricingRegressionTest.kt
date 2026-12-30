package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigDecimal
import java.net.InetAddress

/** Production snapshot + real protocol payloads, not hand-created ApiUsage placeholders. */
class V10PricingRegressionTest {
    @get:Rule val folder = TemporaryFolder()
    private val connection = Connection("relay-v10","custom","Synthetic merchant","https://merchant.invalid/v1","synthetic-key",Protocol.RESPONSES)
    private val snapshot by lazy { listOf(File("src/main/assets/pricing/sub2api-reference-20261107.json"),File("app/src/main/assets/pricing/sub2api-reference-20261107.json"))
        .first { it.isFile }.readText() }
    private fun defaults(name: String = "cache.json") = DefaultPricingCatalog(File(folder.root,name),bundledSnapshot = { ReferencePriceSnapshot(snapshot,1794009600000L,null) })
    private fun rule(model: String) = PricingCatalogParser.parse(snapshot,connection,setOf(model),"bundled regression",1794009600000L).groups.single().rules.single().copy(sourceKind="sub2api_default")
    private fun usage(model: String, protocol: Protocol = Protocol.RESPONSES, cached: Long? = 800, write: Long? = null): ApiUsage {
        val response = protocol == Protocol.RESPONSES
        val input = if(response)"input_tokens" else "prompt_tokens"
        val output = if(response)"output_tokens" else "completion_tokens"
        val u = JSONObject().put(input,1000).put(output,100).put("total_tokens",1100)
        if(cached != null || write != null) u.put("${input}_details",JSONObject().apply { cached?.let { put("cached_tokens",it) };write?.let { put("cache_write_tokens",it) } })
        u.put("${output}_details",JSONObject().put("reasoning_tokens",60))
        return UsageParser.parse(protocol,JSONObject().put("model",model).put("service_tier","default").put("usage",u))
    }
    private fun amount(expected: String, actual: CostAssessment) { assertNotNull(actual.note,actual.money); assertEquals(actual.note,0,BigDecimal(expected).compareTo(actual.money!!.amount)) }

    @Test fun bundledCodexAndGptUseRealResponsesAndChatUsageWithoutRecountingReasoning() {
        amount("0.00189",UsageAccounting.cost(usage("gpt-5.3-codex"),rule("gpt-5.3-codex")))
        for(protocol in listOf(Protocol.RESPONSES,Protocol.CHAT_COMPLETIONS)) {
            val u = usage("gpt-5.4",protocol)
            assertEquals(1100L,u.totalTokens); assertEquals(60L,u.reasoningTokens)
            amount("0.0022",UsageAccounting.cost(u,rule("gpt-5.4")))
        }
        for (pro in listOf("gpt-5.2-pro","gpt-5.4-pro")) {
            val cost=UsageAccounting.cost(usage(pro,cached=0,write=0),rule(pro))
            assertNotNull(cost.note,cost.money);assertFalse(cost.partial)
        }
        val image = """{"image":{"mode":"image_generation","input_cost_per_token":0.1,"output_cost_per_token":0.2}}"""
        assertTrue(PricingCatalogParser.parse(image,connection,setOf("image"),"test").groups.isEmpty())
    }

    @Test fun deepSeekHitMissAndBothWireFormsChargeOrdinaryInputAndNoSeparateWrites() {
        fun parse(hit: Int, miss: Int, detailed: Boolean) = UsageParser.parse(Protocol.CHAT_COMPLETIONS,
            JSONObject().put("model","deepseek-v4-flash").put("usage",JSONObject().put("prompt_tokens",1000).put("completion_tokens",100).put("total_tokens",1100)
                .put("prompt_cache_hit_tokens",hit).put("prompt_cache_miss_tokens",miss).apply { if(detailed)put("prompt_tokens_details",JSONObject().put("cached_tokens",hit)) }))
        val price = rule("deepseek-v4-flash")
        val noHit = UsageAccounting.cost(parse(0,1000,true),price)
        amount("0.00042",noHit); assertFalse(noHit.partial)
        val hit = parse(800,200,false)
        assertEquals(800L,hit.cacheReadTokens); assertEquals(200L,hit.uncachedInputTokens);assertEquals(1100L,hit.totalTokens)
        amount("0.0001848",UsageAccounting.cost(hit,price))
        val fx = ReferenceExchangeRate(BigDecimal("7"),"test","test","test")
        assertEquals(0,BigDecimal("0.0012936").compareTo(fx.convert(requireNotNull(UsageAccounting.cost(hit,price).money))!!.amount))
    }

    @Test fun conflictingNativeCacheCountsNeverBecomePartialOrFree() {
        val u = UsageParser.parse(Protocol.CHAT_COMPLETIONS,JSONObject("""{"model":"deepseek-v4-flash","usage":{"prompt_tokens":1000,"completion_tokens":100,"total_tokens":1100,"prompt_cache_hit_tokens":800,"prompt_cache_miss_tokens":200,"prompt_tokens_details":{"cached_tokens":900}}}"""))
        val result = UsageAccounting.cost(u,rule("deepseek-v4-flash"))
        assertNull(result.money);assertFalse(result.partial);assertTrue(result.note.contains("冲突"))
    }

    @Test fun missingOpenAiFieldsAreExplicitReferenceAssumptionsButPresentZerosAreComplete() {
        val gpt = UsageAccounting.cost(usage("gpt-5.4",cached=null),rule("gpt-5.4"))
        assertTrue(gpt.partial);amount("0.004",gpt)
        val absent = UsageAccounting.cost(usage("gpt-5.6-sol"),rule("gpt-5.6-sol"))
        assertTrue(absent.partial);assertTrue(absent.note.contains("不含未返回"));amount("0.0044",absent)
        val zero = UsageAccounting.cost(usage("gpt-5.6-sol",write=0),rule("gpt-5.6-sol"))
        assertFalse(zero.partial);amount("0.0044",zero)
        val missingMerchant = UsageAccounting.cost(usage("gpt-5.6-sol"),rule("gpt-5.6-sol").copy(sourceKind="sub2api"))
        assertNull(missingMerchant.money)
    }

    @Test fun anthropicCacheCreationAndTtlStillRequireActualBreakdown() {
        val price = rule("claude-sonnet-4-5")
        val body = JSONObject("""{"model":"claude-sonnet-4-5","usage":{"input_tokens":100,"cache_read_input_tokens":800,"cache_creation_input_tokens":100,"cache_creation":{"ephemeral_5m_input_tokens":100,"ephemeral_1h_input_tokens":0},"output_tokens":100}}""")
        amount("0.002415",UsageAccounting.cost(UsageParser.parse(Protocol.ANTHROPIC,body),price))
        body.getJSONObject("usage").remove("cache_creation")
        assertNull(UsageAccounting.cost(UsageParser.parse(Protocol.ANTHROPIC,body),price).money)
    }

    @Test fun caseMappingIsRecordedAndV41IsNeverGuessed() = runBlocking {
        val catalog = defaults()
        val matched = catalog.cachedRule(connection,"DeepSeek-V4-Flash")!!
        assertEquals("DeepSeek-V4-Flash",matched.modelId);assertEquals("deepseek-v4-flash",matched.billingModelId)
        assertTrue(matched.modelMappingSource!!.contains("大小写"))
        assertNull(catalog.cachedRule(connection,"DeepSeek-V4.1-Flash"))
        assertNull(catalog.cachedRule(connection,"gpt-6"))
    }

    @Test fun explicitlySuppliedAliasRemainsCredentialScopedAndCarriesItsVersion() {
        val root=JSONObject(snapshot)
        root.put("model_aliases",JSONObject().put("merchant-flash",JSONObject().put("billing_model_id","deepseek-v4-flash")
            .put("source","merchant exported mapping").put("version","fixture-v1")))
        val mapped=PricingCatalogParser.parse(root.toString(),connection,setOf("merchant-flash"),"merchant.json").groups.single().rules.single()
        assertEquals("merchant-flash",mapped.modelId);assertEquals("deepseek-v4-flash",mapped.billingModelId)
        assertEquals(PriceScope.forConnection(connection),mapped.connectionScope)
        assertTrue(mapped.modelMappingSource!!.contains("fixture-v1"))
        assertNotEquals(mapped.connectionScope,PriceScope.forConnection(connection.copy(apiKey="different-account")))
        assertEquals(mapped,UsageJson.readPrice(UsageJson.price(mapped)))
    }

    @Test fun partialDiskCatalogFallsBackPerModelAndUnavailableMerchantRuleKeepsBothSources() = runBlocking {
        val cache = File(folder.root,"partial.json")
        cache.writeText(JSONObject().put("version",1).put("source",PricingCatalogClient.REFERENCE_URL).put("fetched_at",1794096000000L)
            .put("source_updated_at",JSONObject.NULL).put("catalog","""{"other":{"mode":"chat","input_cost_per_token":0.1,"output_cost_per_token":0.2}}""").toString())
        val catalog = defaults("partial.json")
        assertNotNull(catalog.cachedRule(connection,"gpt-5.4"))
        val ledger = UsageLedger(File(folder.root,"ledger.json"),defaultPricing=catalog)
        val bad = rule("gpt-5.4").copy(sourceKind="sub2api",estimationUnavailableReason="分组倍率缺失",connectionScope=PriceScope.forConnection(connection))
        assertTrue(ledger.setPrice(bad))
        val ticket = ledger.begin(connection,"gpt-5.4",conversationId="chat-a",taskId="task-a")
        assertEquals(bad,ticket.priceSnapshot);assertNotNull(ticket.referencePriceSnapshot)
        assertTrue(ledger.record(ticket,usage("gpt-5.4")))
        val entry=ledger.state.value.entries.single()
        amount("0.0022",entry.cost);assertTrue(entry.cost.note.contains("分组倍率缺失"))
        assertEquals("chat-a",entry.ticket.conversationId);assertEquals("task-a",entry.ticket.taskId)
    }

    @Test fun historicalReestimateIsSeparateAuditableIdempotentAndSurvivesArchiveAndRestart() = runBlocking {
        val path=File(folder.root,"history.json")
        val old=UsageLedger(path)
        val ticket=old.begin(connection,"gpt-5.3-codex",conversationId="chat-original",taskId="task-original")
        old.record(ticket,usage("gpt-5.3-codex"))
        val raw=path.readText()
        val upgraded=UsageLedger(path,limit=1,defaultPricing=defaults())
        upgraded.refresh()
        assertEquals(raw,path.readText())
        assertNull(upgraded.state.value.entries.single().cost.money)
        assertEquals(1,upgraded.state.value.reassessments.size)
        amount("0.00189",UsageAnalytics.dashboard(upgraded.state.value,UsageFilter(conversationId="chat-original")).entries.single().cost)
        assertEquals(0,upgraded.reestimateHistory())
        val next=upgraded.begin(connection,"gpt-5.4",conversationId="other-chat")
        upgraded.record(next,usage("gpt-5.4"))
        val projected=UsageAnalytics.dashboard(upgraded.state.value,UsageFilter(conversationId="chat-original"))
        assertEquals(1,projected.summary.requests);assertEquals(0,projected.summary.unknownCostRequests)
        assertEquals(1,upgraded.state.value.archives.single().summary.unknownCostRequests)
        val restarted=UsageLedger(path,limit=1,defaultPricing=defaults());restarted.refresh()
        assertEquals(projected.summary,UsageAnalytics.dashboard(restarted.state.value,UsageFilter(conversationId="chat-original")).summary)
    }

    @Test fun closedPublicPlazaAutomaticallyReturnsLocalReferenceWithoutCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"),0)
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"code":404,"message":"Model plaza is not enabled"}"""))
            val root=server.url("/").newBuilder().host("127.0.0.1").build()
            val c=connection.copy(baseUrl=root.resolve("v1")!!.toString())
            val catalog=defaults()
            val result=PricingCatalogClient.loopbackForTests(root).fetchUpstreamOrReference(c,setOf("gpt-5.3-codex")) { catalog.cachedCatalog(c,setOf("gpt-5.3-codex")) }
            assertEquals("sub2api_default",result.groups.single().rules.single().sourceKind)
            assertTrue(result.notes.any { it.contains("自动回退") })
            val request=server.takeRequest();assertNull(request.getHeader("Authorization"));assertNull(request.getHeader("Cookie"))
        }
    }

    @Test fun cnyDisplayKeepsTinyNonzeroAndOriginalMoneySeparate() {
        val original=Money(BigDecimal("0.00189"),"USD")
        val fx=ReferenceExchangeRate(BigDecimal("7"),"test-date","test-source","test-v1")
        assertEquals("约 ¥0.01323",CnyDisplay.money(original,true,fx))
        assertEquals("USD",original.currency);assertEquals(BigDecimal("0.00189"),original.amount)
        assertEquals("<¥0.000001",CnyDisplay.format(BigDecimal("0.0000000001")))
        assertEquals("¥0",CnyDisplay.format(BigDecimal.ZERO))
        assertTrue(CnyDisplay.exchangeDetails(original,fx).contains("test-source"))
    }
}
