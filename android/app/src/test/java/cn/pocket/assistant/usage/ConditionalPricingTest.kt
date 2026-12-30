package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class ConditionalPricingTest {
    private val connection = Connection("relay", "custom", "站点", "https://example.test", "key", Protocol.RESPONSES)
    private fun row() = JSONObject().put("input_cost_per_token", "0.000002").put("output_cost_per_token", "0.000010")
        .put("cache_read_input_token_cost", "0.0000002").put("cache_creation_input_token_cost", "0.0000025")
    private fun rule(row: JSONObject) = PricingCatalogParser.parse(JSONObject().put("model", row).toString(), connection, setOf("model"), "test", 1000).groups.single().rules.single()
    private fun usage(input: Long = 1000, output: Long = 100, read: Long = 0, write: Long = 0) =
        ApiUsage(inputTokens = input, outputTokens = output, cacheReadTokens = read, cacheWriteTokens = write, totalTokens = input + output)
    private fun assertCost(expected: String, usage: ApiUsage, rule: PriceRule, context: PriceRequestContext = PriceRequestContext()) {
        val cost = UsageAccounting.cost(usage, rule, context)
        assertEquals(cost.note, "estimated", cost.kind)
        assertEquals(0, BigDecimal(expected).compareTo(cost.money!!.amount))
    }

    @Test fun unusedComplexFieldsDoNotDisableOrdinaryTextPricing() {
        val rule = rule(row().put("cache_creation_input_token_cost_above_1hr", "0.000004")
            .put("input_cost_per_token_above_200k_tokens", "0.000004").put("input_cost_per_token_priority", "0.000008")
            .put("search_context_cost_per_query", JSONObject().put("high", "0.01"))
            .put("input_cost_per_audio_token", "0.00001").put("input_cost_per_image_token", "0.000003"))
        assertNull(rule.estimationUnavailableReason)
        assertCost("0.003", usage(), rule)
    }

    @Test fun longContextUsesWholeRequestAboveStrictThresholdAndDoesNotDoubleChargeCache() {
        val rule = rule(row().put("input_cost_per_token_above_200k_tokens", "0.000004")
            .put("output_cost_per_token_above_200k_tokens", "0.000015").put("cache_read_input_token_cost_above_200k_tokens", "0.0000004"))
        assertCost("0.221", usage(200000, 100, 100000), rule)
        assertCost("0.441504", usage(200001, 100, 100000), rule)
    }

    @Test fun explicitLongContextMultipliersAlsoApplyToCacheWritesAndReads() {
        val rule = rule(row().put("long_context_input_token_threshold", 1000).put("long_context_input_cost_multiplier", 2)
            .put("long_context_output_cost_multiplier", "1.5"))
        assertCost("0.002665", usage(1000, 100, 200, 50), rule)
        assertCost("0.004834", usage(1001, 100, 200, 50), rule)
    }

    @Test fun cacheTtlIsChargedByActualBreakdownAndMissingTtlDoesNotGuess() {
        val rule = rule(row().put("cache_creation_input_token_cost_above_1hr", "0.000004"))
        val u = usage(1000, 100, 200, 500).copy(evidence = mapOf("usage.cache_creation.ephemeral_5m_input_tokens" to "200", "usage.cache_creation.ephemeral_1h_input_tokens" to "300"))
        assertCost("0.00334", u, rule)
        assertEquals("unknown", UsageAccounting.cost(u.copy(evidence = emptyMap()), rule).kind)
        assertCost("0.003", usage(), rule)
    }

    @Test fun responseServiceTierSelectsExactRatesWithoutTouchingDefault() {
        val rule = rule(row().put("input_cost_per_token_priority", "0.000004").put("output_cost_per_token_priority", "0.000020")
            .put("cache_read_input_token_cost_priority", "0.0000004").put("cache_creation_input_token_cost_priority", "0.000005"))
        assertCost("0.003", usage(), rule)
        assertCost("0.006", usage().copy(evidence = mapOf("response.service_tier" to "priority")), rule)
    }

    @Test fun effortMultiplierUsesFinalWireValueAndKeepsOriginalUltra() {
        val rule = rule(row().put("reasoning_effort_multipliers", JSONObject().put("ultra", "2.5")))
        assertCost("0.0075", usage(), rule, PriceRequestContext(reasoningEffort = "ultra"))
        assertCost("0.003", usage(), rule, PriceRequestContext(reasoningEffort = "high"))
        assertEquals("unknown", UsageAccounting.cost(usage(), rule).kind)
    }

    @Test fun channelIntervalsUseSub2apiOpenLowerClosedUpperBoundsAndOneGroupMultiplier() {
        val p = JSONObject().put("input_price", "0.000002").put("output_price", "0.000010").put("cache_read_price", 0).put("cache_write_price", 0)
            .put("intervals", JSONArray().put(JSONObject().put("min_tokens", 1000).put("max_tokens", 2000).put("input_multiplier", 2)))
        val json = JSONObject().put("groups", JSONArray().put(JSONObject().put("id", 1).put("name", "组").put("rate_multiplier", "0.5")
            .put("models", JSONArray().put(JSONObject().put("name", "model").put("pricing", p)))))
        val rule = PricingCatalogParser.parse(json.toString(), connection, setOf("model"), "site", 1000).groups.single().rules.single()
        assertCost("0.0015", usage(), rule)
        assertCost("0.002502", usage(1001), rule)
        assertCost("0.0045", usage(2000), rule)
        assertCost("0.002501", usage(2001), rule)
    }

    @Test fun extraImageRateOnlyBlocksRequestThatContainsImages() {
        val rule = rule(row().put("input_cost_per_image_token", "0.000004"))
        assertCost("0.003", usage(), rule)
        assertEquals("unknown", UsageAccounting.cost(usage(), rule, PriceRequestContext(hasImages = true)).kind)
    }

    @Test fun priceSnapshotAndRequestContextSurviveLedgerJson() {
        val rule = rule(row().put("input_cost_per_token_above_200k_tokens", "0.000004"))
        val copy = UsageJson.readPrice(UsageJson.price(rule))
        assertEquals(rule, copy)
        val ticket = UsageTicket("t", 1000, "p", "c", "c", "https://example.test", "model", "RESPONSES", "chat", copy,
            requestContext = PriceRequestContext("ultra", "priority", true))
        assertEquals(ticket, UsageJson.readTicket(UsageJson.ticket(ticket)))
    }

    @Test fun eachPriceComponentUsesItsOwnLargestApplicableThreshold() {
        val rule = rule(row().put("input_cost_per_token_above_200k_tokens", "0.000004")
            .put("output_cost_per_token_above_272k_tokens", "0.000015"))
        assertCost("1.2015", usage(300000), rule)
    }

    @Test fun outputReasoningSubsetIsRepricedInsteadOfAddedTwice() {
        val rule = rule(row().put("output_cost_per_reasoning_token", "0.000020"))
        assertCost("0.0034", usage().copy(reasoningTokens = 40), rule)
    }

    @Test fun omittedChargedOpenAiCacheWritesCannotBeInventedAsZero() {
        for (protocol in listOf(Protocol.RESPONSES, Protocol.CHAT_COMPLETIONS)) {
            val responses = protocol == Protocol.RESPONSES
            val inputKey = if (responses) "input_tokens" else "prompt_tokens"
            val outputKey = if (responses) "output_tokens" else "completion_tokens"
            val details = JSONObject().put("cached_tokens", 200)
            val response = JSONObject().put("model", "gpt-5.6").put("usage", JSONObject()
                .put(inputKey, 1000).put(outputKey, 100).put("total_tokens", 1100).put("${inputKey}_details", details))
            val absent = UsageParser.parse(protocol, response)
            val reference = UsageAccounting.cost(absent, rule(row()))
            assertEquals("estimated", reference.kind); assertTrue(reference.partial)
            assertTrue(reference.note.contains("不含未返回"))
            assertEquals("unknown", UsageAccounting.cost(absent, rule(row()).copy(sourceKind = "sub2api")).kind)
            assertCost("0.00264", absent, rule(row().put("cache_creation_input_token_cost", "0.000002")))
            details.put("cache_write_tokens", 0)
            assertCost("0.00264", UsageParser.parse(protocol, response), rule(row()))
            details.put("cache_write_tokens", 400)
            assertCost("0.00284", UsageParser.parse(protocol, response), rule(row()))
        }
    }

    @Test fun omittedWritesAlsoRespectLongContextAndTtlDifferentialRates() {
        val body = JSONObject().put("usage", JSONObject().put("input_tokens", 1001).put("output_tokens", 100)
            .put("input_tokens_details", JSONObject().put("cached_tokens", 0)))
        val u = UsageParser.parse(Protocol.RESPONSES, body)
        val sameBase = row().put("cache_creation_input_token_cost", "0.000002")
        assertTrue(UsageAccounting.cost(u, rule(JSONObject(sameBase.toString())
            .put("cache_creation_input_token_cost_above_1k_tokens", "0.000004"))).partial)
        assertTrue(UsageAccounting.cost(u, rule(JSONObject(sameBase.toString())
            .put("cache_creation_input_token_cost_above_12hr", "0.000005"))).partial)
    }
}
