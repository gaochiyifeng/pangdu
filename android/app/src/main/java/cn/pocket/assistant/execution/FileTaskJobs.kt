package cn.pocket.assistant.execution

import cn.pocket.assistant.storage.SecureScopedFiles
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Keeps Binder calls short and forwards cancellation to the worker performing descriptor I/O. */
internal class FileTaskJobs : AutoCloseable {
    private class Work {
        @Volatile var future: Future<*>? = null
        @Volatile var result: JSONObject? = null
        @Volatile var cancelled = false
    }
    private val work = ConcurrentHashMap<String, Work>()
    private val executor = Executors.newFixedThreadPool(2) { Thread(it, "pangdu-file-job").apply { isDaemon = true } }
    @Synchronized fun start(root: String, rootKey: String, request: JSONObject): JSONObject {
        require(work.values.count { it.result == null && !it.cancelled } < 4) { "文件任务繁忙，请稍后重试。" }
        if (work.size > 30) work.entries.filter { it.value.result != null || it.value.cancelled }.take(15).forEach { work.remove(it.key) }
        val id = UUID.randomUUID().toString(); val task = Work(); work[id] = task
        task.future = executor.submit {
            task.result = try { SecureScopedFiles.execute(File(root), request, rootKey).put("ok", true) }
            catch (e: Exception) { JSONObject().put("ok", false).put("error", e.message ?: "文件操作被取消或失败").put("partial_operation_possible", task.cancelled) }
        }
        return JSONObject().put("task_id", id)
    }
    fun status(id: String): JSONObject {
        val task = work[id] ?: error("文件任务不存在。")
        return JSONObject().put("running", task.result == null && !task.cancelled).put("cancelled", task.cancelled)
            .put("result", task.result ?: JSONObject.NULL)
    }
    fun cancel(id: String): JSONObject {
        val task = work[id] ?: error("文件任务不存在。")
        task.cancelled = true; task.future?.cancel(true)
        return JSONObject().put("cancelled", true).put("partial_operation_possible", true)
    }
    override fun close() { work.keys.forEach { cancel(it) }; executor.shutdownNow() }
}
