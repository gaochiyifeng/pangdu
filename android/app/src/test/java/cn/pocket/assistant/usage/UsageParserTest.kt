package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Protocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UsageParserTest {
    private fun parse(protocol:Protocol,json:String)=UsageParser.parse(protocol,JSONObject(json))
    @Test fun openaiSubsetsAreNotAddedToTotalsAgain() {
        val u=parse(Protocol.RESPONSES,"""{"id":"resp_test","usage":{"input_tokens":12000,"input_tokens_details":{"cached_tokens":4000,"cache_write_tokens":7000,"cache_write_tokens_details":{"ttl_30m_tokens":3000,"ttl_12h_tokens":4000}},"output_tokens":100,"output_tokens_details":{"reasoning_tokens":80},"total_tokens":12100}}""")
        assertEquals(12000L,u.inputTokens);assertEquals(100L,u.outputTokens);assertEquals(12100L,u.totalTokens)
        assertEquals(1000L,u.uncachedInputTokens);assertEquals(7000L,u.cacheWriteTokens);assertEquals(80L,u.reasoningTokens)
        assertEquals("3000",u.evidence["usage.input_tokens_details.cache_write_tokens_details.ttl_30m_tokens"])
    }
    @Test fun chatUsageSharesSubsetSemantics() {
        val u=parse(Protocol.CHAT_COMPLETIONS,"""{"usage":{"prompt_tokens":100,"completion_tokens":50,"total_tokens":150,"prompt_tokens_details":{"cached_tokens":60},"completion_tokens_details":{"reasoning_tokens":30}}}""")
        assertEquals(150L,u.totalTokens);assertEquals(60L,u.cacheReadTokens);assertEquals(0L,u.cacheWriteTokens)
    }
    @Test fun chatOptionalCacheDefaultsAndMalformedExplicitFieldsRemainDistinct() {
        val absent=parse(Protocol.CHAT_COMPLETIONS,"""{"usage":{"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}}""")
        assertEquals(0L,absent.cacheReadTokens);assertEquals(0L,absent.cacheWriteTokens)
        val malformed=parse(Protocol.CHAT_COMPLETIONS,"""{"usage":{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":null,"cache_write_tokens":-1}}}""")
        assertNull(malformed.cacheReadTokens);assertNull(malformed.cacheWriteTokens)
        val responses=parse(Protocol.RESPONSES,"""{"usage":{"input_tokens":100,"output_tokens":10}}""")
        assertNull(responses.cacheReadTokens)
    }
    @Test fun anthropicAddsSeparateCacheInputButNotThinkingTwice() {
        val u=parse(Protocol.ANTHROPIC,"""{"usage":{"input_tokens":10,"cache_read_input_tokens":100,"cache_creation_input_tokens":20,"output_tokens":50,"output_tokens_details":{"thinking_tokens":30}}}""")
        assertEquals(130L,u.inputTokens);assertEquals(180L,u.totalTokens);assertEquals(10L,u.uncachedInputTokens);assertEquals(30L,u.reasoningTokens)
    }
    @Test fun anthropicMissingCacheFieldsDoesNotInventZero() {
        val u=parse(Protocol.ANTHROPIC,"""{"usage":{"input_tokens":10,"output_tokens":5}}""")
        assertNull(u.inputTokens);assertNull(u.cacheReadTokens);assertNull(u.totalTokens);assertEquals(10L,u.uncachedInputTokens)
    }
    @Test fun geminiCacheIsSubsetAndThoughtsAreAddedOnce() {
        val u=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":60,"candidatesTokenCount":20,"thoughtsTokenCount":30,"totalTokenCount":150}}""")
        assertEquals(100L,u.inputTokens);assertEquals(50L,u.outputTokens);assertEquals(150L,u.totalTokens);assertEquals(40L,u.uncachedInputTokens)
    }
    @Test fun geminiToolPromptOnlyAddsWhenReportedTotalProvesSeparateCount() {
        val inclusive=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"toolUsePromptTokenCount":7,"candidatesTokenCount":20,"thoughtsTokenCount":30,"totalTokenCount":150}}""")
        val separate=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"toolUsePromptTokenCount":7,"candidatesTokenCount":20,"thoughtsTokenCount":30,"totalTokenCount":157}}""")
        assertEquals(100L,inclusive.inputTokens);assertEquals(107L,separate.inputTokens)
        assertEquals(7L,inclusive.toolInputTokens);assertEquals(157L,separate.totalTokens)
    }
    @Test fun geminiMissingThoughtsRemainUnknownUnlessSumProvesZero() {
        val ambiguous=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":20,"totalTokenCount":150}}""")
        assertNull(ambiguous.outputTokens);assertNull(ambiguous.reasoningTokens);assertEquals(150L,ambiguous.totalTokens)
        val zero=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":20,"totalTokenCount":120}}""")
        assertEquals(20L,zero.outputTokens);assertEquals(0L,zero.reasoningTokens);assertTrue(zero.evidence.keys.any{it.startsWith("derived.")})
    }
    @Test fun geminiToolPromptWithoutReportedTotalCannotInventBillableInput() {
        val u=parse(Protocol.GEMINI,"""{"usageMetadata":{"promptTokenCount":100,"toolUsePromptTokenCount":7,"candidatesTokenCount":20,"thoughtsTokenCount":30}}""")
        assertNull(u.inputTokens);assertNull(u.totalTokens);assertEquals(50L,u.outputTokens);assertEquals(7L,u.toolInputTokens)
        val price=PriceRule("relay",currency="USD",inputPerMillion=java.math.BigDecimal.ONE,outputPerMillion=java.math.BigDecimal.ONE)
        assertNull(UsageAccounting.cost(u,price).money)
    }
    @Test fun missingOrMalformedUsageNeverLooksLikeZero() {
        for(json in listOf("{}","""{"usage":null}""","""{"usage":"bad"}""","""{"usage":{"input_tokens":-1,"output_tokens":1.5,"total_tokens":"100"}}""")) {
            val u=parse(Protocol.RESPONSES,json);assertFalse(u.hasTokenUsage);assertNull(u.totalTokens)
        }
    }
    @Test fun explicitCostRequiresAmountAndRecognizedCurrency() {
        assertNull(parse(Protocol.RESPONSES,"""{"usage":{"cost":0.01}}""").reportedCost)
        assertNull(parse(Protocol.RESPONSES,"""{"usage":{"cost":-1,"currency":"USD"}}""").reportedCost)
        assertNull(parse(Protocol.RESPONSES,"""{"usage":{"cost":1,"currency":"TOKENS"}}""").reportedCost)
        val u=parse(Protocol.RESPONSES,"""{"usage":{"cost":{"amount":"0.00123","currency":"CNY"}}}""")
        assertEquals("0.00123",u.reportedCost!!.amount.toPlainString());assertEquals("CNY",u.reportedCost.currency)
    }
    @Test fun inconsistentSubsetsAreUnavailableForPricing() {
        val u=parse(Protocol.RESPONSES,"""{"usage":{"input_tokens":100,"output_tokens":10,"input_tokens_details":{"cached_tokens":110,"cache_write_tokens":0}}}""")
        assertNull(u.cacheReadTokens);assertEquals(110L,u.totalTokens)
    }
}
