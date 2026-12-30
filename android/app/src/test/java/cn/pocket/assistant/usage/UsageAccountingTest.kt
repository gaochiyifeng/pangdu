package cn.pocket.assistant.usage

import java.math.BigDecimal
import cn.pocket.assistant.core.Protocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UsageAccountingTest {
    private fun rate(currency:String="USD")=PriceRule("relay",currency=currency,inputPerMillion=BigDecimal("2"),outputPerMillion=BigDecimal("6"),cacheReadPerMillion=BigDecimal("0.2"),cacheWritePerMillion=BigDecimal("3"))
    private fun ticket(price:PriceRule?=rate())=UsageTicket("id",1,"vendor","relay","merchant","https://example.test:443","model","RESPONSES","chat",price)
    private fun entry(u:ApiUsage,price:PriceRule?=rate())=UsageEntry(ticket(price),u,"completed",UsageAccounting.cost(u,price))
    @Test fun splitInputPricingSubtractsCachedSubsetsBeforeApplyingRates() {
        val u=ApiUsage(inputTokens=1000,outputTokens=100,cacheReadTokens=600,cacheWriteTokens=100,reasoningTokens=80,totalTokens=1100)
        val cost=UsageAccounting.cost(u,rate())
        assertEquals("estimated",cost.kind);assertEquals(0,BigDecimal("0.00162").compareTo(cost.money!!.amount))
    }
    @Test fun missingUsageOrMissingDifferentialCacheCountHasUnknownCost() {
        assertNull(UsageAccounting.cost(ApiUsage(),rate()).money)
        assertNull(UsageAccounting.cost(ApiUsage(inputTokens=100,outputTokens=10),rate()).money)
    }
    @Test fun explicitUniformPriceCanEstimateWithoutUnknownCacheBreakdown() {
        val p=rate().copy(cacheReadPerMillion=null,cacheWritePerMillion=null)
        val cost=UsageAccounting.cost(ApiUsage(inputTokens=1000,outputTokens=100,totalTokens=1100),p)
        assertEquals(0,BigDecimal("0.0026").compareTo(cost.money!!.amount))
    }
    @Test fun upstreamCostTakesPrecedenceAndIsNotAddedToEstimate() {
        val cost=UsageAccounting.cost(ApiUsage(reportedCost=Money(BigDecimal("0.25"),"CNY")),rate())
        assertEquals("upstream",cost.kind);assertEquals("CNY",cost.money!!.currency);assertEquals(BigDecimal("0.25"),cost.money.amount)
    }
    @Test fun differentCurrenciesAndUnknownCostsStaySeparate() {
        val rows=listOf(entry(ApiUsage(reportedCost=Money(BigDecimal("1.10"),"USD"))),entry(ApiUsage(reportedCost=Money(BigDecimal("2.20"),"CNY"))),entry(ApiUsage()))
        val sum=UsageAccounting.summarize(rows)
        assertEquals(setOf("USD","CNY"),sum.costs.keys);assertEquals(1,sum.unknownCostRequests);assertEquals(3,sum.total.unknownRequests)
        assertEquals(BigDecimal("1.10"),sum.costs.getValue("USD").upstream)
    }
    @Test fun negativePriceAndInconsistentTotalsCannotProduceFakeCharge() {
        try { rate().copy(inputPerMillion=BigDecimal("-1"));fail("negative") }catch(_:IllegalArgumentException){}
        assertNull(UsageAccounting.cost(ApiUsage(inputTokens=10,outputTokens=5,totalTokens=100),rate()).money)
    }
    @Test fun decimalArithmeticPreservesSmallNonZeroAmounts() {
        val p=rate().copy(inputPerMillion=BigDecimal("0.000000000001"),outputPerMillion=BigDecimal.ZERO,cacheReadPerMillion=null,cacheWritePerMillion=null)
        assertEquals(BigDecimal("0.000000000000000001"),UsageAccounting.cost(ApiUsage(inputTokens=1,outputTokens=0,totalTokens=1),p).money!!.amount)
    }
    @Test fun flatPriceAlsoRejectsMissingChargedCacheWriteCount() {
        val body = JSONObject().put("usage", JSONObject().put("input_tokens", 1000).put("output_tokens", 100)
            .put("input_tokens_details", JSONObject().put("cached_tokens", 0)))
        val usage = UsageParser.parse(Protocol.RESPONSES, body)
        assertEquals("unknown", UsageAccounting.cost(usage, rate()).kind)
        assertEquals("estimated", UsageAccounting.cost(usage, rate().copy(cacheWritePerMillion=BigDecimal("2"))).kind)
    }
}
