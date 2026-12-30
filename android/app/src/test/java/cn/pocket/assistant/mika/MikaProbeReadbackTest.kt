package cn.pocket.assistant.mika

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MikaProbeReadbackTest {
    private val target = "com.example.fixture"
    private fun observation() = JSONObject().put("ok", true).put("currentApp", target)
        .put("snapshotId", "fixture-snapshot").put("elements", JSONArray().put(JSONObject().put("name", "测试按钮")))

    @Test fun stableTargetIsVerifiedOnlyAsOpenAndRead() {
        val result = MikaProbeReadback.from(target, observation())
        assertTrue(result.verified)
        assertTrue(result.summary.contains("只验证打开与读屏"))
    }

    @Test fun successFlagDoesNotVerifyUnreadableChangingProtectedOrUnidentifiedPages() {
        val uncertain = listOf(
            observation().put("ok", false),
            observation().put("currentApp", "com.example.other"),
            observation().put("captureError", "frame_black"),
            observation().put("protected", true),
            observation().put("readable", false),
            observation().put("screenChangedDuringRead", true),
            observation().put("snapshotId", ""),
            observation().put("elements", JSONArray()),
        )
        uncertain.forEach { assertFalse(it.toString(), MikaProbeReadback.from(target, it).verified) }
    }

    @Test fun nestedReadbackKeepsTheSameVerificationChecks() {
        assertTrue(MikaProbeReadback.from(target, JSONObject().put("ok", true).put("screen", observation())).verified)
        assertFalse(MikaProbeReadback.from(target, JSONObject().put("ok", true)
            .put("screen", observation().put("readable", false))).verified)
    }
}
