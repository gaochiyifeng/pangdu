package cn.pocket.assistant.mika

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.cap.phone.setup.DeveloperSettings
import com.wangzan101.mika.core.shell.PermissionResult
import com.wangzan101.mika.core.shell.RecoveryCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** One APK: wireless pairing starts the embedded Mika helper, not a separate application. */
@Composable
fun PhoneSetupPanel(onHelp: () -> Unit = {}) {
    val context = LocalContext.current
    val controller = remember { PangduPhoneController.get(context) }
    val state by controller.state.collectAsState()
    val consent by controller.recoveryConsent.collectAsState()
    val scope = rememberCoroutineScope()
    var pairingPort by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var connectionPort by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var lifecycleExpanded by remember { mutableStateOf(false) }
    var lifecycleRows by remember { mutableStateOf(emptyList<String>()) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    DisposableEffect(controller) {
        controller.start(); controller.refreshSetup(); controller.startPairingDiscovery()
        onDispose { controller.stopPairingDiscovery() }
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { result = e.message ?: "连接未完成，请查看指引" }
            finally { busy = false }
        }
    }
    fun open(action: String) {
        runCatching { context.startActivity(Intent(action)) }.onFailure { result = "请在系统设置搜索“开发者选项”或“无线调试”。" }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("手机执行内核 · Mika", style = MaterialTheme.typography.titleSmall)
        val statusText = when {
            state.ready -> "助手已连接 · 无障碍已连接"
            state.helperConnected -> "助手已连接 · 无障碍${if (state.accessibilityConnected) "已连接" else "未连接"}"
            state.helperExited -> "助手已退出（多半是系统关了无线调试） · 无障碍${if (state.accessibilityConnected) "已连接" else "未连接"}"
            else -> "助手未连接 · 无障碍${if (state.accessibilityConnected) "已连接" else "未连接"}"
        }
        Text(statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (state.helperExited && !state.helperConnected) {
            Text("提示：连上任意 Wi-Fi（不需要能上网）后会自动恢复，或者用电脑 USB 启动。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("首次启动或恢复助手时，可用 Wi-Fi 配对，也可用电脑 USB 启动。助手连接后通过手机内部通道执行，日常聊天可用手机流量。", style = MaterialTheme.typography.bodySmall)
        Text("助手使用 ADB/shell 权限，不是 Root；可控应用仍由你授权，独立后台屏按实际能力验证。", style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }) { Text("开发者选项") }
            TextButton(onClick = { open(Settings.ACTION_ACCESSIBILITY_SETTINGS) }) { Text("无障碍") }
            TextButton(onClick = onHelp) { Text("设置指引") }
        }
        if (!state.helperConnected) {
            val isUsbDebuggingOn = remember(state.helperConnected) {
                runCatching { DeveloperSettings.usbDebugging(context.contentResolver) }.getOrDefault(true)
            }
            if (!isUsbDebuggingOn || !state.accessibilityConnected) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            "断 Wi-Fi / 用 5G 流量不断开助手的 3 种解法",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Text(
                            "① 免插线保活：打开「开发者选项 → USB 调试」（不用插线），连 Wi-Fi 起一次助手后切 5G，多数手机不会再杀后台助手；\n" +
                            "② 纯 5G 免助手直接用：打开「无障碍 → 胖嘟」，断 Wi-Fi 无 ADB 也能直接主屏操控手机；\n" +
                            "③ 彻底脱离 Wi-Fi（最稳）：插电脑跑一次下方 USB 命令（可同时启用 5555 本地回环），手机重启前纯 5G 也能自动恢复。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (!isUsbDebuggingOn) {
                                TextButton(onClick = {
                                    val opened = DeveloperSettings.usbDebuggingPage().any { intent ->
                                        runCatching { context.startActivity(intent); true }.getOrDefault(false)
                                    }
                                    if (!opened) open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                }) {
                                    Text("去开 USB 调试", color = MaterialTheme.colorScheme.onTertiaryContainer)
                                }
                            }
                            if (!state.accessibilityConnected) {
                                TextButton(onClick = { open(Settings.ACTION_ACCESSIBILITY_SETTINGS) }) {
                                    Text("去开无障碍", color = MaterialTheme.colorScheme.onTertiaryContainer)
                                }
                            }
                            TextButton(onClick = {
                                val cmd = "adb tcpip 5555 && ${controller.usbCommand}"
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("胖嘟 5G 免WiFi激活命令", cmd))
                                result = "已复制电脑激活命令（插一次线执行，重启前断 Wi-Fi 也能自恢复）"
                            }) {
                                Text("复制电脑激活命令", color = MaterialTheme.colorScheme.onTertiaryContainer)
                            }
                        }
                    }
                }
            }
            Text("无线启动：连接 Wi-Fi → 无线调试 → 使用配对码配对", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(pairingPort, { pairingPort = it.filter(Char::isDigit).take(5) }, label = { Text("配对端口") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6) }, label = { Text("六位配对码") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.weight(1f))
            }
            Button(onClick = { run { try { controller.pair(pairingPort.toIntOrNull(), code); result = "已提交配对，以上方实际连接状态为准" } finally { code = "" } } }, enabled = !busy && code.length == 6) { Text("配对并启动胖嘟") }
            if (state.paired) TextButton(onClick = { run { controller.retry() } }, enabled = !busy) { Text("重新连接") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.detail != null) Text("连接提示：${state.detail}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起连接选项" else "恢复、USB 与已有 Root") }
        if (advanced) {
            OutlinedTextField(connectionPort, { connectionPort = it.filter(Char::isDigit).take(5) }, label = { Text("无线调试主页的连接端口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { run { controller.connectWithPort(connectionPort.toIntOrNull() ?: 0) } }, enabled = !busy) { Text("手动连接") }
            RecoveryCapability.entries.forEach { capability ->
                val label = when (capability) {
                    RecoveryCapability.Accessibility -> "恢复胖嘟无障碍"
                    RecoveryCapability.BatteryWhitelist -> "后台电池优化豁免"
                    RecoveryCapability.RestoreAfterReboot -> "开机后尝试恢复连接"
                    RecoveryCapability.AutoWirelessDebugging -> "连接丢失时恢复无线调试"
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label + if (consent.isApplied(capability)) " · 已应用" else "", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Switch(consent.wants(capability), { enabled -> run {
                        result = when (val applied = controller.setRecovery(capability, enabled)) {
                            PermissionResult.Done -> "设置已应用"
                            PermissionResult.NoRunner -> "选择已记录；连接执行助手后才能应用"
                            is PermissionResult.Failed -> applied.detail
                        }
                    } }, enabled = !busy)
                }
            }
            Text("USB 启动命令（电脑已安装 ADB 时）：", style = MaterialTheme.typography.labelSmall)
            androidx.compose.foundation.text.selection.SelectionContainer { Text(controller.usbCommand, style = MaterialTheme.typography.bodySmall) }
            Text("这台电脑执行过一次以后，手机重启前不连 Wi-Fi 也能恢复助手。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("已有 Root 可选；本应用不会给手机 Root。", style = MaterialTheme.typography.bodySmall)
            Row {
                OutlinedButton(onClick = { controller.requestRootStart() }) { Text("请求已有 Root") }
                if (state.rootStartSelected) TextButton(onClick = controller::disableRootStart) { Text("停用 Root 启动") }
            }
            TextButton(onClick = { run { controller.forget(); result = "已停止手机任务并解除配对" } }, enabled = !busy) { Text("停止并解除配对") }
        }
        TextButton(onClick = {
            lifecycleExpanded = !lifecycleExpanded
            if (lifecycleExpanded) lifecycleRows = controller.helperLifecycleRows()
        }) { Text(if (lifecycleExpanded) "收起助手连接记录" else "助手连接记录") }
        if (lifecycleExpanded) {
            Text("只记录调试开关、Wi-Fi 和助手存活状态，最多保留 500 条。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { lifecycleRows = controller.helperLifecycleRows() }) { Text("刷新") }
                OutlinedButton(onClick = {
                    val text = lifecycleRows.joinToString("\n")
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("胖嘟助手连接记录", text))
                    result = if (text.isBlank()) "当前没有助手连接记录" else "已复制助手连接记录"
                }) { Text("复制") }
            }
            Surface(
                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
            ) {
                SelectionContainer {
                    Text(
                        lifecycleRows.joinToString("\n").ifBlank { "暂无记录" },
                        modifier = Modifier.padding(8.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (result.isNotBlank()) Text(result, style = MaterialTheme.typography.bodySmall)
    }
}
