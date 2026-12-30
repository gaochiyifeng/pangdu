package cn.pocket.assistant.mika.core

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionOutcome
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.action.execution
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.gate.ConfirmationGate
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.Outcome
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.vision.VisionService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * One live phone task, hosted by Pangdu's existing model loop. All actions (including
 * phone_run children) enter the unmodified Mika ActionExecutor; no ActionPass is forged.
 * The supplied ScreenPort must enforce Pangdu's live read/act/write app grants.
 */
class MikaControlRuntime(
    taskId: String,
    conversationId: String,
    goal: String,
    ownPackage: String,
    screen: ScreenPort,
    visionEnabled: Boolean = false,
    private val callbacks: Callbacks,
    vision: VisionService? = null,
) : AutoCloseable {
    interface Callbacks {
        /** Pause/stop checkpoint, also reached between composite actions. */
        suspend fun checkpoint()
        fun onEvent(event: Event) {}
        fun onClose() {}
    }

    data class Event(
        val kind: String,
        val tool: String?,
        val callId: String?,
        val step: Int?,
        val json: String,
        val durationMs: Long = 0,
    )

    data class Result(
        val json: String,
        val images: List<ByteArray> = emptyList(),
        val outcome: Interaction? = null,
        /** Null means unverified. It must never be changed to a success boolean. */
        val changed: Boolean? = null,
        val stopped: Boolean = false,
    )

    sealed interface Interaction {
        data class Failure(val message: String, val code: String, val recoverable: Boolean) : Interaction
        data class Takeover(val reason: String, val message: String, val item: String?, val amount: String?, val address: String?) : Interaction
        data class Input(val prompt: String, val options: List<String>?) : Interaction
        data class Confirmation(val action: String, val target: String, val content: String, val app: String, val amount: String?) : Interaction
    }

    private val stopped = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lock = Mutex()
    @Volatile private var activeJob: Job? = null
    private val guards = OperationGuards(stepBudget = null)
    // No caller can grant payment or turn autonomous on through this adapter.
    private val confirmations = ConfirmationGate()
    private val dispatcher = toolDispatcher(
        screen = screen,
        visionEnabled = visionEnabled,
        vision = vision,
        recordFrames = false,
        stableRefs = true,
        inlineScreen = true,
        adaptiveVision = visionEnabled,
        deepLinks = true,
        runSpec = RunSpec(RunId(taskId), goal, conversationId, capabilities = setOf("phone")),
    ).also { it.expand("phone") }
    private val offered = dispatcher.offeredNow().filter { it.name in ALLOWED_TOOLS }
    private val offeredNames = offered.mapTo(hashSetOf()) { it.name }
    private val executor = ActionExecutor(
        tools = dispatcher,
        guards = guards,
        confirmations = confirmations,
        gate = ::checkpoint,
        recorder = ActionRecorder(object : RunSink {
            override fun event(e: RunEvent) {
                val mapped = when (e) {
                    is RunEvent.ToolResult -> Event("tool_result", e.tool, e.callId, e.step, e.resultJson, e.durationMs)
                    is RunEvent.Confirmation -> Event("confirmation", null, null, null,
                        buildJsonObject { put("action", e.action); put("decision", e.decision); put("target", e.target) }.toString())
                    is RunEvent.Approval -> Event("approval", e.tool, null, e.step,
                        buildJsonObject { put("action", e.action); put("decision", e.decision); put("payment", e.payment) }.toString())
                    else -> null
                }
                mapped?.let(callbacks::onEvent)
            }
        }),
        approvals = ApprovalSettings.ASK,
        selfPackage = ownPackage,
        autonomous = false,
    )

    fun tools(): List<ToolSpec> = offered
    fun handles(name: String): Boolean = name in offeredNames

    fun prompt(): String = (dispatcher.promptSections(offered) + listOf(
        "手机操作使用 phone_* 工具。先观察并定位，再执行，再核对结果；工具说 unknown、未核实或失败时不能声称已完成。",
        "phone_run 的每一步均受用户在胖嘟设置的应用授权约束。付款始终交给用户亲手完成，不能请求模型代付。",
        "这些工具控制独立任务屏；若工具报告需要主屏或用户接管，应停止并向用户说明，不能擅自转到主屏。",
    )).joinToString("\n\n")

    /** Call with the exact tool-result messages that survived context compression. */
    fun updateVisibleObservations(toolResults: List<String>) {
        dispatcher.setVisibleObservations(visibleSnapshotIds(toolResults))
    }

    suspend fun execute(id: String, name: String, arguments: String, step: Int): Result = lock.withLock {
        checkpoint()
        if (name !in offeredNames) return@withLock rejected("tool_not_available", "该手机工具未启用或不允许经此入口执行。")
        coroutineScope {
            activeJob = currentCoroutineContext()[Job]
            try {
                checkpoint()
                val outcome = executor.run(Part.ToolCall(id, name, arguments), Origin.Model(step))
                val execution = outcome.execution()
                val content = if (outcome is ActionOutcome.Ran) outcome.content else execution.content
                Result(
                    json = content.toString(),
                    images = execution.images,
                    outcome = interaction(execution.outcome),
                    changed = execution.changed,
                    stopped = guards.stop != null || outcome is ActionOutcome.Cancelled,
                )
            } finally {
                activeJob = null
            }
        }
    }

    private suspend fun checkpoint() {
        if (stopped.get()) throw CancellationException("手机任务已停止")
        currentCoroutineContext().ensureActive()
        callbacks.checkpoint()
        if (stopped.get()) throw CancellationException("手机任务已停止")
        currentCoroutineContext().ensureActive()
    }

    /** Stops this runtime only; independent conversations retain their own runtime. */
    fun cancel() {
        stopped.set(true)
        activeJob?.cancel(CancellationException("用户停止手机任务"))
    }

    override fun close() {
        cancel()
        if (closed.compareAndSet(false, true)) {
            confirmations.reset()
            callbacks.onClose()
        }
    }

    companion object {
        // Explicit list: new upstream tools cannot silently inherit phone permission.
        // System shell belongs to Pangdu's separately authorized execution environment.
        private val ALLOWED_TOOLS = setOf(
            "phone_observe", "phone_list_elements", "phone_screenshot", "phone_describe", "phone_find_visually",
            "phone_tap", "phone_scroll", "phone_swipe", "phone_type_text", "phone_clear_text", "phone_back",
            "phone_press_key", "phone_diagnose", "phone_query", "phone_find", "phone_extract", "phone_collect",
            "phone_wait", "phone_event", "phone_dialog", "phone_gesture", "phone_set_wheel", "phone_run",
            "phone_list_apps", "phone_launch_app", "phone_app_after_task", "phone_share_text", "phone_open_link",
            "phone_set_alarm", "phone_set_timer", "phone_show_alarms", "phone_add_calendar_event",
            "hand_to_user", "ask_user", "end_not_done", "handle_obstacle",
        )

        fun visibleSnapshotIds(toolResults: List<String>): Set<String> = buildSet {
            toolResults.forEach { result ->
                val obj = try { Json.parseToJsonElement(result) as? JsonObject } catch (_: SerializationException) { null }
                    ?: return@forEach
                val shown = (obj["screen"] as? JsonObject) ?: obj.takeIf { it["elements"] is JsonArray } ?: return@forEach
                (shown["snapshotId"] as? JsonPrimitive)?.contentOrNull?.let(::add)
            }
        }

        private fun rejected(code: String, message: String) = Result(buildJsonObject {
            put("ok", false); put("executed", false); put("error", code); put("message", message); put("retryable", false)
        }.toString())

        private fun interaction(outcome: Outcome?): Interaction? = when (outcome) {
            null -> null
            is Outcome.Failure -> Interaction.Failure(outcome.message, outcome.subtype, outcome.recoverable)
            is Outcome.Takeover -> Interaction.Takeover(outcome.reason, outcome.message, outcome.item, outcome.amount, outcome.address)
            is Outcome.Input -> Interaction.Input(outcome.prompt, outcome.options)
            is Outcome.Confirm -> outcome.request.let { Interaction.Confirmation(it.action.name, it.target, it.content, it.app, it.amount) }
        }
    }
}
