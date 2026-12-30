package cn.pocket.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.usage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Public reference read only: no model call, credentials, ledger writes or upstream billing query. */
@RunWith(AndroidJUnit4::class)
class PublicPricingCatalogInstrumentedTest {
    @Test fun publicSub2apiSnapshotParsesOnAndroidWithKnownExactModels() = runBlocking {
        val connection = Connection("public-reference-test", "openai", "公开目录验证", "https://unused.example/v1", "", Protocol.RESPONSES)
        val catalog = PricingCatalogClient().fetchReference(connection, setOf("gpt-4o", "claude-sonnet-4-5"))
        val rules = catalog.groups.flatMap { it.rules }
        assertEquals(setOf("gpt-4o", "claude-sonnet-4-5"), rules.map { it.modelId }.toSet())
        assertTrue(rules.all { it.currency == "USD" && it.sourceKind == "litellm" && it.importedAt > 0 && it.connectionScope == PriceScope.forConnection(connection) })
        assertTrue(rules.all { it.sourceLabel.contains("参考价") })
        assertTrue(catalog.notes.any { it.contains("不是当前中转站") })
        Unit
    }
}
