package cn.pocket.assistant.core

import org.junit.Assert.*
import org.junit.Test

class ModelCapabilitiesTest {
    private val connection = Connection("test", "openai", "商家", "https://relay.example/v1", "key", Protocol.RESPONSES)
    private fun resolve(metadata: String = "", c: Connection = connection) = ModelCapabilitiesResolver.resolve(c, ModelInfo("untrusted-name-ultra-vision", "模型", metadata = metadata))

    @Test fun namesAndManufacturerDoNotInventCapabilities() {
        val result = resolve()
        assertNull(result.imageInput)
        assertNull(result.toolUse)
        assertEquals(listOf("auto"), result.reasoningOptions.map { it.id })
        assertTrue(result.effortMapping.isEmpty())
    }

    @Test fun explicitMetadataProvidesOnlyItsActualEfforts() {
        val result = resolve("""{"capabilities":{"vision":true,"tool_use":true,"reasoning":{"efforts":["low","high","ultra"]}}}""")
        assertEquals(true, result.imageInput)
        assertEquals(true, result.toolUse)
        assertEquals(listOf("auto", "low", "high", "ultra"), result.reasoningOptions.map { it.id })
        assertEquals("ultra", result.effortMapping["ultra"])
        assertEquals("上游声明", result.reasoningOptions.last().source)
        assertFalse(result.effortMapping.containsKey("medium"))
    }

    @Test fun namedDenialsOverrideListsAndAliasesInAnyContainer() {
        val c = connection.copy(effortMapping = mapOf("ultra" to "MAX", "high" to "high", "max" to "medium"))
        val metadata = """{"reasoningEfforts":["high","MAX","low"],"metadata":{"supportedFeatures":{"effort":{"max":{"supported":false},"high":false}}}}"""
        assertEquals(mapOf("low" to "low"), resolve(metadata, c).effortMapping)
        assertTrue(resolve("""{"reasoning":{"effort":{"supported":false}}}""", c).effortMapping.isEmpty())
        assertTrue(resolve("""{"supportsReasoningEffort":false}""", c).effortMapping.isEmpty())
    }

    @Test fun singularEffortSchemaAndNestedLevelsRemainExplicit() {
        assertEquals(mapOf("low" to "low", "ultra" to "ULTRA"),
            resolve("""{"reasoning_effort":{"enum":["ULTRA","low","auto","bad value"]}}""").effortMapping)
        assertEquals(mapOf("minimal" to "minimal"),
            resolve("""{"metadata":{"reasoning":{"supportedLevels":{"minimal":true,"high":false}}}}""").effortMapping)
        assertTrue(resolve("""{"reasoning_effort":"high","supportsReasoning":true}""").effortMapping.isEmpty())
        assertTrue(resolve("""{"supported_features":{"reasoning":{"supported":true}}}""").effortMapping.isEmpty())
    }

    @Test fun mobileStyleFlagsDoNotOverrideExplicitNegativeModalitiesOrTools() {
        val c = resolve("""{"supportsImageInput":true,"toolCalling":true,"metadata":{"supportedFeatures":{"inputModalities":["text"],"supportsTools":false}}}""")
        assertEquals(false, c.imageInput)
        assertEquals(false, c.toolUse)
    }

    @Test fun geminiThinkingFalseAndMalformedWiresNeverBecomeOptions() {
        val c = connection.copy(protocol = Protocol.GEMINI, effortMapping = mapOf("high" to "level:HIGH", "max" to "max"))
        assertTrue(resolve("""{"thinking":{"supported":false,"levels":["low"]}}""", c).effortMapping.isEmpty())
        assertTrue(resolve("""{"supportsThinking":false,"thinkingLevels":["HIGH"]}""", c).effortMapping.isEmpty())
        assertEquals(mapOf("high" to "level:HIGH", "low" to "level:LOW"),
            resolve("""{"thinking":{"supported":true,"levels":["LOW","level:auto","budget:many","budget:-2"]}}""", c).effortMapping)
        assertTrue(resolve("""{"thinking":{"supported":true,"budget_min":0,"budget_max":4096}}""", c.copy(effortMapping = emptyMap())).effortMapping.isEmpty())
    }

