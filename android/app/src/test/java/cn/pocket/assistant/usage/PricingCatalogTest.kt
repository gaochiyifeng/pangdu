package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

class PricingCatalogTest {
    private val connection = Connection("relay", "custom", "Test", "https://example.test/v1", "private-key-never-display", Protocol.RESPONSES)
    private fun parse(text: String, models: Set<String> = setOf("example-model")) = PricingCatalogParser.parse(text, connection, models, "test.json", 1000)
    private fun catalogRow() = JSONObject().put("input_cost_per_token", 0.000003).put("output_cost_per_token", 0.000015)
        .put("cache_read_input_token_cost", 0.0000003).put("cache_creation_input_token_cost", 0.00000375).put("mode", "chat")
    private fun price() = JSONObject().put("billing_mode", "token").put("input_price", 0.000003).put("output_price", 0.000015)
        .put("cache_read_price", 0.0000003).put("cache_write_price", 0.00000375).put("intervals", JSONArray())
    private fun model(p: JSONObject? = price()) = JSONObject().put("name", "example-model").put("platform", "anthropic")
        .put("pricing", p ?: JSONObject.NULL)
    private fun group(models: JSONArray = JSONArray().put(model())) = JSONObject().put("id", 1).put("name", "普通组")
        .put("rate_multiplier", 0.5).put("peak_rate_enabled", false).put("long_context_pricing_enabled", true).put("models", models)
    private fun plaza(g: JSONObject = group()) = JSONObject().put("code", 0).put("message", "success")
        .put("data", JSONObject().put("groups", JSONArray().put(g))).toString()
    private fun assertDecimal(expected: String, actual: BigDecimal?) { assertNotNull(actual); assertEquals(0, BigDecimal(expected).compareTo(actual)) }

    @Test fun liteLlmConvertsPerTokenExactlyAndBindsCredentialScope() {
        val rule = parse(JSONObject().put("example-model", catalogRow()).toString()).groups.single().rules.single()
        assertDecimal("3", rule.inputPerMillion); assertDecimal("15", rule.outputPerMillion)
        assertDecimal("0.3", rule.cacheReadPerMillion); assertDecimal("3.75", rule.cacheWritePerMillion)
        assertEquals("USD", rule.currency); assertEquals("litellm", rule.sourceKind)
        assertEquals(1000L, rule.importedAt); assertNull(rule.sourceUpdatedAt)
        assertEquals(PriceScope.forConnection(connection), rule.connectionScope)
        assertNull(rule.estimationUnavailableReason)
    }

    @Test fun zeroIsFreeButMissingInputOrOutputNeverBecomesZero() {
        val root = JSONObject().put("free", JSONObject().put("input_cost_per_token", 0).put("output_cost_per_token", 0))
            .put("missing", JSONObject().put("input_cost_per_token", 1))
            .put("null-output", JSONObject().put("input_cost_per_token", 1).put("output_cost_per_token", JSONObject.NULL))
        val result = parse(root.toString(), setOf("free", "missing", "null-output"))
        assertEquals(listOf("free"), result.groups.single().rules.map { it.modelId })
        assertDecimal("0", result.groups.single().rules.single().outputPerMillion)
        assertEquals(2, result.skipped)
    }

    @Test fun modelMatchingIsExactAndDoesNotInferAliases() {
        val root = JSONObject().put("example-model", catalogRow()).put("example-model-20260101", catalogRow()).put("example-*", catalogRow())
        val result = parse(root.toString())
        assertEquals(1, result.groups.single().rules.size); assertEquals(2, result.skipped)
    }

    @Test fun scientificNotationAndStringsPreserveDecimalUnits() {
        val row = catalogRow().put("input_cost_per_token", "1.25e-7").put("output_cost_per_token", "2E-6")
        val rule = parse(JSONObject().put("example-model", row).toString()).groups.single().rules.single()
        assertDecimal("0.125", rule.inputPerMillion); assertDecimal("2", rule.outputPerMillion)
        assertTrue(rule.outputPerMillion.scale() >= 0)
    }

    @Test fun invalidNumbersDoNotCreateRules() {
        for (bad in listOf("NaN", "Infinity", "-0.1", "1e999", "0.0000000000000000001")) {
            val root = JSONObject().put("example-model", catalogRow().put("input_cost_per_token", bad))
            assertTrue(parse(root.toString()).groups.isEmpty())
        }
    }

