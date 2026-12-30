package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import org.json.JSONObject

// An opaque local entry point, never a cached copy of a pickup code.
internal const val LOCAL_PICKUPS_CARD = "pangdu:local-pickups"

// Earlier clients saved an entire parcel card along with the originating assistant turn.
internal fun storedChatCard(raw: String?): String? {
    if (raw == null || raw == LOCAL_PICKUPS_CARD) return raw
    val type = runCatching { JSONObject(raw).optString("type") }.getOrNull() ?: return null
    return if (type.equals("parcels", ignoreCase = true)) LOCAL_PICKUPS_CARD else raw
}

/** Keep model protocol messages out of the conversation view. Preserve original indices for branches. */
internal fun visibleChatTurns(history: List<Turn>): List<IndexedValue<Turn>> =
    history.mapIndexedNotNull { index, turn ->
        if (turn.internalNote || turn.imageDataUrl != null) return@mapIndexedNotNull null
        val shown = when {
            turn.role == "user" || (turn.role == "assistant" && turn.toolCalls.isEmpty()) -> turn
            turn.role == "tool" || turn.role == "assistant" -> {
                val card = turn.card ?: return@mapIndexedNotNull null
                Turn("tool", "", card = card)
            }
            else -> return@mapIndexedNotNull null
        }
        if (shown.text.isBlank() && shown.attachments.isEmpty() && shown.card == null) null
        else IndexedValue(index, shown)
    }
