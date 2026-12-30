package cn.pocket.assistant.device

import org.json.JSONObject

/** Classifies observed window identity without reading its text or granting another app access. */
internal object PhoneControlDiagnostics {
    data class ForegroundIssue(val code: String, val message: String, val details: JSONObject)

    fun foregroundIssue(actual: String?, expected: String?, assistant: String, allowed: Set<String>): ForegroundIssue? {
        val current = actual?.takeIf(String::isNotBlank)
        val target = expected?.takeIf(String::isNotBlank)
        val (code, message) = when {
            current == null -> "no_window" to "当前没有可读取的前台窗口；尚不能判断目标应用是否打开。"
            current == assistant -> "assistant_private" to "当前前台是胖嘟自身，不读取聊天或密钥配置。请先用 open_app 打开目标应用，再使用返回的 screen_after。"
            DeviceSafety.isFinancialPackage(current) -> "payment_prohibited" to "当前前台是金融或支付应用，禁止自动控制。"
            target != null && current != target -> "foreground_changed" to "当前前台应用与本次目标不同；这是窗口变化，不代表目标应用授权被撤销。"
            current !in allowed -> "app_not_allowed" to "当前前台应用不在本次可读取范围，请核对实际包名及该应用的读取权限。"
            else -> return null
        }
        val next = when {
            code == "payment_prohibited" -> "stop"
            target != null && target in allowed && code in setOf("assistant_private", "foreground_changed", "no_window") -> "open_app"
            code == "app_not_allowed" -> "check_app_policy"
            else -> "list_apps"
        }
        return ForegroundIssue(code, message, JSONObject()
            .put("foreground_package", current ?: JSONObject.NULL)
            .put("expected_package", target ?: JSONObject.NULL)
            .put("next_step", next)
            .put("recovery", JSONObject().put("tool", next).also {
                if (next == "open_app") it.put("arguments", JSONObject().put("package_name", target))
            }))
    }

    fun policyDetails(policy: AppControlPolicy?, packageName: String): JSONObject {
        val usable = policy != null && policy.decision != AppDecision.DENY && !DeviceSafety.isFinancialPackage(packageName)
        return JSONObject().put("package_name", packageName).put("configured", policy != null)
            .put("authorization", policy?.decision?.name ?: "UNCONFIGURED")
            .put("read_selected", policy?.read ?: false).put("act_selected", policy?.act ?: false)
            .put("write_selected", policy?.write ?: false)
            .put("can_read", usable && policy?.read == true)
            .put("can_act", usable && policy?.read == true && policy.act)
            .put("can_write", usable && policy?.read == true && policy.act && policy.write)
            .put("confirm_sensitive", policy?.confirmSensitive ?: true)
    }

    fun scopeSummary(policy: AppControlPolicy): String {
        if (policy.decision == AppDecision.DENY) return "读取、操作、输入均禁止"
        val read = policy.read
        val act = read && policy.act
        val write = act && policy.write
        return "读取${if (read) "已开" else "未开"} · 操作${if (act) "已开" else "未开"} · 输入${if (write) "已开" else "未开"}"
    }
}
