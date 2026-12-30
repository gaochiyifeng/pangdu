package cn.pocket.assistant

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.device.DeviceDemoRunner
import cn.pocket.assistant.device.LaunchableApp
import cn.pocket.assistant.pet.PetController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Manual actions call the production executor. No model connection or canned success involved. */
@Composable
internal fun ControlDemoScreen(vm: AssistantViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var log by remember { mutableStateOf("") }
    var rawLog by remember { mutableStateOf("") }
    var showDetails by remember { mutableStateOf(false) }
    var volume by remember { mutableFloatStateOf(35f) }
    var apps by remember { mutableStateOf<List<LaunchableApp>>(emptyList()) }
    var selected by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var allowVolume by remember { mutableStateOf(vm.device.allowVolumeControl) }
    var allowFlash by remember { mutableStateOf(vm.device.allowFlashlightControl) }
    val disabled = running || vm.phoneControlBusy
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { vm.device.listLaunchableApps().filter { it.packageName in vm.device.allowedPackages } }
        selected = apps.firstOrNull()?.packageName.orEmpty()
    }
    DisposableEffect(Unit) {
        onDispose { if (running) job?.cancel() }
    }
    fun run(title: String, foreground: Boolean = false, action: suspend (DeviceDemoRunner) -> Unit) {
        if (running || vm.phoneControlBusy || !vm.device.beginManualTest(title)) { log = "已有任务正在使用手机执行器，请先停止。"; return }
        running = true
        rawLog = ""; showDetails = false
        log = title + "\n执行位置：" + if (foreground) "前台应用界面；结束后返回测试页" else "后台系统 API，不切换屏幕"
        job = scope.launch {
            if (foreground) PetController.setTaskActive(context, true)
            var returnToApp = foreground
            try {
                val runner = DeviceDemoRunner(vm.device) { name, result ->
                    log = (log + "\n\n" + ControlResultSummary.describe(name, result)).takeLast(18000)
                    rawLog = (rawLog + "\n\n" + name + "\n" + result.toString(2)).takeLast(18000)
                }
                action(runner)
            } catch (e: CancellationException) { log += "\n测试已停止，已发生的动作不会回滚。"; returnToApp = false }
            catch (e: Exception) { log += "\n未完成：" + e.message.orEmpty() }
            finally {
                vm.device.endManualTest()
                if (foreground) PetController.setTaskActive(context, false)
                running = false
                if (returnToApp) context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("真实手机控制测试", style = MaterialTheme.typography.titleLarge)
        Text("不需要模型 API。按钮调用与 AI 相同的执行器，展示系统实测结果；测试会实际改变音量、手电筒或选中 App。", style = MaterialTheme.typography.bodySmall)
        Text("后台系统工具", style = MaterialTheme.typography.titleMedium)
        Row { Text("允许后台媒体音量", Modifier.weight(1f)); Switch(allowVolume, { allowVolume = it; vm.device.allowVolumeControl = it }, enabled = !disabled) }
        Text("目标媒体音量 " + volume.toInt() + "%")
        Slider(volume, { volume = it }, valueRange = 0f..100f, enabled = !disabled)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { run("读取真实媒体音量") { it.call("get_volume") } }, enabled = !disabled) { Text("读取音量") }
            Button(onClick = { run("设置并核对媒体音量") { it.call("set_volume", JSONObject().put("percent", volume.toInt())) } }, enabled = !disabled && allowVolume) { Text("设置音量") }
        }
        OutlinedButton(onClick = { run("读取真实电量与时间") { it.call("get_device_info") } }, enabled = !disabled) { Text("读取电量与时间") }
        Row { Text("允许后台手电筒", Modifier.weight(1f)); Switch(allowFlash, { allowFlash = it; vm.device.allowFlashlightControl = it }, enabled = !disabled) }
        Text("另需在权限页授权相机；没有闪光灯的模拟器会报告硬件不可用。不会打开相机拍照。", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { run("读取手电筒状态") { it.call("get_flashlight") } }, enabled = !disabled) { Text("读取") }
            Button(onClick = { run("开启并核对手电筒") { it.call("set_flashlight", JSONObject().put("enabled", true)) } }, enabled = !disabled && allowFlash) { Text("开启") }
            OutlinedButton(onClick = { run("关闭并核对手电筒") { it.call("set_flashlight", JSONObject().put("enabled", false)) } }, enabled = !disabled && allowFlash) { Text("关闭") }
        }
        HorizontalDivider()
        Text("前台 App 测试", style = MaterialTheme.typography.titleMedium)
        Text(if (vm.device.backgroundOnly) "仅后台模式已开启，前台动作被本机禁止。可在执行规则中关闭。" else "会切换到选中的 App。只列已配置应用；持续允许不重复弹框，每任务询问仍会请求许可。", style = MaterialTheme.typography.bodySmall)
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = !disabled && apps.isNotEmpty()) { Text(apps.firstOrNull { it.packageName == selected }?.label ?: "请先在权限页配置应用") }
            DropdownMenu(menu, { menu = false }) { apps.forEach { app -> DropdownMenuItem(text = { Text(app.label) }, onClick = { selected = app.packageName; menu = false }) } }
        }
        val canUseApp = !disabled && selected.isNotBlank() && !vm.device.backgroundOnly
        cn.pocket.assistant.mika.MikaProbePanel(vm, selected)
        OutlinedButton(onClick = { run("打开已授权 App 并读取真实界面", true) { it.openAndRead(selected) } }, enabled = canUseApp) { Text("打开并读取界面") }
        OutlinedTextField(label, { label = it }, label = { Text("要点击的控件完整文字") }, singleLine = true, enabled = !disabled, modifier = Modifier.fillMaxWidth())
        Button(onClick = { run("点击指定控件：" + label, true) { it.clickLabel(selected, label) } }, enabled = canUseApp && label.isNotBlank()) { Text("打开并点击这个控件") }
        OutlinedButton(onClick = { run("在已授权 App 中滚动一次", true) { it.scrollOnce(selected) } }, enabled = canUseApp) { Text("打开并向下滚动一次") }
        OutlinedButton(onClick = { run("计算器真实验证 1 + 1", true) { it.calculatorOnePlusOne(selected) } }, enabled = canUseApp) { Text("计算器清零 → 1 + 1 → 核对 2") }
        Text("先选择真正的计算器 App；控件不匹配或读不到结果会停止，不猜测点击、不伪造成功。", style = MaterialTheme.typography.bodySmall)
        if (running) Button(onClick = { job?.cancel() }) { Text("停止测试") }
        if (log.isNotBlank()) SelectionContainer { Text(log, style = MaterialTheme.typography.bodySmall) }
        if (rawLog.isNotBlank()) {
            TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "收起技术详情" else "展开技术详情") }
            if (showDetails) SelectionContainer { Text(rawLog, style = MaterialTheme.typography.labelSmall) }
        }
    }
}
