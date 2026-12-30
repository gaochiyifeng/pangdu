package cn.pocket.assistant

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextEstimate
import cn.pocket.assistant.context.ContextOptions
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.device.DeviceTools
import cn.pocket.assistant.execution.EnhancedExecutionTools
import cn.pocket.assistant.home.HomeTools
import cn.pocket.assistant.integrations.MessageTools
import cn.pocket.assistant.tasks.AgentTeamTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Offline measurements of the current estimator, NOT tokenizer/billing verification.
 * Uses the test APK's private context; does not open MainActivity, read user history,
 * enable permissions, execute tools, connect ADB, or contact a model/provider.
 */
class ContextOverheadAuditInstrumentedTest {
    @Test fun measureBuiltInSchemaBaselineWithoutNetworkOrActions() {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk")))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // An instrumentation APK may not have its own Application instance.
        // Keep every constructor within the test APK's storage namespace.
        val isolated = object : ContextWrapper(instrumentation.context) {
            override fun getApplicationContext(): Context = this
        }
        assertTrue(isolated.packageName.endsWith(".test"))
        val device = DeviceTools(isolated)
        val home = HomeTools(isolated).specs()
        val execution = EnhancedExecutionTools.get(isolated).specs()
        val messages = MessageTools(isolated).specs()
        val agents = AgentTeamTools.specs()
        val noVision = device.specs(includeVision = false)
        val vision = device.specs(includeVision = true)
        val parts = linkedMapOf("device_no_vision" to noVision, "device_with_vision" to vision,
            "home" to home, "execution" to execution, "messages" to messages, "delegation" to agents)
        fun prompt(name: String) = AssistantViewModel::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(null) as String
        }
        val question = "帮我把空调调到24度。"
        val turns = listOf(Turn("user", question))
        val connection = Connection("offline-audit", "audit", "offline audit", "https://invalid.example", "", Protocol.CHAT_COMPLETIONS)
        val model = ModelInfo("offline-audit-model", "offline audit model", contextWindow = 1_000_000)
        fun measure(name: String, system: String, tools: List<ToolSpec>): JSONObject {
            val plan = ContextBudget.resolve(connection, model, ContextOptions(), system, tools)
            val estimated = plan.estimatedTotalInput(turns)
            assertTrue(plan.blockedReason == null)
            assertEquals(plan.fixedInputReserve + ContextEstimate.turns(turns), estimated)
            return JSONObject().put("scenario", name).put("tool_count", tools.size)
                .put("question_utf8_bytes", ContextEstimate.text(question))
                .put("history_estimate", ContextEstimate.turns(turns)).put("system_reserve", plan.systemReserve)
                .put("tools_reserve", plan.toolsReserve).put("protocol_reserve", plan.protocolReserve)
                .put("total_input_estimate", estimated).put("tools_share_percent", plan.toolsReserve * 100.0 / estimated)
                .put("context_window", plan.contextWindow).put("displayed_input_budget", plan.contextWindow - plan.outputReserve - plan.safetyReserve)
                .put("history_compaction_trigger", plan.compactionThreshold)
        }
        val result = JSONObject().put("version", BuildConfig.VERSION_NAME)
            .put("measurement", "production UTF-8 byte-based conservative estimator; not real tokens or a billed request")
            .put("scope", "built-in tools with fresh test-package defaults; no configured MCP/skills, personal memory or enabled background-display bridge")
            .put("question_codepoints", question.codePointCount(0, question.length))
            .put("groups", JSONArray(parts.map { (name, tools) -> JSONObject().put("name", name)
                .put("count", tools.size).put("estimated_reserve", ContextEstimate.tools(tools)) }))
            .put("scenarios", JSONArray(listOf(
                measure("plain_chat_with_delegation", prompt("CHAT_PROMPT"), agents),
                measure("control_on_demand_initial", prompt("CONTROL_PROMPT"), listOf(cn.pocket.assistant.tasks.TaskToolGroups.spec()) + agents),
                measure("control_without_vision", prompt("CONTROL_PROMPT"), noVision + home + execution + messages + agents),
                measure("control_with_vision", prompt("CONTROL_PROMPT"), vision + home + execution + messages + agents)
            )))
        instrumentation.sendStatus(0, Bundle().apply { putString("context_overhead_audit", result.toString()) })
    }
}