    @Test fun incompatibleProtocolFieldsCannotReplaceExactProfileOrLeakIntoRequest() {
        val model = ModelInfo("gpt-5", "test", metadata = """{"thinkingLevels":["ULTRA"]}""")
        assertEquals(ReasoningProfiles.efforts(Protocol.RESPONSES, model.id),
            ModelCapabilitiesResolver.resolve(connection, model).effortMapping.keys.toList())
        val invalid = connection.copy(effortMapping = mapOf("high" to "budget:2048", "ultra" to "level:high"))
        val caps = ModelCapabilitiesResolver.resolve(invalid, model)
        assertFalse(caps.effortMapping.containsKey("high"))
        assertFalse(caps.effortMapping.containsKey("ultra"))
    }

    @Test fun manualUltraMappingWinsAndKeepsItsProvenance() {
        val result = resolve("""{"supported_reasoning_efforts":["high","ultra"]}""", connection.copy(effortMapping = mapOf("ultra" to "max")))
        assertEquals("max", result.effortMapping["ultra"])
        assertEquals("连接配置", result.reasoningOptions.last().source)
        assertEquals("极致 · ultra → max", result.reasoningOptions.last().label)
    }

    @Test fun modalitiesAndBooleanFalseAreMeaningfulAndConflictDoesNotEnableVision() {
        assertEquals(true, resolve("""{"architecture":{"input_modalities":["text","image"]}}""").imageInput)
        assertEquals(false, resolve("""{"input_modalities":["text"]}""").imageInput)
        assertEquals(false, resolve("""{"input_modalities":["text","image"],"supports_vision":false}""").imageInput)
        assertEquals(false, resolve("""{"capabilities":{"tools":{"supported":false}}}""").toolUse)
        assertNull(resolve("""{"vision":"yes","description":"supports images"}""").imageInput)
    }

    @Test fun geminiDeclaredLevelsUseGeminiWireShapeAndDoNotInventBudgets() {
        val result = resolve("""{"thinkingLevels":["minimal","high"]}""", connection.copy(protocol = Protocol.GEMINI))
        assertEquals(mapOf("minimal" to "level:minimal", "high" to "level:high"), result.effortMapping)
        assertTrue(resolve("""{"thinking":true}""", connection.copy(protocol = Protocol.GEMINI)).effortMapping.isEmpty())
    }

    @Test fun malformedMetadataStillAllowsExplicitMerchantConfiguration() {
        val result = resolve("not json", connection.copy(effortMapping = mapOf("ultra" to "ultra", "auto" to "max", "bad space" to "high")))
        assertNull(result.imageInput)
        assertEquals(mapOf("ultra" to "ultra"), result.effortMapping)
        assertEquals(2, result.reasoningOptions.size)
    }

    @Test fun exactOfficialProfilesExposeOnlyDocumentedEfforts() {
        val expected = mapOf(
            "gpt-5" to listOf("minimal", "low", "medium", "high"),
            "gpt-5.1" to listOf("none", "low", "medium", "high"),
            "gpt-5.2" to listOf("none", "low", "medium", "high", "xhigh"),
            "gpt-5.3-codex" to listOf("low", "medium", "high", "xhigh"),
            "gpt-5.4" to listOf("none", "low", "medium", "high", "xhigh"),
            "gpt-5.4-mini" to listOf("none", "low", "medium", "high", "xhigh"),
            "gpt-5.4-nano" to listOf("none", "low", "medium", "high", "xhigh"),
            "gpt-5.5" to listOf("none", "low", "medium", "high", "xhigh"),
            "gpt-5.6" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-5.6-sol" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-5.6-terra" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-5.6-luna" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-6-astra" to listOf("low", "medium", "high", "xhigh", "max"),
            "gpt-6.1-sol" to listOf("low", "medium", "high", "xhigh", "max"),
            "gpt-6-sol" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-6-luna" to listOf("none", "low", "medium", "high", "xhigh", "max"),
            "gpt-6.1-terra" to listOf("none", "low", "medium", "high", "xhigh", "max")
        )
        expected.forEach { (id, levels) ->
            val result = ModelCapabilitiesResolver.resolve(connection, ModelInfo(id, id))
            assertEquals(id, listOf("auto") + levels, result.reasoningOptions.map { it.id })
            assertEquals(id, levels.associateWith { it }, result.effortMapping)
            assertTrue(result.reasoningOptions.drop(1).all { it.source == "官方模型配置" })
            assertNull(result.imageInput)
            assertNull(result.toolUse)
        }
    }