    @Test fun omittedCachePricesRemainUnknownInsteadOfOrdinaryPrice() {
        val row = JSONObject().put("input_cost_per_token", "3e-6").put("output_cost_per_token", "15e-6")
        val rule = parse(JSONObject().put("example-model", row).toString()).groups.single().rules.single()
        assertNull(rule.cacheReadPerMillion); assertNull(rule.cacheWritePerMillion)
        assertNull(UsageAccounting.cost(ApiUsage(inputTokens = 100, outputTokens = 10, cacheReadTokens = 10, cacheWriteTokens = 0), rule).money)
        assertNotNull(UsageAccounting.cost(ApiUsage(inputTokens = 100, outputTokens = 10, cacheReadTokens = 0, cacheWriteTokens = 0), rule).money)
    }

    @Test fun plazaUsesPersonalRateAsOverrideNotProductAndDoesNotMultiplyTwice() {
        val result = parse(plaza(group().put("user_rate_multiplier", 0.2)))
        val selected = result.groups.single()
        assertDecimal("0.2", selected.multiplier)
        assertDecimal("0.6", selected.rules.single().inputPerMillion)
        assertDecimal("3", selected.rules.single().outputPerMillion)
        assertTrue(selected.notes.any { it.contains("绑定当前 API Key") })
    }

    @Test fun explicitZeroPersonalMultiplierIsNotReplacedByGroupDefault() {
        val selected = parse(plaza(group().put("user_rate_multiplier", 0))).groups.single()
        assertDecimal("0", selected.multiplier); assertDecimal("0", selected.rules.single().inputPerMillion)
    }

    @Test fun missingSitePricingDoesNotFallBackToOfficialPricing() {
        val row = model(null).put("official_pricing", price())
        assertTrue(parse(plaza(group(JSONArray().put(row)))).groups.isEmpty())
    }

    @Test fun nonTokenModesAreSkipped() {
        assertTrue(parse(plaza(group(JSONArray().put(model(price().put("billing_mode", "per_request")))))).groups.isEmpty())
        assertTrue(parse(JSONObject().put("example-model", catalogRow().put("mode", "image_generation")).toString()).groups.isEmpty())
    }

    @Test fun duplicateModelPricesAreExcludedInsteadOfArbitrarilyChosen() {
        val rows = JSONArray().put(model()).put(model(price().put("input_price", 0.1)))
        val result = parse(plaza(group(rows)))
        assertTrue(result.groups.isEmpty()); assertEquals(2, result.skipped)
    }

    @Test fun nonFlatTiersPreserveBaseAndOnlyApplyWhenRequestCrossesThreshold() {
        val p = price().put("intervals", JSONArray().put(JSONObject().put("min_tokens", 200000).put("max_tokens", JSONObject.NULL).put("input_price", 0.000006)))
        val rule = parse(plaza(group(JSONArray().put(model(p).put("long_context_basis", "whole_request"))))).groups.single().rules.single()
        assertDecimal("1.5", rule.inputPerMillion); assertNull(rule.estimationUnavailableReason)
        assertDecimal("0.000225", UsageAccounting.cost(ApiUsage(inputTokens = 100, outputTokens = 10, cacheReadTokens = 0, cacheWriteTokens = 0), rule).money!!.amount)
    }

    @Test fun redundantFlatIntervalsDoNotDisableEstimate() {
        val p = price().put("intervals", JSONArray().put(JSONObject().put("min_tokens", 0).put("max_tokens", JSONObject.NULL)
            .put("input_price", 0.000003).put("output_price", 0.000015).put("input_multiplier", 1)))
        val rule = parse(plaza(group(JSONArray().put(model(p))))).groups.single().rules.single()
        assertNull(rule.estimationUnavailableReason)
    }

    @Test fun disabledLongContextMarkerWithFlatPricesDoesNotDisableEstimate() {
        val g = group(JSONArray().put(model().put("long_context_basis", "whole_request"))).put("long_context_pricing_enabled", false)
        assertNull(parse(plaza(g)).groups.single().rules.single().estimationUnavailableReason)
    }

