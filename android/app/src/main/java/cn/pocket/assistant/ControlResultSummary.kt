package cn.pocket.assistant

import org.json.JSONObject

/** Human-readable evidence; a successful click is never reported as a successful business transaction. */
internal object ControlResultSummary {
    fun describe(name: String, result: JSONObject): String {
        if (!result.optBoolean("ok")) return "未完成：" + result.optString("message", "系统没有确认本次操作。")
        return when (name) {
            "get_volume", "set_volume" -> result.optString("message").ifBlank {
                "当前媒体音量：${result.optInt("actual_percent")}% 。" + if (result.optBoolean("verified")) "已读取系统值并核对。" else "系统尚未确认目标音量。"
            }
            "get_flashlight", "set_flashlight" -> if (result.isNull("enabled") || !result.has("enabled")) "手电筒状态尚未确认。" else "手电筒：${if (result.optBoolean("enabled")) "已开启" else "已关闭"}。已取得系统状态回调。"
            "get_device_info" -> "手机：${result.optString("manufacturer")} ${result.optString("model")}，Android ${result.optString("android_version")}\n电量：${result.optInt("battery_percent")}%\n本机时间：${result.optString("local_time")}"
            "verify_calculator" -> result.optString("message", "请核对计算器结果。")
            "read_screen" -> "已读取当前界面${result.optJSONArray("nodes")?.length()?.let { "，识别到 $it 个控件" }.orEmpty()}。"
            "open_app" -> "系统已接受打开应用请求。" + if (result.optJSONObject("screen_after") != null) "已读取操作后的界面。" else "尚未核对应用界面。"
            else -> result.optString("message").ifBlank { "系统已接受本次界面动作。" } + if (result.optBoolean("screen_observed") || result.optJSONObject("screen_after") != null) "已取得操作后的界面；具体业务结果仍需核对。" else "具体业务结果尚未核对。"
        }
    }
}
