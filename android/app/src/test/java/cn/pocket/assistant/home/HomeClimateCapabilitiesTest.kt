package cn.pocket.assistant.home

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeClimateCapabilitiesTest {
    private val services = setOf("climate.set_temperature", "climate.set_fan_mode", "climate.set_swing_mode", "climate.set_preset_mode", "climate.set_humidity")
    private fun entity() = HomeEntity("climate.room", "room", "cool", JSONObject().put("supported_features", 63)
        .put("min_temp", 16).put("max_temp", 30).put("target_temp_step", 0.5).put("temperature", 24)
        .put("fan_modes", JSONArray(listOf("low", "high"))).put("fan_mode", "low")
        .put("swing_modes", JSONArray(listOf("on", "off"))).put("swing_mode", "on")
        .put("preset_modes", JSONArray(listOf("eco"))).put("preset_mode", "eco")
        .put("min_humidity", 30).put("max_humidity", 70).put("humidity", 50))
    private fun rejects(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) {} }
    @Test fun fanSwingAndPresetRequirePublishedListAndFeature() {
        assertTrue(HomePolicy.availableActions(entity(), services).containsAll(listOf("set_fan_mode", "set_swing_mode", "set_preset_mode")))
        rejects { HomePolicy.action(entity(), "set_fan_mode", JSONObject().put("fan_mode", "invented"), services) }
        assertTrue(HomePolicy.action(entity(), "set_swing_mode", JSONObject().put("swing_mode", "on"), services).matches(entity()))
        val without = entity().copy(attributes = JSONObject().put("supported_features", 63))
        assertFalse(HomePolicy.availableActions(without, services).contains("set_fan_mode"))
    }
    @Test fun hvacModeSelectionAlwaysFallsBackToTheSelectedDevicesPublishedModes() {
        val heatOnly = entity().copy(state = "heat", attributes = JSONObject().put("hvac_modes", JSONArray(listOf("heat", "off"))))
        assertEquals(listOf("heat", "off"), HomePolicy.availableHvacModes(heatOnly))
        assertEquals("heat", HomePolicy.effectiveHvacMode(heatOnly, "cool"))
        assertEquals("off", HomePolicy.effectiveHvacMode(heatOnly, "off"))
        val changedDevice = heatOnly.copy(state = "off", attributes = JSONObject().put("hvac_modes", JSONArray(listOf("off", "dry"))))
        assertEquals("off", HomePolicy.effectiveHvacMode(changedDevice, "heat"))
        assertEquals("off", HomePolicy.effectiveHvacMode(changedDevice, "unsupported"))
        assertEquals("dry", HomePolicy.effectiveHvacMode(changedDevice, "dry"))
        val unknownState = changedDevice.copy(state = "unknown",
            attributes = JSONObject().put("hvac_modes", JSONArray(listOf("dry", "off"))))
        assertEquals("dry", HomePolicy.effectiveHvacMode(unknownState, "unsupported"))
        assertEquals("", HomePolicy.effectiveHvacMode(entity(), "cool"))
    }
    @Test fun heatCoolUsesRangeWithActualBoundsAndStep() {
        val e = entity().copy(state = "heat_cool")
        val action = HomePolicy.action(e, "set_temperature", JSONObject().put("target_temp_low", 23).put("target_temp_high", 24), services)
        assertTrue(action.matches(e.copy(attributes = JSONObject(e.attributes.toString()).put("target_temp_low", 23).put("target_temp_high", 24))))
        rejects { HomePolicy.action(e, "set_temperature", JSONObject().put("temperature", 23), services) }
        rejects { HomePolicy.action(e, "set_temperature", JSONObject().put("target_temp_low", 24).put("target_temp_high", 23), services) }
        rejects { HomePolicy.action(e, "set_temperature", JSONObject().put("target_temp_low", 23.2).put("target_temp_high", 24), services) }
    }
    @Test fun humidityIsBoundedAndCheckedOnReadback() {
        val action = HomePolicy.action(entity(), "set_humidity", JSONObject().put("humidity", 50), services)
        assertTrue(action.matches(entity()))
        rejects { HomePolicy.action(entity(), "set_humidity", JSONObject().put("humidity", 99), services) }
    }
}
