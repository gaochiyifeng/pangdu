package cn.pocket.assistant.home

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomePolicyTest {
    private fun rejects(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) { } }
    private fun climate(extra: String = ""): HomeEntity = HomePolicy.parseEntity(JSONObject("""{"entity_id":"climate.room","state":"cool","attributes":{"supported_features":385,"temperature":26,"current_temperature":30,"min_temp":16,"max_temp":30,"hvac_modes":["off","cool","heat"]$extra}}"""))!!

    @Test fun endpointRequiresHttpsWithoutEmbeddedCredentialsOrQuery() {
        listOf("http://192.168.1.2:8123", "http://127.0.0.1:8123", "http://public.example", "https://user:password@example.com", "https://example.com?token=secret", "https://example.com/#fragment", "https://example.com\\path").forEach { value -> rejects { HomePolicy.endpoint(value) } }
        assertEquals("https://home.example.com/ha/", HomePolicy.endpoint("https://home.example.com/ha").toString())
    }
    @Test fun tokenRejectsHeadersAndWhitespace() {
        listOf("", "short", "abcdefghij\r\nInjected:x", "abcd efghijkl").forEach { token -> rejects { HomePolicy.connection("https://home.example", token) } }
    }
    @Test fun rejectsSecurityDomainsAndCompoundTargets() {
        listOf("lock.front", "alarm_control_panel.home", "script.anything", "scene.evening", "switch.one,switch.two", "all", "climate.foo/bar", "light.foo%2Fbar").forEach { assertFalse(it, HomePolicy.validEntityId(it)) }
        assertTrue(HomePolicy.validEntityId("media_player.living_room"))
    }
    @Test fun excludesUnapprovedServiceDomainsAndServices() {
        val value = HomePolicy.parseServices(JSONArray("""[{"domain":"lock","services":{"unlock":{}}},{"domain":"climate","services":{"turn_on":{},"set_temperature":{},"arbitrary":{}}},{"domain":"homeassistant","services":{"turn_on":{}}}]"""))
        assertEquals(setOf("climate.turn_on", "climate.set_temperature"), value)
    }
    @Test fun advertisedFeaturesAndServiceRegistrationBothRequired() {
        val c = climate()
        assertEquals(listOf("turn_on", "turn_off", "set_temperature"), HomePolicy.availableActions(c, setOf("climate.turn_on", "climate.turn_off", "climate.set_temperature")))
        val tv = HomeEntity("media_player.tv", "TV", "on", JSONObject().put("supported_features", 132))
        assertEquals(listOf("turn_on", "volume_set"), HomePolicy.availableActions(tv, setOf("media_player.turn_on", "media_player.turn_off", "media_player.volume_set")))
    }
    @Test fun noArbitraryDataOrTargetsMayReachService() {
        val e = climate()
        listOf("""{"temperature":26,"entity_id":"climate.other"}""", """{"temperature":26,"area_id":"home"}""", """{"temperature":"26"}""").forEach {
            rejects { HomePolicy.action(e, "set_temperature", JSONObject(it), setOf("climate.set_temperature")) }
        }
        rejects { HomePolicy.action(e, "toggle", JSONObject(), setOf("climate.toggle")) }
        rejects { HomePolicy.action(e, "turn_on", JSONObject().put("extra", true), setOf("climate.turn_on")) }
    }
    @Test fun temperatureRequiresDeviceBoundsAndSupportedMode() {
        rejects { HomePolicy.action(climate(), "set_temperature", JSONObject().put("temperature", 99), setOf("climate.set_temperature")) }
        rejects { HomePolicy.action(climate(), "set_hvac_mode", JSONObject().put("hvac_mode", "dry"), setOf("climate.set_hvac_mode")) }
        val noBounds = HomeEntity("climate.test", "test", "cool", JSONObject())
        rejects { HomePolicy.action(noBounds, "set_temperature", JSONObject().put("temperature", 26), setOf("climate.set_temperature")) }
        val action = HomePolicy.action(climate(), "set_hvac_mode", JSONObject().put("hvac_mode", "heat"), setOf("climate.set_hvac_mode"))
        assertEquals("climate.room", action.data.getString("entity_id"))
    }
    @Test fun temperatureVerificationUsesTargetNotRoomTemperature() {
        val action = HomePolicy.action(climate(), "set_temperature", JSONObject().put("temperature", 26), setOf("climate.set_temperature"))
        assertTrue(action.matches(climate()))
        assertFalse(action.copy(data = JSONObject().put("temperature", 30)).matches(climate()))
        assertFalse(action.matches(climate().copy(state = "unavailable")))
    }
    @Test fun volumeRequiresNumbersInRangeAndMuteRequiresBoolean() {
        val tv = HomeEntity("media_player.tv", "TV", "on", JSONObject().put("supported_features", 12))
        rejects { HomePolicy.action(tv, "volume_set", JSONObject().put("volume_level", 20), setOf("media_player.volume_set")) }
        rejects { HomePolicy.action(tv, "volume_mute", JSONObject().put("is_volume_muted", "true"), setOf("media_player.volume_mute")) }
        val action = HomePolicy.action(tv, "volume_set", JSONObject().put("volume_level", 0.2), setOf("media_player.volume_set"))
        assertFalse(action.matches(tv))
        assertTrue(action.matches(tv.copy(attributes = JSONObject().put("volume_level", 0.2))))
    }
    @Test fun stateFilteringDoesNotExposeArbitraryAttributesToModels() {
        val raw = JSONObject("""{"entity_id":"switch.test","state":"on","attributes":{"friendly_name":"Test","token":"secret","media_content_id":"private-url"}}""")
        val entity = HomePolicy.parseEntity(raw)!!
        assertFalse(entity.publicJson().toString().contains("secret"))
        assertFalse(entity.publicJson().toString().contains("private-url"))
    }
}
