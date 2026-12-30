package cn.pocket.assistant.integrations.weixin

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WeixinGatewayTask(val connectionId: String, val senderId: String, val text: String, val allowPhoneControl: Boolean) {
    override fun toString() = "WeixinGatewayTask(connectionId=$connectionId, content=[redacted])"
}
data class WeixinGatewayState(val connectionId: String? = null, val bound: Boolean = false, val listening: Boolean = false,
    val online: Boolean = false, val busy: Boolean = false, val phoneControlAllowed: Boolean = false,
    val status: String = "尚未绑定微信", val lastDeliveryNotice: String = "")

/** The phone UI alone can bind an owner or grant phone-control scope. */
object WeixinGatewayController {
    private val mutableState = MutableStateFlow(WeixinGatewayState())
    val state: StateFlow<WeixinGatewayState> = mutableState.asStateFlow()
    @Volatile var messageHandler: (suspend (WeixinGatewayTask) -> String)? = null
    private var runtime: WeixinGatewayRuntime? = null
    fun load(context: Context, id: String) {
        if (runtime != null) return
        try {
            val record = WeixinStore(context, id).load()
            mutableState.value = WeixinGatewayState(id, bound = record != null, phoneControlAllowed = record?.allowPhoneControl ?: false,
                status = if (record == null) "尚未绑定，请扫码" else "已绑定，消息接收未启动")
        } catch (_: Exception) { mutableState.value = WeixinGatewayState(id, status = "绑定记录无法读取，原文件已保留。") }
    }
    internal fun bind(context: Context, id: String, account: WeixinAccount) {
        stop(context)
        WeixinStore(context, id).save(WeixinRecord(account))
        mutableState.value = WeixinGatewayState(id, bound = true, status = "微信已绑定，仅绑定账号可私聊；请开启接收。")
    }
    fun start(context: Context, id: String) {
        try { ContextCompat.startForegroundService(context, Intent(context, WeixinGatewayService::class.java).putExtra("connection_id", id)) }
        catch (_: Exception) { mutableState.value = mutableState.value.copy(connectionId = id, listening = false, status = "系统暂不允许启动，请在胖嘟界面重试。") }
    }
    fun stop(context: Context) { runtime?.close("微信接收已停止"); context.stopService(Intent(context, WeixinGatewayService::class.java)) }
    fun setPhoneControlAllowed(context: Context, id: String, allowed: Boolean) {
        val running = runtime
        if (running != null) { if (running.connectionId == id) running.setPhoneControlAllowed(allowed); return }
        val store = WeixinStore(context, id)
        val record = store.load() ?: return
        store.save(record.copy(allowPhoneControl = allowed))
        load(context, id)
    }
    fun unbind(context: Context, id: String) {
        if (runtime?.connectionId == id) stop(context)
        WeixinStore(context, id).clear()
        mutableState.value = WeixinGatewayState(id, status = "本机绑定已移除；如需撤销服务器授权，请同时在微信管理绑定。")
    }
    fun configurationChanged(context: Context, id: String) { if (runtime?.connectionId == id) stop(context) }
    internal fun attach(value: WeixinGatewayRuntime) {
        runtime?.takeUnless { it === value }?.close("已切换微信连接", notifyService = false)
        runtime = value
    }
    internal fun publish(owner: WeixinGatewayRuntime, state: WeixinGatewayState) { if (runtime === owner) mutableState.value = state }
    internal fun detach(owner: WeixinGatewayRuntime) { if (runtime === owner) runtime = null }
    internal fun failStart(id: String, message: String) { mutableState.value = WeixinGatewayState(id, status = message) }
}
