package cn.pocket.assistant.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskTracePresentationTest {
    @Test fun finishedChatDoesNotImplyCompletionOfTheComputerTask() {
        fun receipt(state: String) = TaskTrace("task", 1_000, "complete", steps = listOf(
            TaskStep("query", "pc_agent_status", state)
        ), finishedAt = 3_000)
        assertEquals("电脑请求 · 当时待确认 · 2秒", traceSummary(receipt("waiting_user")))
        assertEquals("电脑任务 · 当时执行中 · 2秒", traceSummary(receipt("pc_running")))
        assertEquals("running", traceStepGroups(receipt("pc_running").steps).single().state)
        assertEquals("电脑请求未完成 · 2秒", traceSummary(receipt("failed")))
        assertEquals("完成 1 步 · 2秒", traceSummary(receipt("done")))
        assertEquals("failed", receipt("failed").receiptState)
        assertEquals("stopped", receipt("waiting_user").copy(state = "stopped").receiptState)
    }

    @Test fun oldChatLabelsNeverRestoreApprovalForComputerProposals() {
        val original = TaskStep("proposal", "pc_run_agent", "done", approval = "waiting")
        val restored = TaskStep.fromJson(original.toJson())
        assertEquals("waiting_user", restored.state)
        assertEquals("", restored.approval)
        for (old in listOf("allowed", "denied")) {
            val corrected = TaskStep.fromJson(original.copy(approval = old).toJson())
            assertEquals("unknown", corrected.state)
            assertEquals("", corrected.approval)
        }
        assertEquals("unknown", TaskStep.fromJson(original.copy(approval = "").toJson()).state)
        val phone = original.copy(tool = "phone_tap")
        assertEquals(phone, TaskStep.fromJson(phone.toJson()))
    }

    @Test fun adjacentEquivalentStepsAreGroupedButSeparatedStepsAreNot() {
        val click = { id: String -> TaskStep(id, "phone_tap", "done", kind = "phone", args = """{"target":"继续"}""", startedAt = 1_000, endedAt = 2_000) }
        val groups = traceStepGroups(listOf(click("1"), click("2"), click("3"), TaskStep("4", "phone_observe", "done"), click("5")))

        assertEquals(3, groups.size)
        assertEquals(3, groups[0].steps.size)
        assertEquals("点击「继续」", groups[0].title)
        assertEquals(1, groups[2].steps.size)
    }

    @Test fun completedInternalLoaderIsHiddenWhenRealWorkFollows() {
        val groups = traceStepGroups(listOf(
            TaskStep("load", "load_tool_group", "done", args = """{"group":"phone"}"""),
            TaskStep("observe", "phone_observe", "done")
        ))
        assertEquals(listOf("读取屏幕"), groups.map { it.title })
    }

    @Test fun groupStatePreservesWaitingFailureAndUnknownEvidence() {
        assertEquals("waiting_user", TaskStepGroup("a", "phone", listOf(TaskStep("1", "phone_tap", "failed", approval = "waiting"))).state)
        assertEquals("failed", TaskStepGroup("a", "phone", listOf(TaskStep("1", "phone_tap", "failed"))).state)
        assertEquals("unknown", TaskStepGroup("a", "phone", listOf(TaskStep("1", "phone_tap", "unknown"))).state)
        assertEquals("skipped", TaskStepGroup("a", "phone", listOf(TaskStep("1", "phone_tap", "skipped"))).state)
    }

    @Test fun stoppedTaskSummaryShowsCompletedCount() {
        val stopped = TaskTrace("task", 1_000, "stopped", steps = listOf(
            TaskStep("1", "phone_observe", "done", startedAt = 1_000, endedAt = 2_000),
            TaskStep("2", "phone_tap", "done", startedAt = 2_000, endedAt = 3_000),
            TaskStep("3", "phone_tap", "skipped", startedAt = 3_000, endedAt = 4_000)
        ), finishedAt = 4_000)
        assertEquals("已停止 · 完成 2 项 · 3秒", traceSummary(stopped, 10_000))
    }

    @Test fun summariesAndDurationsAreStable() {
        val complete = TaskTrace("task", 1_000, "complete", steps = listOf(
            TaskStep("1", "phone_observe", "done", startedAt = 1_000, endedAt = 2_000),
            TaskStep("2", "phone_tap", "unknown", startedAt = 2_000, endedAt = 43_000)
        ), finishedAt = 43_000)
        assertEquals("完成 2 步 · 42秒 · 1 项待确认", traceSummary(complete, 99_000))
        assertEquals("1分5秒", formatTraceDuration(65_000))
    }
}
