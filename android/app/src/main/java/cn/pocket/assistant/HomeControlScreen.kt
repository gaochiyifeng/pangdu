package cn.pocket.assistant

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.home.HomePolicy
import cn.pocket.assistant.home.HomeTools
import cn.pocket.assistant.home.IrProfileParser
import cn.pocket.assistant.storage.readNBytesCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** This page uses exactly the same whitelisted executor as voice/model tool calls. */
@Composable
internal fun HomeControlScreen(home: HomeTools, busy: Boolean = false, onAiEnabled: () -> Unit = {}, openCatalog: () -> Unit = {}) {
    val state by home.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var infrared by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    var url by remember(state.url) { mutableStateOf(state.url) }
    var token by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var commandSearch by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf("") }
    val working = state.manualRunning > 0
    var job by remember { mutableStateOf<Job?>(null) }
    var output by remember { mutableStateOf("") }
    var temperature by remember { mutableStateOf("26") }
    var temperatureHigh by remember { mutableStateOf("27") }
    var humidity by remember { mutableStateOf("50") }
    var mode by remember { mutableStateOf("cool") }
    var volume by remember { mutableFloatStateOf(20f) }
    var chooseDevice by remember { mutableStateOf(false) }
    var chooseMode by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var resultDetails by remember { mutableStateOf(false) }
    var removeDevice by remember { mutableStateOf<String?>(null) }
    var removeRemote by remember { mutableStateOf<String?>(null) }
    var upgradeDevice by remember { mutableStateOf<String?>(null) }
    val disabled = busy || working || state.storageError
    fun run(action: suspend () -> String) {
        if (busy || working) return
        job = home.submitManual(action)
    }
    fun call(name: String, arguments: JSONObject = JSONObject()) {
        run { JSONObject(home.execute(ToolCall("manual-home", name, arguments.toString()))).toString(2) }
    }
    fun control(service: String, data: JSONObject = JSONObject()) {
        call("home_control", JSONObject().put("entity_id", selected).put("service", service).put("data", data))
    }
    fun change(action: () -> Unit) {
        try { action() } catch (e: Exception) { output = e.message ?: "设置未保存。" }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = input.readNBytesCompat(IrProfileParser.MAX_BYTES + 1)
                    require(bytes.size <= IrProfileParser.MAX_BYTES) { "红外码表不能超过 256 KB。" }
                    String(bytes, Charsets.UTF_8)
                } ?: error("无法读取选择的文件。")
            }
            home.importIr(text, append = true)
            "码表已合并，未发送信号。新增或修改的命令需要重新授权；其他设备保留。"
        }
    }
    LaunchedEffect(state.manualResult) { if (state.manualResult.isNotBlank()) output = state.manualResult }
    val entity = state.entities.firstOrNull { it.id == selected && it.id in state.allowedEntities }
    val actions = entity?.let { HomePolicy.availableActions(it, state.services) }.orEmpty()
    LaunchedEffect(state.allowedEntities, state.entities) {
        if (selected !in state.allowedEntities) selected = state.entities.firstOrNull { it.id in state.allowedEntities }?.id.orEmpty()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("家电直控", style = MaterialTheme.typography.titleLarge)
        Text("添加一次，以后直接点按键，或让胖嘟帮你控制。手机红外需要对准家电。", style = MaterialTheme.typography.bodySmall)
        if (state.storageError) {
            Text("本地家电加密配置无法读取，原文件已保留。重置会清除这里的连接、码表和授权。", color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { change { home.resetCorruptStorage() } }) { Text("重置损坏的家电配置") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(infrared, { infrared = true }, label = { Text("手机红外") })
            FilterChip(!infrared, { infrared = false }, label = { Text("联网家电") })
        }
        if (!infrared) {
        Text("Home Assistant", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(url, { url = it }, label = { Text("服务器 HTTPS 地址") }, placeholder = { Text("https://home.example.com/") },
            singleLine = true, enabled = !disabled, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        OutlinedTextField(token, { token = it }, label = { Text(if (state.hasToken) "长期访问令牌（留空保留原令牌）" else "长期访问令牌") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !disabled, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        Text("在 Home Assistant 的个人资料 → 安全 → 长期访问令牌中创建。令牌只保存在本机独立加密区，不会发送给聊天模型。此版需要可信 HTTPS，暂不支持局域网明文 HTTP。", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { run { home.connect(url, token); token = ""; "连接测试成功，已读取设备和服务。请授权允许 AI 控制的家电。" } }, enabled = !disabled && url.isNotBlank()) { Text("测试并保存") }
            OutlinedButton(onClick = { run { home.refresh(); "设备与操作能力已更新。" } }, enabled = !disabled && state.hasToken) { Text("刷新") }
            TextButton(onClick = { change { home.removeConnection(); token = "" } }, enabled = !disabled && state.hasToken) { Text("移除") }
        }
        Text(if (state.ready) "已连接 · ${state.entities.size} 台支持的设备 · 已授权 ${state.allowedEntities.size} 台" else if (state.hasToken) "已保存连接；首次家电语音任务会自动重新验证，也可点击刷新。" else "尚未连接。", style = MaterialTheme.typography.bodySmall)
        if (state.ready) {
            OutlinedTextField(search, { search = it }, label = { Text("搜索家电名称或实体 ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            val visible = state.entities.filter { if (search.isBlank()) it.id in state.allowedEntities else it.name.contains(search, true) || it.id.contains(search, true) }.take(20)
            if (visible.isEmpty()) Text(if (search.isBlank()) "输入设备名称后逐台授权。只允许空调、媒体设备、灯、风扇和开关。" else "没有匹配设备。", style = MaterialTheme.typography.bodySmall)
            Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                visible.forEach { item ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                            Text(item.name, style = MaterialTheme.typography.bodyMedium)
                            Text("${item.id} · ${item.state}", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(item.id in state.allowedEntities, { allow -> change { home.authorizeEntity(item.id, allow); if (allow) onAiEnabled() } }, enabled = !disabled)
                    }
                }
            }
            Text("授权后，语音任务可以直接调用这些设备。请勿授权连接门锁、安防或付款设备的通用开关。关闭授权会停止后续指令。", style = MaterialTheme.typography.bodySmall)
        }
        if (state.ready && state.allowedEntities.isNotEmpty()) {
            HorizontalDivider()
            Text("手动验证", style = MaterialTheme.typography.titleMedium)
            Box {
                OutlinedButton(onClick = { chooseDevice = true }, enabled = !disabled) { Text(entity?.name ?: "选择已授权家电") }
                DropdownMenu(chooseDevice, { chooseDevice = false }, modifier = Modifier.heightIn(max = 260.dp)) {
                    state.entities.filter { it.id in state.allowedEntities }.forEach { item ->
                        DropdownMenuItem(text = { Text(item.name) }, onClick = { selected = item.id; chooseDevice = false })
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { call("home_get_state", JSONObject().put("entity_id", selected)) }, enabled = !disabled && entity != null) { Text("读取状态") }
                if ("turn_on" in actions) Button(onClick = { control("turn_on") }, enabled = !disabled) { Text("开启") }
                if ("turn_off" in actions) OutlinedButton(onClick = { control("turn_off") }, enabled = !disabled) { Text("关闭") }
            }
            if ("set_temperature" in actions) {
                OutlinedTextField(temperature, { temperature = it }, label = { Text("目标温度（设备单位 ${entity?.attributes?.optString("temperature_unit", "请在 HA 中确认")}）") },
                    supportingText = { Text("范围 ${entity?.attributes?.opt("min_temp")}–${entity?.attributes?.opt("max_temp")}") },
                    singleLine = true, enabled = !disabled, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                if (entity?.state == "heat_cool") OutlinedTextField(temperatureHigh, { temperatureHigh = it }, label = { Text("温度上限") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                Button(onClick = { val value = temperature.toDoubleOrNull(); val high = temperatureHigh.toDoubleOrNull()
                    if (value == null || !value.isFinite() || (entity?.state == "heat_cool" && (high == null || !high.isFinite()))) output = "请输入有效温度。"
                    else control("set_temperature", if (entity?.state == "heat_cool") JSONObject().put("target_temp_low", value).put("target_temp_high", high) else JSONObject().put("temperature", value))
                }, enabled = !disabled) { Text("设置温度") }
            }
            if ("set_hvac_mode" in actions) {
                val modes = entity?.let { HomePolicy.availableHvacModes(it) }.orEmpty()
                val effectiveMode = entity?.let { HomePolicy.effectiveHvacMode(it, mode) }.orEmpty()
                Box {
                    OutlinedButton(onClick = { chooseMode = true }, enabled = !disabled && modes.isNotEmpty()) { Text("空调模式：$effectiveMode") }
                    DropdownMenu(chooseMode, { chooseMode = false }) {
                        modes.forEach { item ->
                            DropdownMenuItem(text = { Text(item) }, onClick = { mode = item; chooseMode = false })
                        }
                    }
                }
                Button(onClick = { control("set_hvac_mode", JSONObject().put("hvac_mode", effectiveMode)) }, enabled = !disabled && effectiveMode.isNotBlank()) { Text("设置模式") }
            }
            if ("volume_set" in actions) {
                Text("电视 / 音响音量 ${volume.toInt()}%")
                Slider(volume, { volume = it }, enabled = !disabled, valueRange = 0f..100f)
                Button(onClick = { control("volume_set", JSONObject().put("volume_level", volume.toDouble() / 100)) }, enabled = !disabled) { Text("设置音量") }
            }
            listOf("set_fan_mode" to "风速", "set_swing_mode" to "扫风", "set_preset_mode" to "预设").forEach { (service, label) ->
                if (service in actions) {
                    val field = service.removePrefix("set_")
                    val values = entity?.attributes?.optJSONArray("${field}s")
                    var open by remember(selected, service) { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { open = true }, enabled = !disabled) { Text("$label：${remoteValueLabel(entity?.attributes?.optString(field).orEmpty())}") }
                        DropdownMenu(open, { open = false }) { if (values != null) (0 until values.length()).forEach { i ->
                            val value = values.getString(i)
                            DropdownMenuItem(text = { Text(remoteValueLabel(value)) }, onClick = { open = false; control(service, JSONObject().put(field, value)) })
                        } }
                    }
                }
            }
            if ("set_humidity" in actions) {
                OutlinedTextField(humidity, { humidity = it }, label = { Text("目标湿度%") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Button(onClick = { val value = humidity.toIntOrNull(); if (value == null) output = "请输入湿度整数。" else control("set_humidity", JSONObject().put("humidity", value)) }, enabled = !disabled) { Text("设置湿度") }
            }
            if ("set_percentage" in actions) Button(onClick = { control("set_percentage", JSONObject().put("percentage", volume.toInt())) }, enabled = !disabled) { Text("风速 ${volume.toInt()}%") }
            if ("set_percentage" in actions) Slider(volume, { volume = it }, enabled = !disabled, valueRange = 0f..100f)
            if ("volume_mute" in actions) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { control("volume_mute", JSONObject().put("is_volume_muted", true)) }, enabled = !disabled) { Text("静音") }
                OutlinedButton(onClick = { control("volume_mute", JSONObject().put("is_volume_muted", false)) }, enabled = !disabled) { Text("取消静音") }
            }
        }
        HorizontalDivider()
        }
        if (infrared) {
        Button(onClick = openCatalog, enabled = !working && !state.storageError, modifier = Modifier.fillMaxWidth()) { Text("添加遥控器 · 按键匹配") }
        if (state.pairedIrDevices.isEmpty() && state.remoteDevices.isEmpty()) Text("选品牌，试一下开关和温度，匹配后保存完整遥控器。不需要填写型号。", style = MaterialTheme.typography.bodySmall)
        state.remoteDevices.forEach { device ->
            HomeRemoteCard(home, device, disabled, ::run, onAiEnabled) { removeRemote = device.id }
        }
        state.pairedIrDevices.filter { legacy -> state.remoteDevices.none { it.id == legacy.id } }.forEach { device ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name, style = MaterialTheme.typography.titleMedium)
                            Text(device.brand, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { removeDevice = device.id }, enabled = !disabled) { Text("删除") }
                    }
                    OutlinedButton(onClick = { upgradeDevice = device.id }, enabled = !disabled) { Text("补全遥控器 · 温度 / 模式 / 风速") }
                    state.irProfile?.commands?.filter { it.id in device.commandIds }?.chunked(2)?.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { command ->
                                OutlinedButton(onClick = { run { home.previewIr(command).toString() } }, enabled = !disabled, modifier = Modifier.weight(1f)) {
                                    Text(command.name.removePrefix("${device.name} · "))
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("允许胖嘟控制", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(device.commandIds.all { it in state.allowedIr }, { allow -> change {
                            home.authorizePairedIr(device.id, allow)
                            if (allow) onAiEnabled()
                        } }, enabled = !disabled)
                    }
                }
            }
        }
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级设置" else "高级设置 / 旧版命令") }
        if (advanced) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { run {
                val result = JSONObject(home.execute(ToolCall("manual-ir-detect", "ir_get_capabilities", "{}")))
                if (!result.optBoolean("ok")) result.optString("message", "检测未完成")
                else if (result.optBoolean("can_transmit")) "手机支持红外，可以添加遥控器试按键。"
                else result.optString("message", "这台设备暂时不能使用手机红外发码。")
            } }, enabled = !disabled) { Text("检测手机红外") }
            OutlinedButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, enabled = !disabled) { Text("导入码表") }
        }
        val pairedIds = state.pairedIrDevices.flatMap { it.commandIds }.toSet()
        state.irProfile?.let { profile ->
            Text("旧版导入命令（未分组）", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(commandSearch, { commandSearch = it }, label = { Text("搜索旧版命令") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                profile.commands.filter { it.id !in pairedIds && (commandSearch.isBlank() || it.name.contains(commandSearch, true)) }.forEach { command ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                            Text(command.name, style = MaterialTheme.typography.bodyMedium)
                            Text("${command.id} · ${command.carrierHz} Hz", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(command.id in state.allowedIr, { allow -> change { home.authorizeIr(command.id, allow); if (allow) onAiEnabled() } }, enabled = !disabled)
                        TextButton(onClick = { call("ir_transmit", JSONObject().put("command_id", command.id)) }, enabled = !disabled && command.id in state.allowedIr) { Text("发送") }
                        TextButton(onClick = { change { home.removeIrCommand(command.id) } }, enabled = !disabled) { Text("删除") }
                    }
                }
            }
        }
        }
        }
        HomeScenesPanel(home, disabled, ::run)
        if (working) OutlinedButton(onClick = { job?.cancel() }) { Text("停止本次操作") }
        if (output.isNotBlank()) {
            HorizontalDivider()
            val json = runCatching { JSONObject(output) }.getOrNull()
            Text(json?.optString("message")?.takeIf { it.isNotBlank() } ?: output.take(500), style = MaterialTheme.typography.bodyMedium)
            if (json != null) {
                TextButton(onClick = { resultDetails = !resultDetails }) { Text(if (resultDetails) "收起详情" else "查看详情") }
                if (resultDetails) SelectionContainer { Text(json.toString(2).take(14000), style = MaterialTheme.typography.bodySmall) }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    removeDevice?.let { id ->
        AlertDialog(onDismissRequest = { removeDevice = null }, title = { Text("删除这个遥控器？") },
            text = { Text("只删除它的按键和胖嘟控制授权，其他家电保留。") },
            confirmButton = { TextButton(onClick = { change { home.removePairedIr(id) }; removeDevice = null }, enabled = !disabled) { Text("删除") } },
            dismissButton = { TextButton(onClick = { removeDevice = null }) { Text("取消") } })
    }
    removeRemote?.let { id ->
        AlertDialog(onDismissRequest = { removeRemote = null }, title = { Text("删除完整遥控器？") },
            text = { Text("删除该设备的完整方案和授权；若由旧按键升级，旧按键会保留。") },
            confirmButton = { TextButton(onClick = { change { home.removeRemote(id) }; removeRemote = null }, enabled = !disabled) { Text("删除") } },
            dismissButton = { TextButton(onClick = { removeRemote = null }) { Text("取消") } })
    }
    upgradeDevice?.let { id -> state.pairedIrDevices.firstOrNull { it.id == id }?.let { device ->
        UpgradeRemoteDialog(home, device, { upgradeDevice = null }, onAiEnabled)
    } }
}
