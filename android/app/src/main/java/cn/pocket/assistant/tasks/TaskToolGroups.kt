package cn.pocket.assistant.tasks

import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** Per-task registry: descriptions are transmitted only after the model requests a capability. */
class TaskToolGroups(initial: List<ToolSpec>) {
    private val loaded = linkedMapOf<String, List<ToolSpec>>()
    private val base = initial
    val names: Set<String> get() = loaded.keys.toSet()
    fun tools(): List<ToolSpec> = (base + loaded.values.flatten()).distinctBy { it.name }
    fun add(group: String, tools: List<ToolSpec>): String {
        require(group in GROUPS) { "未知工具组" }
        loaded[group] = tools
        return JSONObject().put("ok", true).put("group", group)
            .put("tools", JSONArray(tools.map { it.name }))
            .put("message", "工具将在下一轮提供；加载不代表操作已完成，执行仍需当前授权。" ).toString()
    }
    companion object {
        const val NAME = "load_tool_group"
        val GROUPS = setOf("phone", "foreground", "device", "home", "files", "messaging", "mcp", "life", "knowledge", "pc")
        fun spec() = ToolSpec(NAME,
            "按需加载本任务工具：phone=Mika独立后台屏操作应用，foreground=申请使用主屏，device=时间电量音量手电筒，home=电视空调红外及联网家电，files=文件存储终端，messaging=已接入的消息平台，mcp=用户安装的插件及自动添加MCP，life=快递取件码/账本/比价/卡片，knowledge=资料库和联网搜索，pc=电脑协作任务。普通聊天无需调用。",
            JSONObject().put("type", "object").put("properties", JSONObject().put("group", JSONObject().put("type", "string").put("enum", JSONArray(GROUPS.toList()))))
                .put("required", JSONArray(listOf("group"))).put("additionalProperties", false))
    }
}
