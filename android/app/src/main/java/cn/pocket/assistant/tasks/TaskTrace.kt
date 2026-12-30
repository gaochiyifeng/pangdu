package cn.pocket.assistant.tasks

import org.json.JSONArray
import org.json.JSONObject

data class TaskStep(
    val id: String,
    val tool: String,
    val state: String = "running",
    val detail: String = "",
    val kind: String = "",
    val args: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val thumb: String? = null,
    val output: String = "",
    val approval: String = ""
) {
    val title get() = stepTitle(tool, args)
    val displayKind get() = kind.ifBlank { toolKind(tool) }
    val computerRequest get() = tool == "pc_run_agent" || tool == "pc_agent_status"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("tool", tool)
        .put("state", state)
        .put("detail", detail)
        .put("kind", kind)
        .put("args", args)
        .put("startedAt", startedAt)
        .put("endedAt", endedAt)
        .put("thumb", thumb)
        .put("output", output)
        .put("approval", approval)

    companion object {
        fun fromJson(value: JSONObject) = TaskStep(
            id = value.getString("id"),
            tool = value.getString("tool"),
            state = value.optString("state", "running"),
            detail = value.optString("detail"),
            kind = value.optString("kind"),
            args = value.optString("args"),
            startedAt = value.optLong("startedAt", 0),
            endedAt = value.optLong("endedAt", 0),
            thumb = value.optString("thumb").takeIf { value.has("thumb") && !value.isNull("thumb") && it.isNotBlank() },
            output = value.optString("output"),
            approval = value.optString("approval")
        ).let { step ->
            // Older chat buttons changed only these labels, never the actual PC request.
            when {
                !step.computerRequest -> step
                step.approval == "waiting" -> step.copy(state = "waiting_user", approval = "")
                step.approval.isNotBlank() || (step.tool == "pc_run_agent" && step.state == "done") ->
                    step.copy(state = "unknown", approval = "", detail = "旧记录无法确认电脑任务状态，请在电脑页核对。")
                else -> step
            }
        }
    }
}

data class TaskTrace(
    val id: String,
    val startedAt: Long,
    val state: String = "running",
    val replyIndex: Int? = null,
    val steps: List<TaskStep> = emptyList(),
    val notes: List<String> = emptyList(),
    val finishedAt: Long? = null
) {
    val title: String get() {
        computerReceiptLabel?.let { return it }
        val done = steps.count { it.state == "done" }
        val uncertain = steps.count { it.state == "unknown" }
        return when (state) {
            "queued", "waiting_resource" -> "等待控制通道 · 其他会话可继续"
            "waiting_user" -> "等待你处理 · $done 项完成"
            "paused" -> "已暂停 · $done 项完成"
            "pausing" -> "正在暂停…"
            "complete" -> if (steps.isEmpty()) "已完成" else "完成 $done 项" + if (uncertain > 0) " · $uncertain 项待核实" else ""
            "stopped" -> "已停止 · $done 项完成"
            "failed" -> "未完成 · 查看原因"
            "interrupted" -> "上次任务已中断"
            else -> steps.lastOrNull { it.state == "running" }?.title ?: "正在处理…"
        }
    }
    fun toJson(): JSONObject = JSONObject().put("id", id).put("startedAt", startedAt).put("state", state)
        .put("replyIndex", replyIndex).put("finishedAt", finishedAt).put("notes", JSONArray(notes))
        .put("steps", JSONArray(steps.map(TaskStep::toJson)))
    companion object {
        fun fromJson(o: JSONObject): TaskTrace {
            val steps = o.optJSONArray("steps") ?: JSONArray()
            val notes = o.optJSONArray("notes") ?: JSONArray()
            return TaskTrace(o.getString("id"), o.getLong("startedAt"), o.optString("state", "interrupted"),
                if (o.has("replyIndex") && !o.isNull("replyIndex")) o.getInt("replyIndex") else null,
                (0 until steps.length()).map { i -> TaskStep.fromJson(steps.getJSONObject(i)) },
                (0 until notes.length()).map(notes::getString),
                if (o.has("finishedAt") && !o.isNull("finishedAt")) o.getLong("finishedAt") else null)
        }
    }
}

private const val REDACTED_TRACE_VALUE = "••••"
private val sensitiveTraceKeys = listOf("password", "pin", "code", "token", "key")

