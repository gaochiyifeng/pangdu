package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.pocket.assistant.background.BackgroundBridgeClient
import cn.pocket.assistant.background.BackgroundBridgeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Diagnostics are deliberately separate from the main-screen control tools. */
@Composable
internal fun BackgroundScreen(taskBusy: Boolean) {
    val context = LocalContext.current
    val client = remember { BackgroundBridgeClient(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("尚未检查") }
    var availability by remember { mutableStateOf(client.availability()) }
    var checkedStatus by remember { mutableStateOf<JSONObject?>(null) }
    var probeFailed by remember { mutableStateOf(false) }
    var probeRevision by remember { mutableIntStateOf(0) }
    var details by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                availability = withContext(Dispatchers.IO) { client.availability() }
                if (!availability.readyForProbe) checkedStatus = null
                delay(1000)
            }
        }
    }
    LaunchedEffect(availability) {
        val request = ++probeRevision
        checkedStatus = null
        if (availability.readyForProbe) {
            try {
                val status = client.status()
                if (request == probeRevision) { checkedStatus = status; probeFailed = false; result = "连接与系统能力已检查。" }
            }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (request == probeRevision) { checkedStatus = null; probeFailed = true; result = error.message ?: "助手连接检查失败。" } }
        }
    }
    fun run(operation: suspend () -> JSONObject) {
        if (checking) return
        val request = ++probeRevision
        checking = true
        scope.launch {
            try {
                val response = operation()
                if (request == probeRevision) {
                    if (response.has("focusIsolationSupported")) checkedStatus = response
                    probeFailed = false
                    result = response.toString(2)
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: BackgroundBridgeException) { if (request == probeRevision) { checkedStatus = null; probeFailed = true; result = "${e.code}：${e.message}" } }
            catch (_: Exception) { if (request == probeRevision) { checkedStatus = null; probeFailed = true; result = "连接失败，请重新激活并检查系统支持。" } }
            finally { checking = false; availability = client.availability(); if (!availability.readyForProbe) checkedStatus = null }
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("独立后台显示实验", style = MaterialTheme.typography.titleMedium)
        if (!cn.pocket.assistant.device.PhoneControlAvailability.isolatedDisplaySupported()) {
            Text("本机 Android 兼容层低于 14，无法创建独立后台屏。仍可使用聊天、家电和经许可的前台操作。")
            return@Column
        }
        Text("需要在电脑上用已授权的 USB / 无线调试激活。只有系统提供独立焦点隔离时才可创建；不支持就明确停止。重启手机或更新安装后需要重新激活，应用授权仍保留。", style = MaterialTheme.typography.bodySmall)
        Text("激活并验证后，可在权限与手机控制 → 执行规则启用“允许 AI 使用独立后台屏”。同时为目标应用配置读取、操作或输入范围；不代表任意 App 都支持后台控制。", style = MaterialTheme.typography.bodySmall)
        Text(if (probeFailed && availability.connected) "后台助手本次检查失败，请重新检查连接；之前的能力结果已清除。" else availability.message, color = MaterialTheme.colorScheme.primary)
        val communication = when { !availability.connected -> "未连接"; probeFailed -> "检查失败"; checkedStatus == null -> "待核验"; else -> "已响应" }
        Text("配对资料：${if (availability.configured) "已保存" else "未保存"} · 当前安装：${if (availability.installationMatches) "匹配" else "未匹配"} · 助手通信：$communication", style = MaterialTheme.typography.bodySmall)
        val isolation = checkedStatus?.optBoolean("focusIsolationSupported")
        Text("独立焦点隔离：${when (isolation) { true -> "系统已报告支持，目标应用仍需验证"; false -> "系统不支持，本机不会切换主屏作为替代"; null -> "尚未核验" }}", style = MaterialTheme.typography.bodySmall)
        if (availability.allowedPackages.isNotEmpty()) Text("激活应用范围：${availability.allowedPackages.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
        Button(onClick = { run { client.status() } }, enabled = !checking) { Text("检查连接与系统能力") }
        OutlinedButton(onClick = { run { client.create() } }, enabled = availability.readyForProbe && isolation == true && !checking && !taskBusy) { Text("测试创建独立屏幕") }
        OutlinedButton(onClick = { run { client.release() } }, enabled = availability.readyForProbe && !checking && !taskBusy) { Text("释放实验屏幕") }
        OutlinedButton(onClick = { run { client.stop() } }, enabled = availability.readyForProbe && !checking && !taskBusy) { Text("关闭后台助手") }
        TextButton(onClick = { client.forgetActivation(); availability = client.availability(); checkedStatus = null; result = "已移除本机配对信息；可控应用授权仍保留。" }, enabled = !checking && !taskBusy) { Text("移除配对") }
        if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!result.startsWith("{")) Text(result, style = MaterialTheme.typography.bodySmall)
        else {
            Text("操作返回结果已记录，可展开查看详情。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { details = !details }) { Text(if (details) "收起诊断详情" else "查看诊断详情") }
            if (details) Text(result, style = MaterialTheme.typography.bodySmall)
        }
    }
}
