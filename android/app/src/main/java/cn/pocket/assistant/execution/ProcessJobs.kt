package cn.pocket.assistant.execution

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Every command owns a process and output buffers; stopping one never closes a shared shell. */
class ProcessJobs(private val shell: String = "/system/bin/sh") : AutoCloseable {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val workers = Executors.newCachedThreadPool { Thread(it, "pangdu-exec").apply { isDaemon = true } }
    private class Job(val id: String, val process: Process, val started: Long) {
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        @Volatile var pid = 0
        @Volatile var exit: Int? = null
        @Volatile var stopped = false
        @Volatile var timedOut = false
        @Volatile var truncated = false
    }

    @Synchronized fun start(command: String, directory: File, timeoutMs: Long): JSONObject {
        require(command.isNotBlank() && command.length <= 16_384 && '\u0000' !in command) { "命令为空或超过16KB。" }
        require(directory.isDirectory) { "工作目录不存在。" }
        require(jobs.values.count { it.exit == null } < 4) { "已有4个终端任务，请稍后重试。" }
        jobs.values.filter { it.exit != null }.sortedBy { it.started }.dropLast(20).forEach { jobs.remove(it.id) }
        // First line is the owned process identity; user output starts afterwards.
        val builder = ProcessBuilder(shell, "-c", "printf '%s\\n' \"\$\$\"; exec \"\$1\" -c \"\$2\"", "pangdu", shell, command)
            .directory(directory)
        builder.environment().apply { remove("LD_PRELOAD"); put("PATH", if (shell.startsWith("/system")) "/system/bin:/system/xbin" else "/usr/bin:/bin") }
        val job = Job(UUID.randomUUID().toString(), builder.start(), System.currentTimeMillis())
        val stdoutReader = job.process.inputStream.bufferedReader()
        job.pid = stdoutReader.readLine()?.toIntOrNull() ?: 0
        check(job.pid > 1) { job.process.destroyForcibly(); "无法确认任务进程身份。" }
        jobs[job.id] = job
        val out = workers.submit {
            stdoutReader.use { reader ->
                val buffer = CharArray(2048)
                while (true) { val n = reader.read(buffer); if (n < 0) break; append(job, job.stdout, buffer.concatToString(0, n), 48_000) }
            }
        }
        val err = workers.submit { pump(job, job.process.errorStream, job.stderr, 16_000) }
        workers.submit {
            try {
                if (!job.process.waitFor(timeoutMs.coerceIn(1_000, 300_000), TimeUnit.MILLISECONDS)) {
                    job.timedOut = true; terminate(job)
                }
                job.process.waitFor(2, TimeUnit.SECONDS)
                runCatching { out.get(2, TimeUnit.SECONDS) }; runCatching { err.get(2, TimeUnit.SECONDS) }
                job.exit = runCatching { job.process.exitValue() }.getOrDefault(-1)
            } catch (_: Exception) { terminate(job); job.exit = -1 }
        }
        return snapshot(job)
    }

    fun status(id: String): JSONObject = snapshot(jobs[id] ?: error("终端任务不存在或记录已过期。"))
    fun cancel(id: String): JSONObject {
        val job = jobs[id] ?: error("终端任务不存在。")
        if (job.exit == null) { job.stopped = true; terminate(job) }
        return snapshot(job)
    }
    private fun append(job: Job, target: StringBuilder, text: String, max: Int) = synchronized(job) {
        val remaining = max - target.length
        if (text.length > remaining) job.truncated = true
        if (remaining > 0) target.append(text.take(remaining))
    }
    private fun pump(job: Job, input: InputStream, target: StringBuilder, max: Int) {
        runCatching { input.reader().use { reader ->
            val buffer = CharArray(2048)
            while (true) { val n = reader.read(buffer); if (n < 0) break; append(job, target, buffer.concatToString(0, n), max) }
        } }
    }
    private fun terminate(job: Job) {
        // Capture descendants before terminating the parent. Never signal unrelated processes.
        val descendants = mutableSetOf<Int>()
        val identities = mutableMapOf<Int, String>()
        if (job.pid > 1) runCatching {
            val parents = File("/proc").listFiles().orEmpty().mapNotNull { entry ->
                val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
                val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@mapNotNull null
                val fields = stat.substringAfterLast(") ").split(' ')
                fields.getOrNull(19)?.let { identities[pid] = it }
                fields.getOrNull(1)?.toIntOrNull()?.let { pid to it }
            }.toMap()
            repeat(16) { parents.forEach { (pid, parent) -> if (parent == job.pid || parent in descendants) descendants.add(pid) } }
            if (descendants.isNotEmpty()) ProcessBuilder(listOf(shell, "-c", "kill -TERM " + descendants.joinToString(" "))).start().waitFor(1, TimeUnit.SECONDS)
        }
        job.process.destroy()
        if (!runCatching { job.process.waitFor(250, TimeUnit.MILLISECONDS) }.getOrDefault(false)) job.process.destroyForcibly()
        val remaining = descendants.filter { pid ->
            runCatching { File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ').getOrNull(19) == identities[pid] }.getOrDefault(false)
        }
        if (remaining.isNotEmpty()) runCatching { ProcessBuilder(shell, "-c", "kill -KILL " + remaining.joinToString(" ")).start().waitFor(1, TimeUnit.SECONDS) }
        runCatching { job.process.outputStream.close() }
    }
    private fun snapshot(job: Job) = synchronized(job) {
        JSONObject().put("task_id", job.id).put("running", job.exit == null).put("exit_code", job.exit ?: JSONObject.NULL)
            .put("stdout", job.stdout.toString()).put("stderr", job.stderr.toString()).put("cancelled", job.stopped)
            .put("timed_out", job.timedOut).put("output_truncated", job.truncated).put("elapsed_ms", System.currentTimeMillis() - job.started)
    }
    override fun close() { jobs.values.filter { it.exit == null }.forEach { it.stopped = true; terminate(it) }; workers.shutdownNow() }
}
