package cn.pocket.assistant.background

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackgroundAvailabilityTest {
    private fun config() = JSONObject().put("version", 2).put("token", "a".repeat(43))
        .put("appUid", 10123).put("appPackage", "cn.pocket.assistant").put("appApk", "/current/base.apk")
        .put("allowedPackages", JSONArray(listOf("com.example.remote")))
    private fun state(config: JSONObject?, alive: Boolean) = BackgroundAvailability.evaluate(config, 10123, "cn.pocket.assistant", "/current/base.apk", alive)

    @Test fun activationFileWithoutLiveHelperIsNotReady() {
        val result = state(config(), false)
        assertTrue(result.configured)
        assertTrue(result.installationMatches)
        assertFalse(result.readyForProbe)
        assertEquals("helper_unavailable", result.code)
        assertEquals(setOf("com.example.remote"), result.allowedPackages)
    }
    @Test fun upgradeInvalidatesOldActivationEvenIfOldBinderIsAlive() {
        val result = state(config().put("appApk", "/old/base.apk"), true)
        assertTrue(result.configured)
        assertFalse(result.installationMatches)
        assertFalse(result.connected)
        assertFalse(result.readyForProbe)
        assertEquals("invalid_activation", result.code)
    }
    @Test fun liveMatchedHelperIsReadyOnlyForFurtherCapabilityChecks() {
        assertTrue(state(config(), true).readyForProbe)
        assertFalse(state(null, false).configured)
        assertFalse(state(config().put("token", "broken"), true).readyForProbe)
    }
}
