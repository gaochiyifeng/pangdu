package cn.pocket.assistant.integrations.feishu

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FeishuGatewayPhase { STOPPED, CONNECTING, ONLINE, RECONNECTING, ERROR }
data class FeishuGatewayState(
    val connectionId: String? = null,
    val phase: FeishuGatewayPhase = FeishuGatewayPhase.STOPPED,
    val label: String = "飞书",
    val status: String = "消息接收未启动",
    val boundSenderOpenId: String? = null,
    val phoneControlAllowed: Boolean = false,
    val bindingCode: String? = null,
    val bindingExpiresAt: Long = 0,
    val busy: Boolean = false
)

/** Local UI controls only. Models and received messages cannot grant gateway permissions. */
object FeishuGatewayController {
    private val mutableState = MutableStateFlow(FeishuGatewayState())
    val state: StateFlow<FeishuGatewayState> = mutableState.asStateFlow()
    @Volatile var messageHandler: (suspend (FeishuGatewayTask) -> String)? = null
    @Volatile private var runtime: FeishuGatewayRuntime? = null

    fun start(context: Context, connectionId: String): Boolean {
        if (!connectionId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return false
        if (runtime?.connectionId == connectionId && state.value.phase !in setOf(FeishuGatewayPhase.STOPPED, FeishuGatewayPhase.ERROR)) return true
        return try {
            ContextCompat.startForegroundService(context, Intent(context, FeishuGatewayService::class.java).putExtra("connection_id", connectionId))
            true
        } catch (_: Exception) {
            failStart(connectionId, "系统暂不允许启动飞书接收，请在胖嘟界面重试。")
            false
        }
    }

    fun stop(context: Context) {
        runtime?.close("飞书消息接收已停止")
        context.stopService(Intent(context, FeishuGatewayService::class.java))
    }
    fun beginBinding(connectionId: String) { runtime?.takeIf { it.connectionId == connectionId }?.beginBinding() }
    fun setPhoneControlAllowed(connectionId: String, enabled: Boolean) {
        runtime?.takeIf { it.connectionId == connectionId }?.setPhoneControlAllowed(enabled)
    }
    fun clearBinding(connectionId: String) { runtime?.takeIf { it.connectionId == connectionId }?.clearBinding() }
    /** Call before changing/removing a saved integration. In-flight work is cancelled immediately. */
    fun configurationChanged(connectionId: String) {
        runtime?.takeIf { it.connectionId == connectionId }?.close("连接配置已变更，请重新验证并启动接收。")
    }

    @Synchronized internal fun attach(value: FeishuGatewayRuntime) {
        runtime?.takeUnless { it === value }?.close("已切换到另一条飞书连接")
        runtime = value
        mutableState.value = FeishuGatewayState(connectionId = value.connectionId, phase = FeishuGatewayPhase.CONNECTING, status = "正在启动本机飞书连接…")
    }
    @Synchronized internal fun publish(owner: FeishuGatewayRuntime, value: FeishuGatewayState) {
        if (runtime === owner) mutableState.value = value
    }
    @Synchronized internal fun detach(owner: FeishuGatewayRuntime) { if (runtime === owner) runtime = null }
    @Synchronized internal fun failStart(connectionId: String, message: String) {
        mutableState.value = FeishuGatewayState(connectionId = connectionId, phase = FeishuGatewayPhase.ERROR, status = message)
    }
}
