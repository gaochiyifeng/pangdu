package cn.pocket.assistant

import cn.pocket.assistant.tasks.TaskStep
import cn.pocket.assistant.tasks.TaskTrace
import cn.pocket.assistant.tasks.traceArgs
import cn.pocket.assistant.tasks.traceOutput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTraceCompatTest {
    @Test fun oldJsonLoadsNewFieldsWithDefaults() {
        val old = JSONObject()
            .put("id", "task-old")
            .put("startedAt", 100L)
            .put("state", "complete")
            .put("steps", JSONArray().put(JSONObject()
                .put("id", "call-old")
                .put("tool", "open_app")
                .put("state", "done")
                .put("detail", "执行完成")))

        val step = TaskTrace.fromJson(old).steps.single()

        assertEquals("", step.kind)
        assertEquals("", step.args)
        assertEquals(0L, step.startedAt)
        assertEquals(0L, step.endedAt)
        assertNull(step.thumb)
        assertEquals("", step.output)
        assertEquals("", step.approval)
    }

    @Test fun extendedStepRoundTripsWithoutLosingFields() {
        val step = TaskStep("call-1", "open_app", "done", "已打开", "phone", "{\"package_name\":\"com.example\"}",
            110L, 130L, "thumb.jpg", "{\"ok\":true}", "allowed")
        val original = TaskTrace("task-1", 100L, "complete", 2, listOf(step), listOf("记录"), 140L)

        assertEquals(original, TaskTrace.fromJson(original.toJson()))
    }

    @Test fun sensitiveArgumentNamesAndNestedValuesAreRedacted() {
        val summary = traceArgs("web_fetch", JSONObject()
            .put("url", "https://example.com")
            .put("api_token", "secret-token")
            .put("options", JSONObject().put("pinCode", "123456").put("label", "公开"))
            .toString())

        assertTrue(summary.contains("https://example.com"))
        assertTrue(summary.contains("公开"))
        assertFalse(summary.contains("secret-token"))
        assertFalse(summary.contains("123456"))
        assertTrue(summary.contains("••••"))
    }

    @Test fun passwordInputTextIsRedactedAndSummariesAreBounded() {
        val summary = traceArgs("background_input_text", JSONObject()
            .put("target_password", true)
            .put("text", "do-not-store")
            .put("description", "x".repeat(400))
            .toString())

        assertFalse(summary.contains("do-not-store"))
        assertTrue(summary.contains("••••"))
        assertTrue(summary.length <= 200)
        assertEquals(2000, traceOutput("x".repeat(3000)).length)
    }
}