    @Test fun verifiedSnapshotsMatchAliasesButUnverifiedNamesDoNot() {
        mapOf(
            "gpt-5-2025-08-07" to "gpt-5", "gpt-5.1-2025-11-13" to "gpt-5.1",
            "gpt-5.2-2025-12-11" to "gpt-5.2", "gpt-5.4-2026-03-05" to "gpt-5.4",
            "gpt-5.4-mini-2026-03-17" to "gpt-5.4-mini", "gpt-5.4-nano-2026-03-17" to "gpt-5.4-nano",
            "gpt-5.5-2026-04-23" to "gpt-5.5"
        ).forEach { (snapshot, alias) ->
            assertEquals(ReasoningProfiles.efforts(Protocol.RESPONSES, alias), ReasoningProfiles.efforts(Protocol.RESPONSES, snapshot))
        }
        listOf("gpt-6", "merchant/gpt-5.5", "gpt-5.5-fast", "GPT-5.5", "gpt-5.5-2099-01-01", "gpt-50", "claude-ultra").forEach { id ->
            assertTrue(id, ModelCapabilitiesResolver.resolve(connection, ModelInfo(id, id)).effortMapping.isEmpty())
        }
        assertTrue(ReasoningProfiles.efforts(Protocol.ANTHROPIC, "gpt-5.5").isEmpty())
        assertTrue(ReasoningProfiles.efforts(Protocol.GEMINI, "gpt-5.5").isEmpty())
        assertEquals(ReasoningProfiles.efforts(Protocol.RESPONSES, "gpt-5.5"), ReasoningProfiles.efforts(Protocol.CHAT_COMPLETIONS, "gpt-5.5"))
    }

    @Test fun upstreamDeclarationReplacesOfficialProfileEvenWhenEmptyOrDisabled() {
        fun official(metadata: String) = ModelCapabilitiesResolver.resolve(connection, ModelInfo("gpt-5.5", "GPT", metadata = metadata))
        val restricted = official("""{"supported_reasoning_efforts":["high","low"]}""")
        assertEquals(listOf("low", "high"), restricted.effortMapping.keys.toList())
        assertTrue(restricted.reasoningOptions.drop(1).all { it.source == "上游声明" })
        listOf(
            """{"supported_reasoning_efforts":[]}""",
            """{"capabilities":{"reasoning":{"supported":false}}}""",
            """{"reasoning":false}""",
            """{"supports_reasoning":false,"supported_reasoning_efforts":["high"]}""",
            """{"metadata":{"capabilities":{"reasoning":{"efforts":[]}}}}"""
        ).forEach { metadata -> assertTrue(metadata, official(metadata).effortMapping.isEmpty()) }
        val explicitUltra = official("""{"metadata":{"supported_reasoning_efforts":["ultra","medium"]}}""")
        assertEquals(listOf("auto", "medium", "ultra"), explicitUltra.reasoningOptions.map { it.id })
    }

    @Test fun merchantOverrideIsLastAndOptionsAlwaysUseChineseSortedLabels() {
        val result = ModelCapabilitiesResolver.resolve(
            connection.copy(effortMapping = linkedMapOf("ultra" to "max", "minimal" to "minimal", "medium" to "medium")),
            ModelInfo("gpt-5.5", "GPT", metadata = """{"reasoning_efforts":["high","none","low","xhigh"]}""")
        )
        assertEquals(listOf("auto", "none", "minimal", "low", "medium", "high", "xhigh", "ultra"), result.reasoningOptions.map { it.id })
        assertEquals(listOf("自动", "关闭 · none", "最低 · minimal", "低 · low", "中 · medium", "高 · high", "超高 · xhigh", "极致 · ultra → max"), result.reasoningOptions.map { it.label })
        assertFalse(result.effortMapping.containsKey("max"))
        val explicitAfterDisabled = ModelCapabilitiesResolver.resolve(connection.copy(effortMapping = mapOf("ultra" to "ultra")), ModelInfo("gpt-5.5", "GPT", metadata = """{"reasoning":false}"""))
        assertTrue(explicitAfterDisabled.effortMapping.isEmpty())
    }
}
