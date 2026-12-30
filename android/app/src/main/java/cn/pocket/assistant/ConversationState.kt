package cn.pocket.assistant

/** Pure immutable conversation operations. A route selects credentials; a key identifies one chat. */
object ConversationState {
    fun route(state: StoredState, key: String): ConversationRoute? = SessionHistory.route(state, key)

    fun migrate(state: StoredState, control: Boolean, now: Long): StoredState {
        val organized = ProjectState.migrate(state)
        val keys = organized.sessions.keys
        val clean = organized.copy(
            activeConversationKey = organized.activeConversationKey?.takeIf { it in keys && it !in organized.archivedConversationKeys && route(organized, it) != null },
            archivedConversationKeys = organized.archivedConversationKeys.intersect(keys),
            readOnlyConversationKeys = organized.readOnlyConversationKeys.intersect(keys),
            conversationUpdatedAt = keys.associateWith { organized.conversationUpdatedAt[it]?.coerceAtLeast(0) ?: SessionHistory.legacyTimestamp(it) ?: 0L },
            conversationRoutes = organized.conversationRoutes.filterKeys { it in keys },
            conversationModelOptions = organized.conversationModelOptions.filterKeys { it in keys },
            conversationSummaries = organized.conversationSummaries.filter { (key, value) -> key in keys && value.conversationId == key },
            conversationContextStarts = organized.conversationContextStarts.filterKeys { it in keys }.mapValues { (key, start) -> start.coerceIn(0, organized.sessions[key].orEmpty().size) }
        )
        // v1 archive:: keys are historical identities, not user-requested archives.
        if (clean.activeConversationKey != null) return open(clean, clean.activeConversationKey, now)
        val connection = clean.selectedConnection?.takeIf { it.isNotBlank() } ?: return clean
        val model = clean.selectedModel?.takeIf { it.isNotBlank() } ?: return clean
        val route = ConversationRoute(connection, model, control)
        val oldCurrent = SessionHistory.key(connection, model, control)
        if (oldCurrent in clean.sessions && ConversationState.route(clean, oldCurrent) == route && oldCurrent !in clean.archivedConversationKeys && oldCurrent !in clean.readOnlyConversationKeys)
            return open(clean, oldCurrent, now)
        return activate(clean, route, now)
    }
    fun activate(state: StoredState, route: ConversationRoute, now: Long): StoredState {
        val scope = ProjectState.routeScope(state)
        val current = state.activeConversationKey?.takeIf {
            it in state.sessions && ConversationState.route(state, it) == route && it !in state.archivedConversationKeys && it !in state.readOnlyConversationKeys && ProjectState.matches(state, it, scope)
        }
        val recent = current ?: state.sessions.keys.filter {
            ConversationState.route(state, it) == route && it !in state.archivedConversationKeys && it !in state.readOnlyConversationKeys && ProjectState.matches(state, it, scope)
        }.maxWithOrNull(compareBy<String> { state.conversationUpdatedAt[it] ?: SessionHistory.legacyTimestamp(it) ?: 0L }.thenBy { it })
        return if (recent != null) open(state, recent, now) else fresh(state, route, now)
    }

    /** Explicit model/account choice changes the route of this chat, never its identity/history. */
    fun switchRoute(state: StoredState, route: ConversationRoute, now: Long): StoredState {
        require(route.connectionId.isNotBlank() && route.modelId.isNotBlank()) { "请先选择有效连接和模型。" }
        val key = state.activeConversationKey?.takeIf { it in state.sessions && it !in state.archivedConversationKeys }
            ?: return fresh(state, route, now)
        val changed = ConversationState.route(state, key) != route || key in state.readOnlyConversationKeys
        return state.copy(selectedConnection = route.connectionId, selectedModel = route.modelId,
            conversationRoutes = state.conversationRoutes + (key to route),
            conversationContextStarts = if (changed) state.conversationContextStarts + (key to state.sessions.getValue(key).size) else state.conversationContextStarts,
            readOnlyConversationKeys = state.readOnlyConversationKeys - key,
            conversationUpdatedAt = state.conversationUpdatedAt + (key to now))
    }
    fun fresh(state: StoredState, route: ConversationRoute, now: Long, id: String? = null, projectId: String? = ProjectState.defaultProject(state)?.id): StoredState {
        val key = if (id == null) SessionHistory.newKey(route) else SessionHistory.newKey(route, id)
        require(key !in state.sessions) { "对话标识已存在，未覆盖原记录。" }
        require(projectId == null || state.projects.any { it.id == projectId }) { "目标项目已不存在。" }
        return state.copy(selectedConnection = route.connectionId, selectedModel = route.modelId, activeConversationKey = key,
            sessions = state.sessions + (key to emptyList()), conversationUpdatedAt = state.conversationUpdatedAt + (key to now),
            conversationRoutes = state.conversationRoutes + (key to route), conversationContextStarts = state.conversationContextStarts + (key to 0),
            conversationProjects = if (projectId == null) state.conversationProjects else state.conversationProjects + (key to projectId))
    }
    /** Fork only the chosen transcript. Billing, traces, drafts and summaries belong to their original key. */
    fun branch(state: StoredState, key: String, index: Int, now: Long): StoredState {
        require(key !in state.readOnlyConversationKeys && key !in state.archivedConversationKeys) { "请先恢复原对话或选择可用模型。" }
        val source = state.sessions[key].orEmpty()
        require(index in source.indices) { "这条消息已更新，请重新选择。" }
        val end = source[index]
        require(end.role in setOf("user", "assistant") && !end.internalNote && end.imageDataUrl == null &&
            end.toolCalls.isEmpty()) { "请选择一条完整的聊天消息。" }
        val prefix = source.take(index + 1).map(ConversationReplay::forHistoryBoundary)
        require(SessionHistory.closePending(prefix).size == prefix.size) { "此处还有未完成的工具调用，请从完整回复创建分支。" }
        val origin = requireNotNull(route(state, key)) { "请先选择模型。" }
        val next = fresh(state, origin, now, projectId = ProjectState.projectFor(state, key)?.id)
        val child = requireNotNull(next.activeConversationKey)
        val boundary = (state.conversationContextStarts[key] ?: 0).coerceIn(0, prefix.size)
        return next.copy(
            sessions = next.sessions + (child to prefix),
            conversationContextStarts = next.conversationContextStarts + (child to boundary),
            conversationModelOptions = next.conversationModelOptions + (child to state.conversationModelOptions[key].orEmpty())
        )
    }

