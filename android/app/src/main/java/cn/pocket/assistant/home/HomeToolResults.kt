package cn.pocket.assistant.home

import org.json.JSONException
import org.json.JSONObject

/** Stable result meanings shared by manual controls and model/voice tool calls. */
internal object HomeToolResults {
    fun background(value: JSONObject): JSONObject = value.apply {
        if (!has("ok")) put("ok", !optBoolean("outcome_unknown", false))
        if (!has("code")) put("code", if (optBoolean("outcome_unknown", false)) "OUTCOME_UNKNOWN" else "OK")
        put("route", "background")
        if (!has("message")) put("message", "家电工具执行完成。")
    }

    fun accepted(action: HomeAction, after: HomeEntity?, readError: Boolean, readErrorCode: String? = null): JSONObject {
        val matches = after?.let(action::matches) == true
        val assumed = after?.attributes?.optBoolean("assumed_state", false) == true
        val verified = matches && !assumed && !readError
        return JSONObject().put("code", if (verified) "STATE_MATCHED" else "ACCEPTED_UNVERIFIED")
            .put("accepted", true).put("verified", verified).put("state_matches_requested", matches)
            .put("entity_id", action.entityId).put("service", action.service)
            .put("verification_source", "home_assistant_state").put("physical_confirmation", false)
            .put("assumed_state", assumed).put("state_read_failed", readError)
            .put("state_read_error_code", readErrorCode ?: JSONObject.NULL)
            .put("device", after?.publicJson() ?: JSONObject.NULL)
            .put("automatic_replay_allowed", false)
            .put("next_step", when {
                readErrorCode == "HOME_AUTHORIZATION_DENIED" -> "check_home_authorization"
                verified -> "report_state_match"
                else -> "home_get_state"
            })
            .put("message", when {
                readErrorCode == "HOME_AUTHORIZATION_DENIED" -> "Home Assistant 已接受控制指令，但回读状态时拒绝授权；请检查令牌和账号权限，不自动重发。"
                readError -> "Home Assistant 已接受指令，状态回读失败；请稍后读取状态，不自动重发。"
                assumed -> "Home Assistant 已接受指令；该设备使用推测状态，不能确认家电响应，不自动重发。"
                matches -> "Home Assistant 已接受指令，回读状态与请求一致；物理家电是否响应取决于其集成回执。"
                else -> "Home Assistant 已接受指令，尚未观察到目标状态；请稍后读取状态，不自动重发。"
            })
    }

    fun unknown(action: HomeAction, message: String?): JSONObject = JSONObject()
        .put("code", "OUTCOME_UNKNOWN").put("accepted", JSONObject.NULL)
        .put("entity_id", action.entityId).put("service", action.service)
        .put("verified", false).put("outcome_unknown", true).put("physical_confirmation", false)
        .put("automatic_replay_allowed", false).put("next_step", "home_get_state")
        .put("message", message ?: "请求中断，家电是否执行未知；请先读取状态，不自动重发。")

    fun signalSent(commandId: String): JSONObject = JSONObject().put("code", "SIGNAL_SENT")
        .put("signal_sent", true).put("verified", false).put("physical_confirmation", false)
        .put("command_id", commandId).put("automatic_replay_allowed", false).put("next_step", "observe_device")
        .put("message", "红外信号已发送；手机无法确认家电是否接收，请观察设备。")

    fun signalUnknown(commandId: String): JSONObject = JSONObject().put("code", "OUTCOME_UNKNOWN")
        .put("signal_sent", JSONObject.NULL).put("verified", false).put("outcome_unknown", true)
        .put("physical_confirmation", false).put("command_id", commandId)
        .put("automatic_replay_allowed", false).put("next_step", "observe_device")
        .put("message", "系统红外发送过程发生异常，信号是否完整发出未知；请观察设备，不自动重发。")

    fun savedOnly(deviceId: String, state: IrRemoteState): JSONObject = background(JSONObject()
        .put("code", "SAVED_ONLY").put("device_id", deviceId).put("state_source", "saved_only")
        .put("saved_only", true).put("saved_state", state.copy(power = true).json()).put("signal_sent", false)
        .put("verified", false).put("physical_confirmation", false).put("automatic_replay_allowed", false)
        .put("message", "已保存下次开机设定，本次未发送红外。"))

    fun remoteEmission(outcome: JSONObject, device: IrRemoteDevice, plan: IrRemotePlan, persisted: Boolean): JSONObject {
        val selected = requireNotNull(plan.command)
        val sent = outcome.optBoolean("signal_sent")
        val warning = if (persisted) "" else " 本次记录未保存，请先核对设备，不要重复发送。"
        return background(outcome).put("device_id", device.id).put("command", selected.path)
            .put("last_sent_state", if (sent) plan.state.json() else JSONObject.NULL)
            .put("state_source", if (sent) "last_sent" else "unknown").put("state_persisted", persisted)
            .put("message", "${device.name} · ${selected.label}。${outcome.getString("message")}$warning")
    }

    fun failure(error: Exception): JSONObject = JSONObject().put("ok", false).put("route", "background")
        .put("code", when (error) {
            is HomeToolException -> error.resultCode
            is HomeRequestException -> error.resultCode
            is JSONException, is IllegalArgumentException -> "HOME_INVALID_ARGUMENTS"
            is SecurityException -> "HOME_PERMISSION_DENIED"
            else -> "HOME_CONTROL_ERROR"
        }).put("message", when (error) {
            is JSONException -> "家电工具参数或服务端数据格式不正确。"
            is HomeRequestException, is HomeToolException, is IllegalArgumentException, is IllegalStateException ->
                error.message ?: "家电操作未完成。"
            is SecurityException -> "系统未授予此家电操作需要的权限。"
            else -> "家电操作未完成，请检查连接、权限或硬件能力。"
        })
}

internal class HomeToolException(val resultCode: String, message: String) : IllegalStateException(message)
