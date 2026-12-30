package cn.pocket.assistant.usage

import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BundledPricingV009InstrumentedTest {
    @Test fun packagedReferencePricesProduceRequestSnapshotWithoutNetwork(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = JSONObject(context.assets.open("pricing/sub2api-reference-20261107.json").bufferedReader().use { it.readText() })
        assertTrue("The shipped directory must include GPT-5.4", root.has("gpt-5.4"))
        val connection = Connection("offline-price-qa", "openai", "Offline QA", "https://offline.invalid/v1", "synthetic", Protocol.RESPONSES)
        // cachedRule only reads the packaged/local directory and never fetches a URL.
        val price = DefaultPricingCatalog.get(context).cachedRule(connection, "gpt-5.4")
        assertNotNull(price)
        assertEquals("sub2api_default", price!!.sourceKind)
        assertTrue(price.inputPerMillion.signum() > 0)
        assertNotNull(price.conditionalPricing)
        val usage = ApiUsage(inputTokens = 1000, outputTokens = 100, totalTokens = 1100, cacheReadTokens = 0, cacheWriteTokens = 0)
        val cost = UsageAccounting.cost(usage, price, PriceRequestContext(reasoningEffort = "high"))
        assertEquals(cost.note, "estimated", cost.kind)
        assertTrue(cost.money!!.amount.signum() > 0)
    }
}
