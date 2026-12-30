package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import java.math.BigDecimal
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PriceProvenanceTest {
    private fun connection() = Connection("relay", "openai", "Relay", "https://merchant.example/private/prefix", "secret-api-key", Protocol.RESPONSES)
    private fun manual() = PriceRule("relay", "model", "USD", BigDecimal("2"), BigDecimal("6"))
    private fun imported() = manual().copy(sourceKind = "sub2api", sourceLabel = "商家价格表", importedAt = 1700000000000,
        sourceUpdatedAt = 1699990000000, connectionScope = PriceScope.forConnection(connection()))
    private val usage = ApiUsage(inputTokens = 1000, outputTokens = 100, cacheReadTokens = 0, cacheWriteTokens = 0, totalTokens = 1100)

    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected invalid metadata to be rejected") } catch (_: IllegalArgumentException) {}
    }

    @Test fun legacyPriceJsonDefaultsToManualWithoutInventingDates() {
        val legacy = JSONObject("""{"connection":"relay","model":"model","currency":"USD","input":"2","output":"6","cache_read":null,"cache_write":null}""")
        val restored = UsageJson.readPrice(legacy)
        assertEquals(manual(), restored)
        assertEquals(0L, restored.importedAt)
        assertNull(restored.sourceUpdatedAt)
        assertNull(restored.connectionScope)
    }

    @Test fun priceAndRequestSnapshotRoundTripAllProvenanceFields() {
        val rule = imported().copy(estimationUnavailableReason = "包含未适配的分时价格", sourceUrl = PricingCatalogClient.REFERENCE_URL,
            appliedMultiplier = BigDecimal("0.8"), multiplierBasis = "个人倍率替代分组倍率")
        assertEquals(rule, UsageJson.readPrice(UsageJson.price(rule)))
        val ticket = UsageTicket("request", 1, "openai", "relay", "Relay", "https://merchant.example:443", "model", "RESPONSES", "chat", rule)
        assertEquals(ticket, UsageJson.readTicket(UsageJson.ticket(ticket)))
        val json = UsageJson.ticket(ticket).toString()
        assertFalse(json.contains(connection().apiKey))
        assertFalse(json.contains(connection().baseUrl))
    }

    @Test fun explicitlyNullOptionalMetadataIsBackwardCompatible() {
        val json = UsageJson.price(manual())
        listOf("source_kind", "source_label", "imported_at").forEach { json.put(it, JSONObject.NULL) }
        assertEquals(manual(), UsageJson.readPrice(json))
    }

    @Test fun invalidProvenanceCannotBeStoredAsAPriceRule() {
        rejects { manual().copy(sourceKind = "unknown") }
        rejects { manual().copy(sourceLabel = " ") }
        rejects { manual().copy(sourceLabel = "a".repeat(181)) }
        rejects { manual().copy(sourceLabel = "source\nspoofed") }
        rejects { manual().copy(importedAt = -1) }
        rejects { manual().copy(sourceUpdatedAt = -1) }
        rejects { manual().copy(importedAt = Long.MAX_VALUE) }
        rejects { manual().copy(sourceUpdatedAt = Long.MAX_VALUE) }
        rejects { manual().copy(connectionScope = "A".repeat(64)) }
        rejects { manual().copy(connectionScope = "a".repeat(63)) }
        rejects { manual().copy(estimationUnavailableReason = " ") }
        rejects { manual().copy(estimationUnavailableReason = "x".repeat(501)) }
        rejects { manual().copy(estimationUnavailableReason = "reason\u0000hidden") }
        assertEquals(180, manual().copy(sourceLabel = "a".repeat(180)).sourceLabel.length)
    }

    @Test fun malformedTimestampInJsonIsRejectedInsteadOfDefaulting() {
        for (value in listOf<Any>("not-a-time", BigDecimal("1.5"), Long.MAX_VALUE)) {
            try { UsageJson.readPrice(UsageJson.price(imported()).put("imported_at", value)); fail("Invalid timestamp accepted") }
            catch (_: IllegalArgumentException) {}
            catch (_: ArithmeticException) {}
        }
    }

    @Test fun priceScopeChangesWithIdentityUrlOrKeyButNotDisplayName() {
        val original = connection()
        val scope = PriceScope.forConnection(original)
        assertTrue(scope.matches(Regex("[0-9a-f]{64}")))
        assertEquals(scope, PriceScope.forConnection(original.copy(name = "Renamed")))
        assertNotEquals(scope, PriceScope.forConnection(original.copy(id = "other")))
        assertNotEquals(scope, PriceScope.forConnection(original.copy(baseUrl = original.baseUrl + "/other")))
        assertNotEquals(scope, PriceScope.forConnection(original.copy(apiKey = "rotated-key")))
    }

    @Test fun priceScopeUsesUnambiguousUtf8FieldBoundaries() {
        val left = connection().copy(id = "a", baseUrl = "bc", apiKey = "d")
        val right = connection().copy(id = "ab", baseUrl = "c", apiKey = "d")
        assertNotEquals(PriceScope.forConnection(left), PriceScope.forConnection(right))
        val nulLeft = connection().copy(id = "胖\u0000嘟", baseUrl = "url", apiKey = "key")
        val nulRight = connection().copy(id = "胖", baseUrl = "嘟\u0000url", apiKey = "key")
        assertNotEquals(PriceScope.forConnection(nulLeft), PriceScope.forConnection(nulRight))
    }

    @Test fun unsupportedImportedPricingHasAnExplicitReason() {
        val result = UsageAccounting.cost(usage, imported().copy(estimationUnavailableReason = "包含长上下文阶梯"))
        assertEquals("unknown", result.kind)
        assertNull(result.money)
        assertTrue(result.note.contains("包含长上下文阶梯"))
        assertTrue(result.note.contains("商家价格表"))
    }

    @Test fun reportedMoneyOverridesUnsupportedOrMissingImportedRates() {
        val actual = Money(BigDecimal("0.03"), "CNY")
        val result = UsageAccounting.cost(ApiUsage(reportedCost = actual), imported().copy(estimationUnavailableReason = "包含长上下文阶梯"))
        assertEquals("upstream", result.kind)
        assertEquals(actual, result.money)
    }

    @Test fun estimatedCostNamesTheSourceWithoutChangingDecimalArithmetic() {
        val result = UsageAccounting.cost(usage, imported())
        assertEquals("estimated", result.kind)
        assertEquals(0, BigDecimal("0.0026").compareTo(result.money!!.amount))
        assertTrue(result.note.contains("商家价格表"))
    }

    @Test fun importedMissingCacheRateRequiresExplicitZeroUsage() {
        val p = imported()
        assertEquals("estimated", UsageAccounting.cost(usage, p).kind)
        assertEquals("unknown", UsageAccounting.cost(usage.copy(cacheReadTokens = null), p).kind)
        assertEquals("unknown", UsageAccounting.cost(usage.copy(cacheReadTokens = 1), p).kind)
        assertEquals("unknown", UsageAccounting.cost(usage.copy(cacheWriteTokens = null), p).kind)
        assertEquals("unknown", UsageAccounting.cost(usage.copy(cacheWriteTokens = 1), p).kind)
    }

    @Test fun explicitZeroCachePriceIsDifferentFromMissingCachePrice() {
        val p = imported().copy(cacheReadPerMillion = BigDecimal.ZERO, cacheWritePerMillion = BigDecimal.ZERO)
        val result = UsageAccounting.cost(usage.copy(cacheReadTokens = 100, cacheWriteTokens = 100), p)
        assertEquals("estimated", result.kind)
        assertEquals(0, BigDecimal("0.0022").compareTo(result.money!!.amount))
    }

    @Test fun manualNullCachePricesRetainTheExistingUniformInputBehavior() {
        val result = UsageAccounting.cost(usage.copy(cacheReadTokens = null, cacheWriteTokens = null), manual())
        assertEquals("estimated", result.kind)
        assertEquals(0, BigDecimal("0.0026").compareTo(result.money!!.amount))
        assertTrue(result.note.contains("空缺缓存价按普通输入价"))
    }
}
