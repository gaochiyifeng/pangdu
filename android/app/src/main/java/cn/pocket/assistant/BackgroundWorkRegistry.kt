package cn.pocket.assistant

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BackgroundWorkInfo(val id: String, val title: String)

/** Local manual operations share the task foreground service without pretending to be model chats. */
object BackgroundWorkRegistry {
    private data class Work(val title: String, val cancel: () -> Unit)
    private val tasks = ConcurrentHashMap<String, Work>()
    private val _state = MutableStateFlow<List<BackgroundWorkInfo>>(emptyList())
    val state = _state.asStateFlow()
    @Synchronized private fun publish() { _state.value = tasks.map { (id, task) -> BackgroundWorkInfo(id, task.title) }.sortedBy { it.id } }
    val count get() = tasks.size
    val status get() = tasks.values.joinToString(" · ") { it.title }.take(100)
    fun contains(id: String?) = id != null && tasks.containsKey(id)

    fun start(context: Context, id: String, title: String, cancel: () -> Unit): Boolean {
        require(id.isNotBlank())
        check(tasks.putIfAbsent(id, Work(title.take(80), cancel)) == null) { "后台任务标识已存在" }
        publish()
        if (TaskService.start(context.applicationContext, id)) return true
        tasks.remove(id); publish()
        return false
    }
    fun finish(id: String) { tasks.remove(id); publish() }
    fun cancel(id: String?) { tasks[id ?: return]?.cancel?.invoke() }
    fun cancelAll() { tasks.values.toList().forEach { runCatching { it.cancel() } } }
}