/** Creates a short, display-only argument summary. It must never be used to replay a tool. */
fun traceArgs(tool: String, arguments: String): String {
    if (tool in setOf("pc_list", "pc_run_agent", "pc_agent_status")) return "电脑任务参数已隐藏"
    val source = runCatching { JSONObject(arguments) }.getOrNull()
        ?: return arguments.trim().replace(Regex("\\s+"), " ").let {
            if (sensitiveTraceKeys.any { key -> it.contains(key, ignoreCase = true) }) "参数已隐藏" else it.take(200)
        }
    val passwordInput = tool.removePrefix("background_") == "input_text" && isPasswordTarget(source)
    return redactObject(source, passwordInput).toString().replace("\\u2022", "•").take(200)
}

/** Keeps a bounded result for diagnostics while applying the same credential redaction. */
fun traceOutput(result: String): String {
    val value = runCatching { JSONObject(result) }.getOrNull()
    if (value?.optBoolean("pc_request") == true) return value.optString("message").take(200)
    return (value?.let { redactObject(it, false).toString().replace("\\u2022", "•") } ?: result).take(2000)
}

fun toolKind(name: String): String {
    val tool = name.removePrefix("background_")
    return when {
        tool.startsWith("home_") || tool.startsWith("ir_") -> "home"
        tool.startsWith("message_") -> "message"
        tool.startsWith("mcp_") -> "mcp"
        tool == "read_skill" || tool.startsWith("skill_") -> "skill"
        tool.startsWith("memory_") -> "memory"
        tool.startsWith("web_") -> "web"
        tool.startsWith("terminal_") || tool.startsWith("shell_") || tool == "execution_status" ||
            tool in setOf("run_command", "execute_command", "pc_run_command", "pc_dispatch_ai") -> "terminal"
        tool.startsWith("file_") || tool.startsWith("storage_") || tool.startsWith("directory_") ||
            tool in setOf("app_storage_stats", "pc_list_dir", "pc_read_file", "pc_write_file") -> "file"
        tool in setOf("show_card", "parcel_list", "ledger_summary", "shop_compare", "takeout_compare") -> "card_action"
        tool.startsWith("agent_") || tool.startsWith("delegate_") || tool.startsWith("pc_") -> "agent"
        tool.startsWith("phone_") || tool in setOf("get_device_info", "list_apps", "open_app", "read_screen", "capture_screen", "click_node",
            "click_point", "input_text", "scroll_node", "swipe_screen", "go_back", "go_home", "get_volume",
            "set_volume", "get_flashlight", "set_flashlight") -> "phone"
        else -> "other"
    }
}

/** A successful status lookup or creation of a proposal is not completion of the PC task. */
internal fun computerTraceOutcome(tool: String, result: JSONObject?): String? {
    if (tool != "pc_run_agent" && tool != "pc_agent_status") return null
    if (result == null || !result.optBoolean("ok")) return "failed"
    return when (result.optString("state")) {
        "waiting" -> "waiting_user"
        "running" -> "pc_running"
        "rejected", "failed" -> "failed"
        "completed" -> if (tool == "pc_agent_status") "done" else "unknown"
        else -> "unknown"
    }
}

fun traceApproval(result: JSONObject?): String {
    if (result?.optBoolean("pc_request") == true) return ""
    return when (result?.optString("code")) {
        "approval_denied", "user_denied", "app_access_user_denied" -> "denied"
        "authorization_changed_observe_again" -> "allowed"
        "approval_required", "waiting_approval" -> "waiting"
        else -> ""
    }
}

private fun isPasswordTarget(arguments: JSONObject): Boolean {
    if (listOf("password", "is_password", "password_field", "target_password", "secure")
            .any { arguments.optBoolean(it, false) }) return true
    return listOf("input_type", "target_type", "field_type")
        .any { arguments.optString(it).contains("password", ignoreCase = true) }
}

private fun redactObject(source: JSONObject, passwordInput: Boolean): JSONObject = JSONObject().also { output ->
    source.keys().forEach { key ->
        val sensitive = sensitiveTraceKeys.any { key.contains(it, ignoreCase = true) } ||
            passwordInput && key.equals("text", ignoreCase = true)
        output.put(key, if (sensitive) REDACTED_TRACE_VALUE else redactValue(source.opt(key)))
    }
}

