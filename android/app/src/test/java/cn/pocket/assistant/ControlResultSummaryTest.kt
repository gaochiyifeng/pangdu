package cn.pocket.assistant

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControlResultSummaryTest {
    @Test fun volumeShowsObservedValue() {
        assertTrue(ControlResultSummary.describe("set_volume", JSONObject().put("ok", true).put("actual_percent", 33).put("verified", true)).contains("33%"))
    }
    @Test fun mismatchingVolumeReadbackDoesNotBecomeControlSuccess() {
        val text = ControlResultSummary.describe("set_volume", JSONObject().put("ok", false).put("verified", false)
            .put("actual_percent", 47).put("message", "请求50%，稳定读回47%；原因未知，不能归因本次操作。"))
        assertEquals("未完成：请求50%，稳定读回47%；原因未知，不能归因本次操作。", text)
        assertFalse(text.contains("系统限制"))
    }
    @Test fun clickAcknowledgementDoesNotClaimBusinessSuccess() {
        assertTrue(ControlResultSummary.describe("click_node", JSONObject().put("ok", true)).contains("尚未核对"))
    }
    @Test fun failurePreservesExplanationInsteadOfPrintingJson() {
        assertEquals("未完成：请授权", ControlResultSummary.describe("open_app", JSONObject().put("ok", false).put("message", "请授权")))
    }
}
