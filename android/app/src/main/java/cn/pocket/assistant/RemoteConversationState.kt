package cn.pocket.assistant

import java.util.UUID

object RemoteConversationState {
    val SUPPORTED_PLATFORMS = setOf(
        "feishu", "weixin", "telegram",
        "discord", "slack", "wecom", "dingtalk", "qq", "whatsapp", "matrix", "teams"
    )

    data class Selected(val state: StoredState, val key: String)
    fun select(state: StoredState, sourceId: String, senderId: String, route: ConversationRoute, now: Long, platformId: String = "feishu"): Selected {
        require(platformId in SUPPORTED_PLATFORMS)
        require(sourceId.isNotBlank() && senderId.isNotBlank() && '\u0000' !in sourceId && '\u0000' !in senderId)
        val identity = UUID.nameUUIDFromBytes((platformId + "\u0000" + sourceId + "\u0000" + senderId).toByteArray())
        // Legacy chats may have included local context. Keep them readable, but don't
        // replay them to the channel. A chat-only sender never gets a control transcript.
        val id = "$platformId-$identity-v2-" + if (route.control) "device" else "chat"
        val prefix = "conversation::$id-"
        val existing = state.sessions.keys.filter { it.startsWith(prefix) && it !in state.archivedConversationKeys &&
            it !in state.readOnlyConversationKeys }
            .maxByOrNull { state.conversationUpdatedAt[it] ?: 0 }
        val remote = if (existing == null) {
            var suffix = now
            while (state.sessions.keys.any { it.startsWith("$prefix$suffix::") }) suffix++
            ConversationState.fresh(state, route, now, "$id-$suffix", projectId = null)
        } else ConversationState.switchRoute(state.copy(activeConversationKey = existing), route, now)
        return Selected(remote.copy(activeConversationKey = state.activeConversationKey,
            selectedConnection = state.selectedConnection, selectedModel = state.selectedModel), requireNotNull(remote.activeConversationKey))
    }
}
