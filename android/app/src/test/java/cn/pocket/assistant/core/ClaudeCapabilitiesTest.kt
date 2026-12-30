package cn.pocket.assistant.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ClaudeCapabilitiesTest {
    private val connection = Connection("claude", "anthropic", "Claude", "https://example.test", "key", Protocol.ANTHROPIC)
    private fun model(id: String, metadata: String = "") = ModelInfo(id, id, metadata = metadata)

    @Test fun nativeEffortAndThinkingTreesAreSeparateAndFalseWins() {
        val info = model("alias", """{"capabilities":{"effort":{"supported":true,"low":{"supported":true},"medium":{"supported":false},"ultra":{"supported":true}},"thinking":{"supported":true,"types":{"adaptive":{"supported":true},"disabled":{"supported":false},"between_tools":{"supported":true}}}}}""")
        val result = ModelCapabilitiesResolver.resolve(connection, info)
        assertEquals(listOf("low", "ultra"), result.effortMapping.keys.toList())
        assertEquals("ultra", result.effortMapping["ultra"])
        assertEquals(listOf("adaptive", "between_tools"), result.thinkingModes)
        assertEquals("上游声明", result.thinkingSource)
    }

    @Test fun officialProfilesNeverGuessUnknownAliasesOrHideClaudeEffort() {
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), ModelCapabilitiesResolver.resolve(connection, model("claude-opus-5-5")).effortMapping.keys.toList())
        assertEquals(listOf("adaptive"), ModelCapabilitiesResolver.resolve(connection, model("claude-opus-5-5")).thinkingModes)
        assertEquals(listOf("low", "medium", "high", "max"), ModelCapabilitiesResolver.resolve(connection, model("claude-opus-4-6")).effortMapping.keys.toList())
        assertTrue(ModelCapabilitiesResolver.resolve(connection, model("claude-opus-custom")).effortMapping.isEmpty())
    }

    @Test fun legacyBudgetModelsExposeBudgetModeWithoutInventingEffortLevels() {
        val result = ModelCapabilitiesResolver.resolve(connection, model("claude-sonnet-4-5-20250929"))
        assertTrue(result.effortMapping.isEmpty())
        assertEquals(listOf("enabled", "disabled"), result.thinkingModes)
    }

    @Test fun explicitNoEffortOverridesExactFallbackAndSavedConnectionMapping() {
        val info = model("claude-opus-5-5", """{"capabilities":{"effort":{"supported":false}}}""")
        assertTrue(ModelCapabilitiesResolver.resolve(connection.copy(effortMapping = mapOf("max" to "max")), info).effortMapping.isEmpty())
    }

    @Test fun thinkingFalseStillAllowsExplicitlySupportedDisabledType() {
        val info = model("no-thinking", """{"capabilities":{"thinking":{"supported":false,"types":{"disabled":{"supported":true}}}}}""")
        assertEquals(listOf("disabled"), ModelCapabilitiesResolver.resolve(connection, info).thinkingModes)
    }

    @Test fun effortOnlyRequestDoesNotForceAdaptiveOnLegacyOpus() {
        val c = connection.copy(effortMapping = mapOf("high" to "high"))
        val body = ProtocolCodec.request(c, "claude-opus-4-5", listOf(Turn("user", "hi")), emptyList(), "high")
        assertEquals("high", body.getJSONObject("output_config").getString("effort"))
        assertFalse(body.has("thinking"))
    }

    @Test fun budgetAndEffortAreBothSentWhenExplicitlyConfigured() {
        val c = connection.copy(effortMapping = mapOf("high" to "high"), anthropicThinking = "enabled", anthropicThinkingBudget = 2048)
        val body = ProtocolCodec.request(c, "claude-opus-4-5", listOf(Turn("user", "hi")), emptyList(), "high")
        assertEquals(2048, body.getJSONObject("thinking").getInt("budget_tokens"))
        assertEquals("high", body.getJSONObject("output_config").getString("effort"))
        assertNull(AnthropicThinking.validate(c, model("claude-opus-4-5"), "high"))
    }

    @Test fun disabledThinkingCannotRestoreEnabledModesOrLegacyBudget() {
        val c = connection.copy(effortMapping = mapOf("budgeted" to "budget:2048"))
        val info = model("alias", """{"thinking":{"supported":false,"types":{"disabled":true,"adaptive":true,"enabled":true}},"effort":{"low":true}}""")
        val caps = ModelCapabilitiesResolver.resolve(c, info)
        assertEquals(listOf("disabled"), caps.thinkingModes)
        assertEquals(mapOf("low" to "low"), caps.effortMapping)
        assertNotNull(AnthropicThinking.validate(c, info, "budgeted"))
        assertNotNull(AnthropicThinking.validate(c.copy(anthropicThinking = "enabled", anthropicThinkingBudget = 2048), info, "auto"))
        assertNull(AnthropicThinking.validate(c.copy(anthropicThinking = "disabled"), info, "low"))
    }

    @Test fun budgetMappingNeverSilentlyOverridesModeOrAnotherBudget() {
        val info = model("claude-opus-4-6")
        val c = connection.copy(effortMapping = mapOf("legacy" to "budget:2048"))
        fun request(config: Connection) = ProtocolCodec.request(config, info.id, listOf(Turn("user", "test")), emptyList(), "legacy")
        for (config in listOf(c.copy(anthropicThinking = "adaptive"), c.copy(anthropicThinking = "disabled"),
            c.copy(anthropicThinking = "enabled", anthropicThinkingBudget = 1024))) {
            assertNotNull(AnthropicThinking.validate(config, info, "legacy"))
            assertThrows(RelayException::class.java) { request(config) }
        }
        for (config in listOf(c.copy(anthropicThinking = "auto", anthropicThinkingBudget = 1024),
            c.copy(anthropicThinking = "enabled"), c.copy(anthropicThinking = "enabled", anthropicThinkingBudget = 2048))) {
            assertNull(AnthropicThinking.validate(config, info, "legacy"))
            val body = request(config)
            assertEquals(2048, body.getJSONObject("thinking").getInt("budget_tokens"))
            assertFalse(body.has("output_config"))
        }
    }

    @Test fun budgetRespectsModelOutputLimitBeforeSending() {
        val c = connection.copy(effortMapping = mapOf("legacy" to "budget:2048"))
        val model = model("claude-opus-4-6").copy(outputTokenLimit = 2048)
        assertFalse(ModelCapabilitiesResolver.resolve(c, model).effortMapping.containsKey("legacy"))
        assertNotNull(AnthropicThinking.validate(c, model, "legacy"))
        assertNotNull(AnthropicThinking.validate(c.copy(anthropicThinking = "enabled", anthropicThinkingBudget = 2048), model, "auto"))
    }

    @Test fun restrictedModeChecksActualWireValueCaseInsensitively() {
        val c = connection.copy(anthropicThinking = "between_tools", effortMapping = mapOf("custom" to "MAX"))
        val info = model("claude-sonnet-5-5")
        assertNotNull(AnthropicThinking.validate(c, info, "custom"))
        assertThrows(RelayException::class.java) { ProtocolCodec.request(c, info.id, listOf(Turn("user", "hi")), emptyList(), "custom") }
    }

    @Test fun unsupportedOffModeAndEffortCombinationAreRejected() {
        assertNotNull(AnthropicThinking.validate(connection.copy(anthropicThinking = "disabled"), model("claude-opus-5-5"), "auto"))
        val c = connection.copy(anthropicThinking = "between_tools", effortMapping = mapOf("max" to "max", "high" to "high"))
        assertNotNull(AnthropicThinking.validate(c, model("claude-sonnet-5-5"), "max"))
        assertNull(AnthropicThinking.validate(c, model("claude-sonnet-5-5"), "high"))
        assertThrows(RelayException::class.java) { ProtocolCodec.request(c, "claude-sonnet-5-5", listOf(Turn("user", "hi")), emptyList(), "max") }
    }
}