    internal fun rollbackRetry(current: StoredState, before: StoredState, key: String): StoredState {
        fun <T : Any> restore(map: Map<String, T>, old: Map<String, T>) =
            old[key]?.let { map + (key to it) } ?: (map - key)
        return current.copy(
            sessions = restore(current.sessions, before.sessions),
            taskRuns = restore(current.taskRuns, before.taskRuns),
            conversationSummaries = restore(current.conversationSummaries, before.conversationSummaries),
            conversationContextStarts = restore(current.conversationContextStarts, before.conversationContextStarts)
        )
    }

    /** Never re-execute a tool round or a task handoff when refreshing a text answer. */
    fun retryQuestion(turns: List<cn.pocket.assistant.core.Turn>): cn.pocket.assistant.core.Turn? {
        val answer = turns.lastOrNull() ?: return null
        if (answer.role != "assistant" || answer.internalNote || answer.toolCalls.isNotEmpty() ||
            answer.card != null || answer.imageDataUrl != null || answer.text.isBlank()) return null
        return turns.getOrNull(turns.size - 2)?.takeIf {
            it.role == "user" && !it.internalNote && it.toolCalls.isEmpty() && it.imageDataUrl == null &&
                (it.text.isNotBlank() || it.attachments.isNotEmpty())
        }
    }

    fun open(state: StoredState, key: String, now: Long): StoredState {
        require(key in state.sessions && key !in state.archivedConversationKeys) { "请先恢复这条归档对话。" }
        val route = requireNotNull(route(state, key)) { "旧会话路由无法识别，原记录已保留。" }
        return state.copy(activeConversationKey = key, selectedConnection = route.connectionId, selectedModel = route.modelId,
            conversationUpdatedAt = state.conversationUpdatedAt + (key to now))
    }
    fun archive(state: StoredState, key: String, now: Long): StoredState {
        if (key !in state.sessions) return state
        val archived = state.copy(archivedConversationKeys = state.archivedConversationKeys + key)
        if (state.activeConversationKey != key) return archived
        val route = route(state, key) ?: return archived.copy(activeConversationKey = null)
        return fresh(archived, route, now, projectId = ProjectState.projectFor(state, key)?.id)
    }
    fun restore(state: StoredState, key: String, now: Long): StoredState = if (key !in state.sessions) state else
        state.copy(archivedConversationKeys = state.archivedConversationKeys - key, conversationUpdatedAt = state.conversationUpdatedAt + (key to now))
    fun delete(state: StoredState, key: String, now: Long): StoredState {
        if (key !in state.sessions) return state
        val deleted = state.copy(sessions = state.sessions - key, archivedConversationKeys = state.archivedConversationKeys - key,
            readOnlyConversationKeys = state.readOnlyConversationKeys - key, conversationUpdatedAt = state.conversationUpdatedAt - key,
            conversationProjects = state.conversationProjects - key, taskRuns = state.taskRuns - key,
            conversationRoutes = state.conversationRoutes - key, conversationContextStarts = state.conversationContextStarts - key,
            conversationModelOptions = state.conversationModelOptions - key, conversationSummaries = state.conversationSummaries - key,
            activeConversationKey = state.activeConversationKey?.takeUnless { it == key })
        if (state.activeConversationKey != key) return deleted
        val route = route(state, key) ?: return deleted
        return fresh(deleted, route, now, projectId = ProjectState.projectFor(state, key)?.id)
    }
    fun detachConnection(state: StoredState, connectionId: String): StoredState {
        val affected = state.sessions.keys.filter { SessionHistory.belongsToConnection(state, it, connectionId) }.toSet()
        return state.copy(readOnlyConversationKeys = state.readOnlyConversationKeys + affected,
            activeConversationKey = state.activeConversationKey?.takeUnless { it in affected })
    }
    fun title(turns: List<cn.pocket.assistant.core.Turn>): String = turns.firstOrNull { it.role == "user" && it.imageDataUrl == null && (it.text.isNotBlank() || it.attachments.isNotEmpty()) }
        ?.let { if (it.text.isNotBlank()) it.text else it.attachments.joinToString("、") { ref -> ref.name } }
        ?.replace('\n', ' ')?.trim()?.take(80) ?: "未命名对话"
    fun list(state: StoredState, archived: Boolean): List<String> = state.sessions.keys.filter {
        (it in state.archivedConversationKeys) == archived && state.sessions[it].orEmpty().any { turn -> turn.role in setOf("user", "assistant") && turn.imageDataUrl == null && (turn.text.isNotBlank() || turn.attachments.isNotEmpty()) }
    }.sortedWith(compareByDescending<String> { state.conversationUpdatedAt[it] ?: SessionHistory.legacyTimestamp(it) ?: 0L }.thenBy { it })
}
