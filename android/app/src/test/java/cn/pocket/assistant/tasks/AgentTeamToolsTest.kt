package cn.pocket.assistant.tasks

import cn.pocket.assistant.core.ToolCall
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentTeamToolsTest {
    private fun call(n: Int = 3) = ToolCall("call", AgentTeamTools.NAME, "{\"tasks\":[" + (1..n).joinToString(",") { "{\"title\":\"task$it\",\"prompt\":\"Analyze supplied text\"}" } + "]}")
    @Test fun workersActuallyOverlapAndStayIsolated() = runTest {
        val started = mutableSetOf<String>(); val allStarted = CompletableDeferred<Unit>()
        val team = AgentTeamTools({ id, _, _ -> started += id; if (started.size == 3) allStarted.complete(Unit); allStarted.await(); "result:$id" })
        val result = JSONObject(team.execute(call())).getJSONArray("results")
        assertEquals(3, started.size); assertEquals(3, result.length())
        (0..2).forEach { assertEquals("result:" + result.getJSONObject(it).getString("workerId"), result.getJSONObject(it).getString("result")) }
    }
    @Test fun oneWorkerFailureDoesNotCancelSiblings() = runTest {
        val team = AgentTeamTools({ _, title, _ -> if (title == "task2") error("private detail") else "ok" })
        val result = JSONObject(team.execute(call())).getJSONArray("results")
        assertTrue(result.getJSONObject(0).getBoolean("ok")); assertFalse(result.getJSONObject(1).getBoolean("ok")); assertTrue(result.getJSONObject(2).getBoolean("ok"))
        assertFalse(result.toString().contains("private detail"))
    }
    @Test fun cancellingParentCancelsEveryChild() = runTest {
        val started = CompletableDeferred<Unit>(); var count = 0; var stopped = 0
        val team = AgentTeamTools({ _, _, _ -> count++; if (count == 3) started.complete(Unit); try { awaitCancellation() } finally { stopped++ } })
        val parent = launch { team.execute(call()) }; started.await(); parent.cancelAndJoin(); assertEquals(3, stopped)
    }
    @Test fun boundedBatchesDoNotAcceptInfiniteDelegation() = runTest {
        val team = AgentTeamTools({ _, _, _ -> "ok" }); repeat(3) { team.execute(call(1)) }
        assertEquals("analysis_budget_exhausted", JSONObject(team.execute(call(1))).getString("code"))
    }
    @Test fun rejectsTooManyWorkersBeforeStartingAny() = runTest {
        var count = 0; val team = AgentTeamTools({ _, _, _ -> count++; "ok" })
        assertEquals("invalid_analysis_tasks", JSONObject(team.execute(call(4))).getString("code")); assertEquals(0, count)
    }
}