private fun redactValue(value: Any?): Any? = when (value) {
    is JSONObject -> redactObject(value, false)
    is JSONArray -> JSONArray().also { result ->
        for (index in 0 until value.length()) result.put(redactValue(value.opt(index)))
    }
    else -> value
}

/**
 * Every tool currently registered by DeviceTools, MikaControlRuntime, HomeTools,
 * EnhancedExecutionTools, MessageTools, TaskToolGroups, AgentTeamTools and SkillRegistry.
 * Dynamic MCP names are covered by the mcp_ prefix in [stepTitle] and [toolKind].
 */
val KNOWN_TRACE_TOOLS: Set<String> = setOf(
    "get_device_info", "get_volume", "set_volume", "get_flashlight", "set_flashlight", "list_apps",
    "open_app", "read_screen", "capture_screen", "click_node", "click_point", "input_text", "scroll_node",
    "swipe_screen", "go_back", "go_home", "background_open_app", "background_read_screen",
    "background_capture_screen", "background_click_node", "background_click_point", "background_input_text",
    "background_scroll_node", "background_swipe_screen", "background_go_back",
    "phone_observe", "phone_list_elements", "phone_screenshot", "phone_describe", "phone_find_visually",
    "phone_tap", "phone_scroll", "phone_swipe", "phone_type_text", "phone_clear_text", "phone_back",
    "phone_press_key", "phone_diagnose", "phone_query", "phone_find", "phone_extract", "phone_collect",
    "phone_wait", "phone_event", "phone_dialog", "phone_gesture", "phone_set_wheel", "phone_run",
    "phone_list_apps", "phone_launch_app", "phone_app_after_task", "phone_share_text", "phone_open_link",
    "phone_set_alarm", "phone_set_timer", "phone_show_alarms", "phone_add_calendar_event",
    "hand_to_user", "ask_user", "end_not_done", "handle_obstacle",
    "execution_status", "storage_summary", "app_storage_stats", "file_list", "file_search", "file_read",
    "file_inspect", "file_write", "file_mkdir", "file_append", "file_copy", "file_move", "file_scan",
    "file_delete", "file_trash", "file_restore", "terminal_run",
    "home_list_devices", "home_list_scenes", "home_run_scene", "home_schedule_scene",
    "home_remote_capabilities", "home_control_remote", "home_get_state", "home_control",
    "ir_get_capabilities", "ir_list_commands", "ir_transmit",
    "message_list_targets", "message_send", "read_skill", "load_tool_group", "delegate_analysis", "agent_analysis"
)

