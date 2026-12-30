package cn.pocket.assistant.pc

internal data class AgentEvent(
    val id: String,
    val title: String,
    val status: String,
    val path: String = "",
    val before: String = "",
    val after: String = ""
) {
    val hasDiff: Boolean get() = before.isNotEmpty() || after.isNotEmpty()
    val statusLabel: String get() = when (status.lowercase()) {
        "pending", "queued" -> "等待中"
        "in_progress", "running" -> "执行中"
        "completed", "done", "success" -> "已完成"
        "failed", "error" -> "失败"
        "cancelled", "canceled", "stopped" -> "已停止"
        "skipped" -> "已跳过"
        else -> "状态未知"
    }
}
