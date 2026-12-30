package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import java.io.File
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PriceImportLedgerTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun connection() = Connection("relay", "openai", "Relay", "https://merchant.example/private/prefix", "secret-api-key", Protocol.RESPONSES)
    private fun manual(model: String? = "model") = PriceRule("relay", model, "USD", BigDecimal("2"), BigDecimal("6"))
    private fun imported(model: String = "model") = manual(model).copy(sourceKind = "sub2api", sourceLabel = "商家价格表",
        importedAt = 1700000000000, sourceUpdatedAt = 1699990000000, connectionScope = PriceScope.forConnection(connection()))
    private val usage = ApiUsage(inputTokens = 1000, outputTokens = 100, cacheReadTokens = 0, cacheWriteTokens = 0, totalTokens = 1100)

    @Test fun importsMergeOnlyTheirModelsAndPreserveOtherConnectionsAndManualDefault() = runBlocking {
        val file = File(temporary.root, "merge.json")
        val ledger = UsageLedger(file)
        val default = manual(null)
        val other = manual().copy(connectionId = "other")
        assertTrue(ledger.setPrice(default)); assertTrue(ledger.setPrice(other))
        assertTrue(ledger.importPrices("relay", listOf(imported("a"), imported("b"))))
        val newer = imported("a").copy(inputPerMillion = BigDecimal("9"), importedAt = 1700000001000)
        assertTrue(ledger.importPrices("relay", listOf(newer, imported("c"))))
        assertEquals(setOf(default, other, newer, imported("b"), imported("c")), ledger.state.value.prices.toSet())
        val restored = UsageLedger(file); restored.refresh()
        assertEquals(ledger.state.value.prices, restored.state.value.prices)
        assertFalse(file.readText().contains(connection().apiKey))
        assertFalse(file.readText().contains(connection().baseUrl))
    }

    @Test fun manualPricesAreProtectedWhileOtherImportedModelsStillApply() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "manual.json"))
        val manual = manual("a")
        assertTrue(ledger.setPrice(manual))
        assertTrue(ledger.importPrices("relay", listOf(imported("a"), imported("b"))))
        assertEquals(setOf(manual, imported("b")), ledger.state.value.prices.toSet())
        assertTrue(ledger.importPrices("relay", listOf(imported("a")), replaceManual = true))
        assertEquals(imported("a"), ledger.begin(connection(), "a").priceSnapshot)
    }

    @Test fun allProtectedManualPricesReturnFalseWithoutWriting() = runBlocking {
        val file = File(temporary.root, "protected.json")
        val ledger = UsageLedger(file)
        assertTrue(ledger.setPrice(manual()))
        val before = file.readBytes()
        assertFalse(ledger.importPrices("relay", listOf(imported())))
        assertEquals(listOf(manual()), ledger.state.value.prices)
        assertArrayEquals(before, file.readBytes())
        assertTrue(ledger.state.value.warning!!.contains("手动价格"))
    }

    @Test fun emptyAndUnchangedImportsDoNotPretendToApplyAnything() = runBlocking {
        val file = File(temporary.root, "noop.json")
        val ledger = UsageLedger(file)
        assertFalse(ledger.importPrices("relay", emptyList()))
        assertFalse(file.exists())
        assertTrue(ledger.importPrices("relay", listOf(imported())))
        val before = file.readBytes()
        assertFalse(ledger.importPrices("relay", listOf(imported())))
        assertArrayEquals(before, file.readBytes())
        assertTrue(ledger.state.value.warning!!.contains("没有需要更新"))
    }

    @Test fun duplicateOrInvalidBatchRejectsEveryEntryWithoutPartialUpdate() = runBlocking {
        val file = File(temporary.root, "invalid.json")
        val ledger = UsageLedger(file)
        assertTrue(ledger.setPrice(manual("existing")))
        val before = file.readBytes()
        val old = ledger.state.value.prices
        val valid = imported("new")
        val batches = listOf(
            listOf(valid, valid.copy(inputPerMillion = BigDecimal("4"))),
            listOf(valid, imported("other").copy(connectionId = "other-connection")),
            listOf(valid, imported("other").copy(modelId = null)),
            listOf(valid, manual("other")),
            listOf(valid, imported("other").copy(connectionScope = null)),
            listOf(valid, imported("other").copy(connectionScope = "f".repeat(64)))
        )
        for (batch in batches) {
            assertFalse(ledger.importPrices("relay", batch))
            assertEquals(old, ledger.state.value.prices)
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun tooManyIncomingPricesDoNotCreateAPartialFile() = runBlocking {
        val file = File(temporary.root, "batch-limit.json")
        val ledger = UsageLedger(file)
        assertFalse(ledger.importPrices("relay", (0..UsageLedger.MAX_PRICES).map { imported("model-$it") }))
        assertTrue(ledger.state.value.prices.isEmpty())
        assertFalse(file.exists())
    }

    @Test fun mergedLimitRejectsEntireBatchButAllowsReplacingAnExistingModel() = runBlocking {
        val file = File(temporary.root, "merge-limit.json")
        val ledger = UsageLedger(file)
        assertTrue(ledger.importPrices("relay", (0 until UsageLedger.MAX_PRICES).map { imported("model-$it") }))
        val before = file.readBytes()
        val replacement = imported("model-0").copy(inputPerMillion = BigDecimal("9"))
        assertFalse(ledger.importPrices("relay", listOf(replacement, imported("overflow"))))
        assertArrayEquals(before, file.readBytes())
        assertEquals(BigDecimal("2"), ledger.begin(connection(), "model-0").priceSnapshot!!.inputPerMillion)
        assertTrue(ledger.importPrices("relay", listOf(replacement)))
        assertEquals(UsageLedger.MAX_PRICES, ledger.state.value.prices.size)
        assertEquals(replacement, ledger.begin(connection(), "model-0").priceSnapshot)
    }

    @Test fun keyOrUrlChangesInvalidateImportedRulesAndRestoringTheScopeRestoresThem() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "scope.json"))
        assertTrue(ledger.importPrices("relay", listOf(imported())))
        assertEquals(imported(), ledger.begin(connection(), "model").priceSnapshot)
        assertNull(ledger.begin(connection().copy(apiKey = "new-key"), "model").priceSnapshot)
        assertNull(ledger.begin(connection().copy(baseUrl = "https://merchant.example/other/prefix"), "model").priceSnapshot)
        assertNull(ledger.begin(connection().copy(baseUrl = "https://other.example/private/prefix"), "model").priceSnapshot)
        assertEquals(imported(), ledger.begin(connection(), "model").priceSnapshot)
    }

    @Test fun manualLegacyRulesRemainAvailableAfterKeyOrUrlChanges() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "manual-fallback.json"))
        val default = manual(null)
        assertTrue(ledger.setPrice(default))
        assertTrue(ledger.importPrices("relay", listOf(imported())))
        val changed = connection().copy(apiKey = "new-key", baseUrl = "https://other.example")
        assertEquals(default, ledger.begin(changed, "model").priceSnapshot)
        val exact = manual().copy(inputPerMillion = BigDecimal("5"))
        assertTrue(ledger.setPrice(exact))
        assertEquals(exact, ledger.begin(changed, "model").priceSnapshot)
    }

    @Test fun unscopedImportedRuleCannotBypassConnectionChecksThroughSingleRuleSetter() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "unscoped.json"))
        assertTrue(ledger.setPrice(imported().copy(connectionScope = null)))
        assertNull(ledger.begin(connection(), "model").priceSnapshot)
    }

    @Test fun importDoesNotChangeInFlightSnapshotsOrHistoricalAndArchivedCosts() = runBlocking {
        val file = File(temporary.root, "snapshot.json")
        val ledger = UsageLedger(file, limit = 1)
        val original = imported()
        assertTrue(ledger.importPrices("relay", listOf(original)))
        assertTrue(ledger.record(ledger.begin(connection(), "model"), usage))
        assertTrue(ledger.record(ledger.begin(connection(), "model"), usage))
        val before = ledger.state.value.summary()
        val archives = ledger.state.value.archives
        val inFlight = ledger.begin(connection(), "model")
        val updated = original.copy(inputPerMillion = BigDecimal("9"), sourceLabel = "更新后的商家价格", importedAt = original.importedAt + 1000)
        assertTrue(ledger.importPrices("relay", listOf(updated)))
        assertEquals(before, ledger.state.value.summary())
        assertEquals(archives, ledger.state.value.archives)
        assertEquals(original, inFlight.priceSnapshot)
        assertTrue(ledger.record(inFlight, usage))
        val entry = ledger.state.value.entries.single()
        assertEquals(original, entry.ticket.priceSnapshot)
        assertEquals(0, BigDecimal("0.0026").compareTo(entry.cost.money!!.amount))
        assertEquals(updated, ledger.begin(connection(), "model").priceSnapshot)
        val restored = UsageLedger(file, limit = 1); restored.refresh()
        assertEquals(ledger.state.value.summary(), restored.state.value.summary())
        assertEquals(original, restored.state.value.entries.single().ticket.priceSnapshot)
    }

    @Test fun unavailableEstimateCanStillRecordExplicitUpstreamMoney() = runBlocking {
        val ledger = UsageLedger(File(temporary.root, "upstream.json"))
        val rule = imported().copy(estimationUnavailableReason = "阶梯价格尚未适配")
        assertTrue(ledger.importPrices("relay", listOf(rule)))
        val actual = Money(BigDecimal("0.15"), "CNY")
        assertTrue(ledger.record(ledger.begin(connection(), "model"), ApiUsage(reportedCost = actual)))
        assertEquals("upstream", ledger.state.value.entries.single().cost.kind)
        assertEquals(actual, ledger.state.value.entries.single().cost.money)
    }

    @Test fun failedAtomicSaveKeepsPreviousFileAndInMemoryPrices() = runBlocking {
        val file = File(temporary.root, "write-failure.json")
        val ledger = UsageLedger(file)
        assertTrue(ledger.importPrices("relay", listOf(imported())))
        val before = file.readBytes()
        assertTrue(File(temporary.root, "write-failure.json.tmp").mkdir())
        assertFalse(ledger.importPrices("relay", listOf(imported("new"))))
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf(imported()), ledger.state.value.prices)
        assertTrue(ledger.state.value.warning!!.contains("旧价格"))
    }

    @Test fun corruptedLedgerBlocksImportAndPreservesItsContents() = runBlocking {
        val file = temporary.newFile("corrupt.json")
        file.writeText("original-corrupt-content")
        val ledger = UsageLedger(file)
        assertFalse(ledger.importPrices("relay", listOf(imported())))
        assertTrue(ledger.state.value.storageBlocked)
        assertEquals("original-corrupt-content", file.readText())
    }

    @Test fun realV1LedgerWithoutMetadataLoadsAndSurvivesAnImport() = runBlocking {
        val file = temporary.newFile("legacy.json")
        val oldPrice = JSONObject("""{"connection":"relay","model":null,"currency":"USD","input":"2","output":"6","cache_read":null,"cache_write":null}""")
        file.writeText(JSONObject().put("version", 1).put("prices", JSONArray().put(oldPrice)).put("entries", JSONArray()).toString())
        val ledger = UsageLedger(file); ledger.refresh()
        assertFalse(ledger.state.value.storageBlocked)
        assertEquals(listOf(manual(null)), ledger.state.value.prices)
        assertTrue(ledger.importPrices("relay", listOf(imported())))
        val restored = UsageLedger(file); restored.refresh()
        assertFalse(restored.state.value.storageBlocked)
        assertEquals(manual(null), restored.begin(connection(), "unpriced-model").priceSnapshot)
        assertEquals(imported(), restored.begin(connection(), "model").priceSnapshot)
    }
}