/** Produces a concise, display-only title. Arguments have already been redacted by [traceArgs]. */
fun stepTitle(name: String, argsJson: String = ""): String {
    val tool = name.removePrefix("background_")
    val args = runCatching { JSONObject(argsJson.ifBlank { "{}" }) }.getOrDefault(JSONObject())
    val app = args.firstText("app_name", "app", "label", "package_name", "packageName", "package")
    val target = args.firstText("target", "target_description", "element", "label", "text_label", "node_text", "node_id", "ref")
    val device = args.firstText("device_name", "name", "entity_name", "entity_id", "device_id")
    return when {
        tool == "pc_status" -> "检查电脑在线状态与 AI 工具"
        tool == "pc_run_command" -> "电脑终端：${args.firstText("command")?.shortLabel() ?: "执行命令"}"
        tool == "pc_list_dir" -> "查看电脑目录 ${args.firstText("path")?.substringAfterLast('\\')?.shortLabel() ?: ""}".trim()
        tool == "pc_read_file" -> "读取电脑文件 ${args.firstText("path")?.substringAfterLast('\\')?.shortLabel() ?: ""}".trim()
        tool == "pc_write_file" -> "写入电脑文件 ${args.firstText("path")?.substringAfterLast('\\')?.shortLabel() ?: ""}".trim()
        tool == "pc_dispatch_ai" -> "派活给电脑 ${args.firstText("agent")?.uppercase() ?: "AI"}"
        tool == "pc_list" -> "查看已验证的电脑"
        tool == "pc_run_agent" -> "提请确认电脑任务"
        tool == "pc_agent_status" -> "查询电脑任务进度"
        tool.startsWith("mcp_") -> {
            val service = args.firstText("service", "server", "server_name", "provider")
            val remote = args.firstText("tool", "tool_name", "name")
            listOfNotNull(service, remote).joinToString(" · ").ifBlank { "MCP 工具" }
        }
        tool == "get_device_info" -> "检查手机状态"
        tool in setOf("list_apps", "phone_list_apps") -> "查找可用应用"
        tool in setOf("open_app", "phone_launch_app") -> "打开 ${app ?: "目标应用"}"
        tool == "phone_app_after_task" -> "设置任务结束后的应用状态"
        tool in setOf("read_screen", "phone_observe", "phone_list_elements") -> "读取屏幕"
        tool in setOf("capture_screen", "phone_screenshot") -> "截图"
        tool in setOf("phone_describe", "phone_find_visually") -> "识别屏幕内容"
        tool in setOf("click_node", "phone_tap") -> target?.let { "点击「${it.shortLabel()}」" }
            ?: coordinateTitle(args, "点击屏幕")
        tool == "click_point" -> coordinateTitle(args, "点击屏幕")
        tool in setOf("input_text", "phone_type_text") -> inputTitle(args)
        tool == "phone_clear_text" -> "清空输入框"
        tool in setOf("scroll_node", "swipe_screen", "phone_scroll", "phone_swipe", "phone_gesture") -> "滑动屏幕"
        tool in setOf("go_back", "phone_back") -> "返回"
        tool == "go_home" -> "回到桌面"
        tool == "phone_press_key" -> "按键 ${args.firstText("key")?.shortLabel() ?: ""}".trim()
        tool == "phone_diagnose" -> "检查屏幕状态"
        tool in setOf("phone_query", "phone_find") -> "查找界面内容"
        tool == "phone_extract" -> "提取界面信息"
        tool == "phone_collect" -> "收集界面结果"
        tool == "phone_wait" -> "等待界面稳定"
        tool == "phone_event" -> "等待手机事件"
        tool == "phone_dialog" -> "处理系统对话框"
        tool == "phone_set_wheel" -> "调节选项${target?.let { "「${it.shortLabel()}」" }.orEmpty()}"
        tool == "phone_run" -> "执行一组手机操作"
        tool == "phone_share_text" -> "分享到 ${app ?: "目标应用"}"
        tool == "phone_open_link" -> "打开链接"
        tool == "phone_set_alarm" -> "设置闹钟"
        tool == "phone_set_timer" -> "设置计时器"
        tool == "phone_show_alarms" -> "查看闹钟"
        tool == "phone_add_calendar_event" -> "添加日历事件"
        tool == "get_volume" -> "读取媒体音量"
        tool == "set_volume" -> args.firstText("percent")?.let { "设置音量为 $it%" } ?: "设置媒体音量"
        tool == "get_flashlight" -> "读取手电筒状态"
        tool == "set_flashlight" -> when (args.opt("enabled")) { true -> "打开手电筒"; false -> "关闭手电筒"; else -> "控制手电筒" }
        tool == "execution_status" -> "检查增强执行环境"
        tool == "storage_summary" -> "查看存储空间"
        tool == "app_storage_stats" -> "查看应用占用"
        tool == "file_list" -> "列出${fileLabel(args)}"
        tool == "file_search" -> "搜索文件${args.firstText("query")?.let { "「${it.shortLabel()}」" }.orEmpty()}"
        tool == "file_read" -> "读取 ${fileLabel(args)}"
        tool == "file_inspect" -> "检查 ${fileLabel(args)}"
        tool == "file_write" -> "写入 ${fileLabel(args)}"
        tool == "file_mkdir" -> "新建目录 ${fileLabel(args)}"
        tool == "file_append" -> "追加 ${fileLabel(args)}"
        tool == "file_copy" -> "复制 ${fileLabel(args)}"
        tool == "file_move" -> "移动 ${fileLabel(args)}"
        tool == "file_scan" -> "扫描文件"
        tool == "file_delete" -> "删除 ${fileLabel(args)}"
        tool == "file_trash" -> "移到回收区 ${fileLabel(args)}"
        tool == "file_restore" -> "恢复回收区文件"
        tool == "terminal_run" -> "运行 `${args.firstText("command")?.replace(Regex("\\s+"), " ")?.take(40) ?: "命令"}`"
        tool == "home_list_devices" -> "查找已配置家电"
        tool == "home_list_scenes" -> "查找家居场景"
        tool == "home_run_scene" -> "执行家居场景 ${args.firstText("scene_name", "scene_id")?.shortLabel().orEmpty()}".trim()
        tool == "home_schedule_scene" -> "安排家居场景"
        tool == "home_remote_capabilities" -> "读取 ${device ?: "遥控器"} 的可用按键"
        tool == "home_get_state" -> "读取 ${device ?: "家电"} 状态"
        tool == "home_control" -> "${device ?: "家电"} ${homeAction(args)}".trim()
        tool == "home_control_remote" -> "${device ?: "遥控器"} ${remoteAction(args)}".trim()
        tool == "ir_get_capabilities" -> "检查手机红外能力"
        tool == "ir_list_commands" -> "查找已配置红外按键"
        tool == "ir_transmit" -> "红外：${device ?: args.firstText("command", "command_id")?.shortLabel() ?: "发送按键"}"
        tool == "message_list_targets" -> "查找消息收件人"
        tool == "message_send" -> "发消息给 ${args.firstText("target_name", "recipient", "target", "target_id")?.shortLabel() ?: "收件人"}"
        tool == "read_skill" -> "读取技能「${args.firstText("name", "skill", "skill_name")?.shortLabel() ?: "已选技能"}」"
        tool == "load_tool_group" -> "准备 ${args.firstText("group") ?: "任务"} 工具"
        tool == "delegate_analysis" -> "分析助手：${firstTaskTitle(args)?.shortLabel(20) ?: "并行分析"}"
        tool == "agent_analysis" -> args.firstText("title")?.let { "分析助手：${it.shortLabel(20)}" } ?: "分析助手"
        tool == "hand_to_user" -> "等待你接管"
        tool == "ask_user" -> "等待你的回答"
        tool == "end_not_done" -> "说明未完成原因"
        tool == "handle_obstacle" -> "处理操作障碍"
        tool.startsWith("memory_") -> "整理记忆"
        tool.startsWith("web_") -> "访问网页"
        tool.startsWith("skill_") -> "使用技能"
        else -> "使用 ${name.take(36)}"
    }
}

