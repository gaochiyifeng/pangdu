package cn.pocket.assistant.mika

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.mika.core.MikaControlRuntime
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.vision.VisionService
import org.json.JSONObject

/** Converts only the wire format; the existing Pangdu loop retains models, billing and chats. */
class PangduPhoneRuntime(
    taskId: String,
    conversationId: String,
    goal: String,
    ownPackage: String,
    screen: ScreenPort,
    visionEnabled: Boolean = false,
    callbacks: MikaControlRuntime.Callbacks,
    vision: VisionService? = null,
) : AutoCloseable {
    private val core = MikaControlRuntime(taskId, conversationId, goal, ownPackage, screen, visionEnabled, callbacks, vision)

    fun tools(): List<ToolSpec> = core.tools().map { ToolSpec(it.name, it.description, JSONObject(it.parametersJsonSchema)) }
    fun handles(name: String): Boolean = core.handles(name)
    fun prompt(): String = core.prompt()
    fun updateVisibleObservations(toolResults: List<String>) = core.updateVisibleObservations(toolResults)
    suspend fun execute(call: ToolCall, step: Int): MikaControlRuntime.Result = core.execute(call.id, call.name, call.arguments, step)
    fun cancel() = core.cancel()
    override fun close() = core.close()
}
