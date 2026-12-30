package cn.pocket.assistant

import cn.pocket.assistant.integrations.MessageTarget
import cn.pocket.assistant.integrations.feishu.FeishuGatewayPhase
import cn.pocket.assistant.integrations.feishu.FeishuGatewayState
import cn.pocket.assistant.integrations.weixin.WeixinGatewayState
import org.json.JSONObject

/** Connection cards never include a pairing code, sender ID or message contents. */
internal fun feishuReception(state: FeishuGatewayState): String = when (state.phase) {
    FeishuGatewayPhase.STOPPED -> "收信未开启"
    FeishuGatewayPhase.CONNECTING -> "收信连接中"
    FeishuGatewayPhase.RECONNECTING -> "收信中断，正在重连"
    FeishuGatewayPhase.ERROR -> "收信连接异常"
    FeishuGatewayPhase.ONLINE -> when {
        state.bindingCode != null -> "收信连接在线 · 等待绑定"
        state.boundSenderOpenId == null -> "收信连接在线 · 尚未绑定账号"
        else -> "收信连接在线 · 已绑定一个账号"
    }
}

internal fun weixinReception(state: WeixinGatewayState): String = when {
    !state.bound -> "收信未开启"
    !state.listening -> "已绑定 · 收信未开启"
    !state.online -> "已绑定 · 正在连接或重连"
    else -> "已绑定 · 收信连接在线"
}

internal const val REMOTE_TOOL_SCOPE =
    "仅限绑定账号。可查询设备信息、调节音量和手电筒、操作已授权家电。此开关不授权读屏、打开应用或向其他人发消息。"

internal const val DIRECT_CHAT_TEST =
    "用绑定账号私聊机器人，发送“请回复收到”，再到原会话查看回复。测试会调用所选模型，可能产生费用。"

internal const val DELIVERY_LIMIT = "平台接受消息后，胖嘟仍无法确认对方是否收到或已读。"

internal fun MessageTarget.recipientSummary(): String {
    val kind = if (receiveIdType == "chat_id") "群" else "用户"
    return "$label（$kind · ID 尾号 ${receiveId.takeLast(4)}）"
}

/** Present the existing send receipt, including a prior result returned by duplicate protection. */
internal fun feishuTestReceipt(receipt: JSONObject): String {
    val prior = if (receipt.optBoolean("deduplicated")) "本次未重发。此前记录显示，" else ""
    if (!receipt.optBoolean("receipt_saved", true)) {
        return "本机未能保存回执。请先到飞书核对原会话，避免重复发送。"
    }
    return prior + when (receipt.optString("state")) {
        "ACCEPTED_BY_PLATFORM" -> "飞书已接受机器人消息，无法确认对方是否收到或已读。"
        "FAILED" -> receipt.optString("message").ifBlank { "发送失败，请检查发信权限和接收对象。" }
        "CHECKED" -> "这条记录已人工核对，未确认送达或已读。"
        "PENDING", "UNKNOWN" -> "发送结果待核实。请先到飞书查看原会话，核实前不要重发。"
        else -> "无法确认发送结果，请先到飞书查看原会话。"
    }
}