    @Test fun conditionalPricesAreRetainedWhileUnimplementedTimeRulesRemainExplicit() {
        val fixtures = listOf(
            plaza(group().put("peak_rate_enabled", true)),
            plaza(group(JSONArray().put(model().put("time_pricing", JSONObject().put("periods", JSONArray()))))),
            plaza(group(JSONArray().put(model(price().put("cache_write_1h_price", 0.000006))))),
            plaza(group(JSONArray().put(model(price().put("reasoning_effort_multipliers", JSONObject().put("high", 2)))))),
            JSONObject().put("example-model", catalogRow().put("input_cost_per_token_above_200k_tokens", 0.000006)).toString(),
            JSONObject().put("example-model", catalogRow().put("input_cost_per_token_priority", 0.000006)).toString(),
            JSONObject().put("example-model", catalogRow().put("cache_storage_cost_per_token_per_hour", 0.000001)).toString(),
            JSONObject().put("example-model", catalogRow().put("input_cost_per_audio_token", 0.000003)).toString(),
            JSONObject().put("example-model", catalogRow().put("input_cost_per_image_token", 0.000001)).toString()
        )
        fixtures.forEachIndexed { index, fixture ->
            val rule = parse(fixture).groups.single().rules.single()
            if (index < 2) assertNotNull(rule.estimationUnavailableReason) else {
                assertNull(rule.estimationUnavailableReason)
                assertNotNull(rule.conditionalPricing)
            }
        }
    }

    @Test fun missingGroupMultiplierKeepsReferenceVisibleButDoesNotEstimate() {
        val g = group().apply { remove("rate_multiplier") }
        val selected = parse(plaza(g)).groups.single()
        assertNull(selected.multiplier); assertNotNull(selected.rules.single().estimationUnavailableReason)
    }

    @Test fun channelJsonSupportsExactModelsAndRejectsConflictingCards() {
        val rows = JSONArray().put(price().put("models", JSONArray().put("example-model")))
        val rule = parse(JSONObject().put("model_pricing", rows).toString()).groups.single().rules.single()
        assertDecimal("3", rule.inputPerMillion)
        assertEquals("sub2api", rule.sourceKind)
        rows.put(price().put("models", JSONArray().put("example-model")))
        assertTrue(parse(rows.toString()).groups.isEmpty())
    }

    @Test fun moreThan500ExactValidModelsRejectsTheWholeCatalog() {
        val root = JSONObject()
        val ids = (1..501).map { "model-$it" }.toSet()
        ids.forEach { root.put(it, catalogRow()) }
        expectFailure("500") { parse(root.toString(), ids) }
    }

    @Test fun otherCurrenciesAreNotRelabelledUsd() {
        val row = catalogRow().put("currency", "CNY")
        assertTrue(parse(JSONObject().put("example-model", row).toString()).groups.isEmpty())
        expectFailure("USD") { parse(JSONObject().put("currency", "CNY").put("example-model", catalogRow()).toString()) }
    }

    @Test fun credentialsAndControlsDoNotSurviveInSourceLabels() {
        val result = PricingCatalogParser.parse(plaza(group().put("name", "组\n${connection.apiKey}")), connection, setOf("example-model"), "${connection.apiKey}\tfile", 123)
        assertFalse(result.toString().contains(connection.apiKey))
        assertTrue(result.groups.single().rules.single().sourceLabel.none(Char::isISOControl))
    }

    @Test fun malformedDeepOversizeAndErrorEnvelopesFailWithoutEchoingContent() {
        expectFailure("有效 JSON") { parse("{${connection.apiKey}") }
        expectFailure("失败状态") { parse("""{"code":403,"message":"${connection.apiKey}","data":{}}""") }
        expectFailure("嵌套") { parse("[".repeat(41) + "0" + "]".repeat(41)) }
        expectFailure("8 MiB") { parse(" ".repeat(PricingCatalogParser.MAX_BYTES + 1)) }
        expectFailure("额外内容") { parse("{} {}") }
    }

    private fun expectFailure(part: String, action: () -> Unit) {
        try { action(); fail("expected failure") }
        catch (e: PricingCatalogException) { assertTrue(e.message.orEmpty(), e.message.orEmpty().contains(part)); assertFalse(e.message.orEmpty().contains(connection.apiKey)) }
    }
}
