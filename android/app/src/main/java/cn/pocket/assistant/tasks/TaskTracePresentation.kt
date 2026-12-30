package cn.pocket.assistant.tasks

/** A finished chat records the status at the time of the receipt. It never authorizes or polls a PC. */
internal val TaskTrace.receiptState: String
    get() {
        if (state != "complete") return state
        val requests = steps.filter { it.computerRequest }
        return when {
            requests.any { it.state == "waiting_user" } -> "waiting_user"
            requests.any { it.state == "pc_running" } -> "pc_running"
            requests.any { it.state == "failed" } -> "failed"
            requests.any { it.state == "unknown" } -> "unknown"
            else -> state
        }
    }

internal val TaskTrace.computerReceiptLabel: String?
    get() = if (state != "complete") null else when (receiptState) {
        "waiting_user" -> "电脑请求 · 当时待确认"
        "pc_running" -> "电脑任务 · 当时执行中"
        "failed" -> "电脑请求未完成"
        "unknown" -> "电脑任务待核实"
        else -> null
    }

data class TaskStepGroup(
    val title: String,
    val kind: String,
    val steps: List<TaskStep>
) {
    val state: String get() = when {
        steps.any { it.approval == "waiting" || it.state == "waiting_user" } -> "waiting_user"
        steps.any { it.state == "running" || it.state == "pc_running" } -> "running"
        steps.any { it.state == "failed" } -> "failed"
        steps.any { it.state == "unknown" } -> "unknown"
        steps.all { it.state == "skipped" } -> "skipped"
        else -> "done"
    }

    fun durationMillis(now: Long): Long {
        val start = steps.map { it.startedAt }.filter { it > 0 }.minOrNull() ?: return 0
        val finished = steps.map { it.endedAt }.filter { it > 0 }.maxOrNull()
            ?: if (state in setOf("running", "waiting_user")) now else start
        return (finished - start).coerceAtLeast(0)
    }
}

/** Removes an internal tool-loader receipt and groups only adjacent equivalent user-facing steps. */
fun traceStepGroups(steps: List<TaskStep>): List<TaskStepGroup> {
    val visible = steps.filterIndexed { index, step ->
        step.tool != "load_tool_group" || step.state != "done" || index == steps.lastIndex
    }.ifEmpty { steps }
    return visible.fold(mutableListOf<TaskStepGroup>()) { groups, step ->
        val title = step.title
        val kind = step.displayKind
        val previous = groups.lastOrNull()
        if (previous != null && previous.title == title && previous.kind == kind) {
            groups[groups.lastIndex] = previous.copy(steps = previous.steps + step)
        } else groups += TaskStepGroup(title, kind, listOf(step))
        groups
    }
}

fun traceSummary(trace: TaskTrace, now: Long = System.currentTimeMillis()): String {
    val groups = traceStepGroups(trace.steps)
    val done = trace.steps.count { it.state == "done" }
    val pending = trace.steps.count { it.state == "unknown" || it.state == "waiting_user" || it.approval == "waiting" }
    val elapsed = formatTraceDuration(((trace.finishedAt ?: now) - trace.startedAt).coerceAtLeast(0))
    trace.computerReceiptLabel?.let { return "$it · $elapsed" }
    val suffix = buildString {
        append(" · "); append(elapsed)
        if (pending > 0) { append(" · "); append(pending); append(" 项待确认") }
    }
    return when (trace.state) {
        "queued", "waiting_resource" -> "等待控制通道$suffix"
        "waiting_user" -> "等待你处理 · $done 项完成$suffix"
        "paused", "pausing" -> "已暂停 · $done 项完成$suffix"
        "complete" -> "完成 ${trace.steps.size} 步$suffix"
        "stopped" -> "已停止 · 完成 $done 项$suffix"
        "failed" -> "未完成 · $done 项完成$suffix"
        "interrupted" -> "上次任务已中断$suffix"
        else -> {
            val current = groups.asReversed().firstOrNull { it.state in setOf("running", "waiting_user") }
                ?: groups.lastOrNull()
            "${current?.title ?: "正在处理"}$suffix"
        }
    }
}

fun formatTraceDuration(milliseconds: Long): String {
    val seconds = (milliseconds.coerceAtLeast(0) / 1000).coerceAtLeast(0)
    return if (seconds < 60) "${seconds}秒" else "${seconds / 60}分${seconds % 60}秒"
}
