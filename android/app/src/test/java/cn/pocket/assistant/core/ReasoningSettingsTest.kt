package cn.pocket.assistant.core

import org.junit.Assert.*
import org.junit.Test

class ReasoningSettingsTest {
    @Test fun humanEditorAndAdvancedJsonPreserveActualMerchantValues() {
        assertEquals(mapOf("ultra" to "max", "high" to "budget:2048"), ReasoningSettings.parseMapping("""{"ultra":" max ","high":"budget:2048"}"""))
        assertTrue(ReasoningSettings.parseMapping("{}").isEmpty())
        listOf("[]", "invalid", """{"auto":"high"}""", """{"high":true}""", """{"high":4096}""", """{"high":""}""", """{"bad name":"high"}""").forEach { input ->
            assertThrows(input, IllegalArgumentException::class.java) { ReasoningSettings.parseMapping(input) }
        }
    }

    @Test fun templatesAreProtocolSpecificAndDoNotIncludeUltraOrMaxByDefault() {
        assertEquals(mapOf("low" to "low", "medium" to "medium", "high" to "high"), ReasoningSettings.commonPreset(Protocol.RESPONSES))
        assertEquals(mapOf("low" to "level:low", "medium" to "level:medium", "high" to "level:high"), ReasoningSettings.commonPreset(Protocol.GEMINI))
        assertEquals("high", ReasoningSettings.defaultWire(Protocol.ANTHROPIC, "high"))
        assertEquals("极致 · ultra → budget:4096", ReasoningSettings.optionLabel("ultra", "budget:4096"))
    }

    @Test fun customLevelsFollowStandardLevelsInStableOrder() {
        assertEquals(listOf("none", "low", "high", "max", "ultra", "a_custom", "z_custom"), ReasoningSettings.sortedIds(listOf("z_custom", "ultra", "max", "low", "none", "a_custom", "high")))
    }
}
