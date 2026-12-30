package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import java.util.UUID

data class ConversationRoute(val connectionId: String, val modelId: String, val control: Boolean)

/** Complete pending protocol pairs without inventing a successful or unexecuted phone action. */
object SessionHistory {
    /** Modern chat identity is independent of its current model; key parsing is migration only. */
    fun route(state: StoredState, key: String): ConversationRoute? = state.conversationRoutes[key] ?: route(key)
    fun belongsToConnection(state: StoredState, key: String, connectionId: String): Boolean = route(state, key)?.connectionId == connectionId
    fun canonicalKey(key: String): String = if (key.startsWith("archive::") || key.startsWith("conversation::")) key.substringAfter("::").substringAfter("::") else key
    fun belongsToConnection(key: String, connectionId: String): Boolean = canonicalKey(key).startsWith("$connectionId::")
    fun key(connectionId: String, modelId: String, control: Boolean): String =
        "$connectionId::$modelId::${if (control) "control" else "chat"}"
    fun newKey(route: ConversationRoute, id: String = UUID.randomUUID().toString()): String =
        "conversation::$id::${key(route.connectionId, route.modelId, route.control)}"
    fun route(key: String): ConversationRoute? {
        val canonical = canonicalKey(key)
        if (!canonical.contains("::")) return null
        val connection = canonical.substringBefore("::")
        val tail = canonical.substringAfter("::")
        val mode = if (tail.contains("::")) tail.substringAfterLast("::") else ""
        // Earliest releases used connection::model with no tool-mode suffix; read as text chat.
        val model = if (mode in setOf("chat", "control")) tail.substringBeforeLast("::") else tail
        if (connection.isBlank() || model.isBlank()) return null
        return ConversationRoute(connection, model, mode == "control")
    }
    fun legacyTimestamp(key: String): Long? = if (key.startsWith("archive::")) key.substringAfter("archive::").substringBefore("::").toLongOrNull()?.takeIf { it >= 0 } else null

    fun closePending(turns: List<Turn>): List<Turn> {
        val pending = linkedSetOf<String>()
        turns.forEach { turn ->
            turn.toolCalls.forEach { pending.add(it.id) }
            if (turn.role == "tool") pending.remove(turn.toolCallId)
        }
        return turns + pending.map { id ->
            Turn("tool", JSONObject().put("ok", false).put("code", "result_unavailable")
                .put("message", "此调用没有已记录的执行结果；可能尚未执行，也可能已生效。继续前必须重新读取界面，不能直接重复动作。")
                .toString(), toolCallId = id)
        }
    }
}
