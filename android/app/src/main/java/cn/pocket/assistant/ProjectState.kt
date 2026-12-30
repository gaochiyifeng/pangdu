package cn.pocket.assistant

import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/** Local labels only: projects contain no API configuration, secrets, tool permissions or prompt. */
object ProjectState {
    const val ALL = "all"
    const val UNCLASSIFIED = "unclassified"
    const val MAX_NAME = 40
    const val MAX_PROJECTS = 100
    private fun normalized(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).replace(Regex(" +"), " ")
    private fun nameKey(value: String) = normalized(value).lowercase(Locale.ROOT)
    private fun validId(id: String) = id !in setOf(ALL, UNCLASSIFIED) && id.matches(Regex("[A-Za-z0-9_-]{1,80}"))
    fun validateName(state: StoredState, value: String, exceptId: String? = null): String {
        require(value.none(Char::isISOControl)) { "项目名称不能包含换行或控制字符。" }
        val name = normalized(value)
        require(name.length in 1..MAX_NAME) { "项目名称需为 1 到 $MAX_NAME 字。" }
        require(state.projects.none { it.id != exceptId && nameKey(it.name) == nameKey(name) }) { "已有同名项目，请换一个名称。" }
        return name
    }
    fun create(state: StoredState, name: String, id: String = "p_" + UUID.randomUUID()): StoredState {
        require(state.projects.size < MAX_PROJECTS) { "本机最多建立 $MAX_PROJECTS 个项目。" }
        require(validId(id) && state.projects.none { it.id == id }) { "项目标识已存在或无效。" }
        val item = LocalProject(id, validateName(state, name))
        return state.copy(projects = state.projects + item, selectedProjectFilter = id)
    }
    fun rename(state: StoredState, id: String, name: String): StoredState {
        require(state.projects.any { it.id == id }) { "项目已不存在。" }
        val clean = validateName(state, name, id)
        return state.copy(projects = state.projects.map { if (it.id == id) it.copy(name = clean) else it })
    }
    /** Removing a project can never remove a conversation or change its archive/read-only state. */
    fun delete(state: StoredState, id: String): StoredState = state.copy(
        projects = state.projects.filterNot { it.id == id },
        conversationProjects = state.conversationProjects.filterValues { it != id },
        selectedProjectFilter = state.selectedProjectFilter.takeUnless { it == id } ?: ALL
    )
    fun select(state: StoredState, filter: String): StoredState {
        require(filter in setOf(ALL, UNCLASSIFIED) || state.projects.any { it.id == filter }) { "项目已不存在。" }
        return state.copy(selectedProjectFilter = filter)
    }
    fun move(state: StoredState, key: String, projectId: String?): StoredState {
        require(key in state.sessions) { "对话已不存在。" }
        require(projectId == null || state.projects.any { it.id == projectId }) { "目标项目已不存在。" }
        return state.copy(conversationProjects = if (projectId == null) state.conversationProjects - key else state.conversationProjects + (key to projectId))
    }
    fun projectFor(state: StoredState, key: String?): LocalProject? = key?.let { state.conversationProjects[it] }?.let { id -> state.projects.firstOrNull { it.id == id } }
    fun defaultProject(state: StoredState): LocalProject? = when (state.selectedProjectFilter) {
        UNCLASSIFIED -> null
        ALL -> projectFor(state, state.activeConversationKey)
        else -> state.projects.firstOrNull { it.id == state.selectedProjectFilter }
    }
    fun routeScope(state: StoredState): String = if (state.selectedProjectFilter == ALL && state.activeConversationKey != null)
        projectFor(state, state.activeConversationKey)?.id ?: UNCLASSIFIED else state.selectedProjectFilter
    fun matches(state: StoredState, key: String, filter: String = state.selectedProjectFilter): Boolean = when (filter) {
        ALL -> true
        UNCLASSIFIED -> projectFor(state, key) == null
        else -> projectFor(state, key)?.id == filter
    }
    fun filterLabel(state: StoredState): String = when (state.selectedProjectFilter) {
        ALL -> "所有对话"
        UNCLASSIFIED -> "未分类"
        else -> state.projects.firstOrNull { it.id == state.selectedProjectFilter }?.name ?: "所有对话"
    }
    fun migrate(state: StoredState): StoredState {
        val ids = mutableSetOf<String>(); val names = mutableSetOf<String>()
        val projects = state.projects.filter { validId(it.id) && ids.add(it.id) }.take(MAX_PROJECTS).map { item ->
            val raw = normalized(item.name.filterNot(Char::isISOControl)).take(MAX_NAME).ifBlank { "未命名项目" }
            var name = raw; var suffix = 2
            while (!names.add(nameKey(name))) { val tail = " (${suffix++})"; name = raw.take(MAX_NAME - tail.length) + tail }
            item.copy(name = name)
        }
        val valid = projects.map { it.id }.toSet()
        return state.copy(projects = projects, conversationProjects = state.conversationProjects.filter { (key, id) -> key in state.sessions && id in valid },
            selectedProjectFilter = state.selectedProjectFilter.takeIf { it in valid || it in setOf(ALL, UNCLASSIFIED) } ?: ALL)
    }
}

data class ProjectActions(
    val select: (String) -> Unit = {},
    val create: (String) -> String? = { "未连接项目存储。" },
    val rename: (String, String) -> String? = { _, _ -> "未连接项目存储。" },
    val delete: (String) -> Unit = {},
    val move: (String, String?) -> Unit = { _, _ -> }
)
