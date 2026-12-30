package cn.pocket.assistant.mika

import org.json.JSONObject

/** A tool returning ok only means it ran; verification requires a stable, readable target snapshot. */
internal data class MikaProbeReadback(val verified: Boolean, val summary: String) {
    companion object {
        fun from(target: String, observation: JSONObject): MikaProbeReadback {
            val seen = observation.optJSONObject("screen") ?: observation
            val currentApp = seen.optString("currentApp").ifBlank { seen.optString("package") }
            val count = seen.optJSONArray("elements")?.length() ?: 0
            val unknown = when {
                !observation.optBoolean("ok", false) -> "读屏未成功；尚未验证可控制。"
                seen.optString("captureError").isNotBlank() -> "已发出打开请求，但系统无法读取该任务屏；尚未验证可控制。"
                currentApp != target -> "未确认目标应用。当前读到：${currentApp.ifBlank { "未知应用" }}。"
                seen.optBoolean("protected") -> "目标应用已识别，但当前页面受保护，未验证可控制。"
                seen.has("readable") && !seen.optBoolean("readable", false) -> "目标应用已识别，但当前窗口不可读；尚未验证可控制。"
                seen.optBoolean("screenChangedDuringRead") -> "目标应用已识别，但读屏时界面仍在变化；请待页面稳定后重新验证。"
                seen.optString("snapshotId").isBlank() -> "已读到目标应用信息，但缺少可核验的界面快照；尚未验证可控制。"
                count == 0 -> "已在任务屏识别目标应用，但未读取到可操作元素；尚未验证可控制。"
                else -> null
            }
            return if (unknown != null) MikaProbeReadback(false, unknown)
            else MikaProbeReadback(true, "已在后台任务屏确认目标应用，读到 $count 个界面元素。此次只验证打开与读屏。")
        }
    }
}