/** Kept for persisted callers and older tests. New UI should use [stepTitle]. */
fun toolTitle(name: String): String = stepTitle(name)

private fun JSONObject.firstText(vararg keys: String): String? = keys.asSequence().mapNotNull { key ->
    when (val value = opt(key)) {
        is String -> value.takeIf { it.isNotBlank() && it != REDACTED_TRACE_VALUE }
        is Number, is Boolean -> value.toString()
        else -> null
    }
}.firstOrNull()

private fun String.shortLabel(max: Int = 32): String = trim().replace(Regex("\\s+"), " ").take(max)

private fun coordinateTitle(args: JSONObject, fallback: String): String {
    val x = args.firstText("x", "start_x", "startX")
    val y = args.firstText("y", "start_y", "startY")
    return if (x != null && y != null) "$fallback ($x,$y)" else fallback
}

private fun inputTitle(args: JSONObject): String {
    val text = args.optString("text")
    return when {
        text.isBlank() -> "输入文字"
        text.contains(REDACTED_TRACE_VALUE) -> "输入受保护内容"
        else -> "输入 ${text.length} 个字"
    }
}

private fun fileLabel(args: JSONObject): String {
    val path = args.firstText("path", "destination") ?: return "文件"
    return path.replace('\\', '/').substringAfterLast('/').ifBlank { "文件" }.shortLabel()
}

private fun firstTaskTitle(args: JSONObject): String? = args.optJSONArray("tasks")?.optJSONObject(0)?.firstText("title", "prompt")

private fun homeAction(args: JSONObject): String = when (args.firstText("service")) {
    "turn_on" -> "打开"
    "turn_off" -> "关闭"
    "set_temperature" -> args.optJSONObject("data")?.firstText("temperature")?.let { "调到 $it°" } ?: "调节温度"
    "set_hvac_mode" -> "切换模式"
    "set_fan_mode" -> "调节风速"
    "set_swing_mode" -> "调节扫风"
    "volume_set" -> "调节音量"
    "volume_mute" -> "切换静音"
    "set_percentage" -> "调节档位"
    null -> "控制"
    else -> "控制"
}

private fun remoteAction(args: JSONObject): String {
    val state = args.optJSONObject("state") ?: return "控制"
    state.firstText("command")?.let { return it.shortLabel() }
    state.firstText("temperature")?.let { return "调到 $it°" }
    return when (state.opt("power")) { true -> "打开"; false -> "关闭"; else -> "控制" }
}
