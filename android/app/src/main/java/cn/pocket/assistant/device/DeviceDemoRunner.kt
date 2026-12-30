package cn.pocket.assistant.device

import cn.pocket.assistant.core.ToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Deterministic manual scenarios call the same executor as model tools, never adb or synthetic state. */
class DeviceDemoRunner(private val device: DeviceTools, private val onResult: (String, JSONObject) -> Unit = { _, _ -> }) {
    suspend fun call(name: String, arguments: JSONObject = JSONObject()): JSONObject {
        val result = JSONObject(device.execute(ToolCall(UUID.randomUUID().toString(), name, arguments.toString())))
        onResult(name, result)
        if (!result.optBoolean("ok")) throw IllegalStateException(result.optString("message", "系统未完成 $name"))
        return result
    }
    suspend fun openAndRead(packageName: String): JSONObject {
        val opened = call("open_app", JSONObject().put("package_name", packageName))
        return opened.optJSONObject("screen_after") ?: call("read_screen", JSONObject().put("package_name", packageName))
    }
    suspend fun clickLabel(packageName: String, label: String): JSONObject {
        require(label.isNotBlank()) { "请填写目标控件的完整文字。" }
        val screen = openAndRead(packageName)
        val target = findAction(screen) { node ->
            node.optString("text").equals(label.trim(), true) || node.optString("description").equals(label.trim(), true)
        }
        return click(screen, target)
    }
    suspend fun scrollOnce(packageName: String): JSONObject {
        val screen = openAndRead(packageName)
        val nodes = nodes(screen).filter { it.optBoolean("scrollable") && it.optBoolean("enabled") }
        val node = nodes.maxByOrNull { n ->
            n.optJSONArray("bounds")?.let { (it.optInt(2) - it.optInt(0)).toLong() * (it.optInt(3) - it.optInt(1)) } ?: 0L
        } ?: error("当前页面没有可操作的滚动控件，未执行滑动。")
        return call("scroll_node", JSONObject().put("snapshot_id", screen.getString("snapshot_id"))
            .put("node_id", node.getString("node_id")).put("direction", "forward"))
    }
    suspend fun calculatorOnePlusOne(packageName: String): JSONObject {
        var screen = openAndRead(packageName)
        val clear = findAction(screen) { n ->
            label(n) in setOf("c", "ac", "clear", "clear all", "清除", "全部清除") ||
                n.optString("view_id").endsWith("/clr")
        }
        screen = after(click(screen, clear))
        for (labels in listOf(setOf("1", "一"), setOf("+", "＋", "加", "加号", "plus"), setOf("1", "一"), setOf("=", "＝", "等于", "equals"))) {
            val node = findAction(screen) { label(it) in labels }
            screen = after(click(screen, node))
        }
        val resultNode = nodes(screen).firstOrNull { n ->
            val id = n.optString("view_id").lowercase()
            (id.contains("result") || id.contains("display") || id.contains("formula")) &&
                !n.optBoolean("clickable") && n.optString("text").trim().replace(",", "") == "2"
        }
        val verified = resultNode != null
        return JSONObject().put("ok", verified).put("verified", verified)
            .put("route", "foreground_accessibility").put("screen_after", screen)
            .put("message", if (verified) "计算器的结果控件实际显示 2，1 + 1 已验证。" else "已执行按键，但没有找到显示 2 的结果控件；不宣称计算成功。")
            .also { onResult("verify_calculator", it) }
    }
    private suspend fun after(result: JSONObject) = result.optJSONObject("screen_after") ?: call("read_screen")
    private suspend fun click(screen: JSONObject, node: JSONObject) =
        call("click_node", JSONObject().put("snapshot_id", screen.getString("snapshot_id")).put("node_id", node.getString("node_id")))
    private fun label(node: JSONObject) = node.optString("text").ifBlank { node.optString("description") }.trim().lowercase()
    private fun nodes(screen: JSONObject): List<JSONObject> {
        val array = screen.optJSONArray("nodes") ?: JSONArray()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }
    private fun findAction(screen: JSONObject, matches: (JSONObject) -> Boolean): JSONObject {
        val all = nodes(screen)
        val byId = all.associateBy { it.optString("node_id") }
        val actions = all.filter(matches).mapNotNull { matched ->
            var current: JSONObject? = matched
            var found: JSONObject? = null
            repeat(12) {
                val node = current
                if (found == null && node != null) {
                    if (node.optBoolean("clickable") && node.optBoolean("enabled") && !node.optBoolean("password")) found = node
                    else current = byId[node.optString("parent_id")]
                }
            }
            found
        }.distinctBy { it.optString("node_id") }
        require(actions.size == 1) { if (actions.isEmpty()) "找不到唯一可点击的目标控件，未猜测点击。" else "目标文字对应多个按钮，请缩小目标，未执行点击。" }
        return actions.single()
    }
}
