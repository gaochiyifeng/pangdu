package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.home.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun HomeRemoteCard(home: HomeTools, device: IrRemoteDevice, disabled: Boolean,
    run: (suspend () -> String) -> Unit, onAiEnabled: () -> Unit, onRemove: () -> Unit) = key(device.id) {
    var profile by remember(device.profileHash) { mutableStateOf<IrRemoteProfile?>(null) }
    var error by remember(device.profileHash) { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var selected by remember(device.profileHash) { mutableStateOf(device.defaultState) }
    var room by remember(device.room) { mutableStateOf(device.room) }
    var aliases by remember(device.aliases) { mutableStateOf(device.aliases.joinToString("，")) }
    var turnOn by remember(device.temperatureTurnsOn) { mutableStateOf(device.temperatureTurnsOn) }
    var search by remember { mutableStateOf("") }
    var actionPage by remember(search) { mutableIntStateOf(0) }
    LaunchedEffect(device.profileHash) {
        try { profile = home.remoteProfile(device.id) } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "方案暂时无法读取。" }
    }
    LaunchedEffect(device.profileHash, device.stateSource, device.lastSentState, device.lastSentAt, device.defaultState, profile) {
        selected = profile?.panelState(device) ?: device.lastSentState?.takeIf { it.mode != null } ?: device.defaultState
    }
    fun control(state: JSONObject) { run { home.controlRemote(device.id, state, requireAi = false).toString() } }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(device.name, style = MaterialTheme.typography.titleMedium)
                    Text(listOf(device.room, device.brand).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "遥控器") }
            }
            Text(when (device.stateSource) {
                "last_sent" -> if (device.lastSentState == IrRemoteState() || device.lastSentState == null)
                    "已发送按键信号，家电是否响应请现场确认"
                else "上次发码 · ${remoteStateLabel(device.lastSentState)}，家电是否响应请现场确认"
                "user_synced" -> "手动同步 · ${remoteStateLabel(device.lastSentState)}，未发码"
                "saved_only" -> "下次开机 · ${remoteStateLabel(device.lastSentState?.copy(power = null))}，未发码"
                "unknown" -> "状态未知，请现场确认后再操作"
                else -> "尚未发送 · 手机需对准家电"
            }, style = MaterialTheme.typography.bodySmall)
            val opening = profile?.direct(IrMediaPower.on.toSet())
            val closing = profile?.direct(IrMediaPower.off.toSet())
            val toggle = profile?.direct(IrMediaPower.toggle.toSet())
            val variants = profile?.states.orEmpty()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (variants.isNotEmpty() || opening != null) Button(onClick = { control(JSONObject().put("power", true)) }, enabled = !disabled) { Text("开机") }
                if (closing != null) OutlinedButton(onClick = { control(JSONObject().put("power", false)) }, enabled = !disabled) { Text("关机") }
                if (toggle != null) OutlinedButton(onClick = { control(JSONObject().put("command", toggle.path)) }, enabled = !disabled) { Text("切换开关") }
            }
            if (toggle != null && opening == null && closing == null)
                Text("此方案只有电源切换键，重复点击可能撤销上次操作。", style = MaterialTheme.typography.bodySmall)
            if (expanded) {
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                if (variants.isNotEmpty()) {
                    RemoteChoice("模式", selected.mode.orEmpty(), variants.mapNotNull { it.state.mode }.distinct(), disabled) { value ->
                        selected = variants.filter { it.state.mode == value }.let { list -> list.firstOrNull { it.state.temperature == selected.temperature && it.state.fan == selected.fan } ?: list.first() }.state
                    }
                    val modeVariants = variants.filter { it.state.mode == selected.mode }
                    RemoteChoice("风速", selected.fan.orEmpty(), modeVariants.mapNotNull { it.state.fan }.distinct(), disabled) { value ->
                        selected = modeVariants.filter { it.state.fan == value }.let { list -> list.firstOrNull { it.state.temperature == selected.temperature } ?: list.first() }.state
                    }
                    val fanVariants = modeVariants.filter { it.state.fan == selected.fan }
                    val swings = fanVariants.mapNotNull { it.state.swing }.distinct()
                    if (swings.isNotEmpty()) RemoteChoice("扫风", selected.swing.orEmpty(), swings, disabled) { value ->
                        selected = fanVariants.filter { it.state.swing == value }.let { list -> list.firstOrNull { it.state.temperature == selected.temperature } ?: list.first() }.state
                    }
                    val exact = fanVariants.filter { it.state.swing == selected.swing }
                    val temperatures = exact.mapNotNull { it.state.temperature }.distinct().sorted()
                    if (temperatures.isNotEmpty()) {
                        Text("${formatTemperature(selected.temperature)} °${profile?.unit ?: "C"}", style = MaterialTheme.typography.headlineMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val index = temperatures.indexOf(selected.temperature)
                            OutlinedButton(onClick = { selected = exact.first { it.state.temperature == temperatures[index - 1] }.state }, enabled = !disabled && index > 0) { Text("－") }
                            RemoteChoice("温度", formatTemperature(selected.temperature), temperatures.map(::formatTemperature), disabled, Modifier.weight(1f)) { value ->
                                selected = exact.first { formatTemperature(it.state.temperature) == value }.state
                            }
                            OutlinedButton(onClick = { selected = exact.first { it.state.temperature == temperatures[index + 1] }.state }, enabled = !disabled && index >= 0 && index < temperatures.lastIndex) { Text("＋") }
                        }
                    }
                    val choice = exact.singleOrNull { it.state == selected.copy(power = true) }
                    val saveOnly = !device.temperatureTurnsOn && profile?.panelState(device)?.power == false
                    Button(onClick = { choice?.let { control(JSONObject().put("command", it.path)) } },
                        enabled = !disabled && choice != null, modifier = Modifier.fillMaxWidth()) {
                        Text(if (saveOnly) "保存下次开机设定" else "发送设定")
                    }
                    Text(if (saveOnly) "当前记录为关机，保存设定不会开机或发码。"
                        else "加减和选择只修改面板，点击发送设定才发码。请观察家电是否响应。", style = MaterialTheme.typography.bodySmall)
                }
                val actions = profile?.actions().orEmpty().filterNot { it == opening || it == closing || it == toggle }
                if (actions.isNotEmpty()) {
                    OutlinedTextField(search, { search = it }, label = { Text("搜索按键") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val visible = actions.filter { search.isBlank() || it.label.contains(search, true) || it.path.contains(search, true) }
                    visible.drop(actionPage * 12).take(12).chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { row.forEach { command ->
                            OutlinedButton(onClick = { control(JSONObject().put("command", command.path)) }, enabled = !disabled, modifier = Modifier.weight(1f)) { Text(command.label) }
                        } }
                    }
                    if (visible.size > 12) Row {
                        TextButton(onClick = { actionPage-- }, enabled = actionPage > 0) { Text("上一页") }
                        TextButton(onClick = { actionPage++ }, enabled = (actionPage + 1) * 12 < visible.size) { Text("下一页") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许胖嘟控制整套遥控器", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(device.allowed, { allow -> run { home.authorizeRemote(device.id, allow); if (allow) onAiEnabled(); "授权已保存。" } }, enabled = !disabled)
                }
                TextButton(onClick = { settings = !settings }) { Text(if (settings) "收起设备设置" else "设备设置") }
                if (settings) {
                    OutlinedTextField(room, { room = it.take(80) }, label = { Text("房间") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(aliases, { aliases = it.take(300) }, label = { Text("别名，用逗号分隔") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (variants.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) { Text("关机时调温同时开机", Modifier.weight(1f)); Switch(turnOn, { turnOn = it }, enabled = !disabled) }
                    OutlinedButton(onClick = { run { home.configureRemote(device.id, room, aliases.split('，', ',').map(String::trim).filter(String::isNotBlank), turnOn); "设备设置已保存。" } }, enabled = !disabled) { Text("保存设置") }
                    if (variants.isNotEmpty()) OutlinedButton(onClick = { run { home.synchronizeRemoteState(device.id, selected); "已按你的选择同步设定，未发射信号。" } }, enabled = !disabled) { Text("把面板设定记为当前设定") }
                    TextButton(onClick = { run { home.forgetRemoteState(device.id); "已标记状态未知。" } }, enabled = !disabled) { Text("原遥控器改过设置 / 状态未知") }
                    Text("SmartIR ${device.code} · ${profile?.commands?.size ?: 0}条指令 · ${profile?.rejected?.size ?: 0}条不可解码 · 固定方案快照", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onRemove, enabled = !disabled) { Text("删除遥控器") }
                }
            }
        }
    }
}

@Composable
private fun RemoteChoice(label: String, selected: String, values: List<String>, disabled: Boolean,
    modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, enabled = !disabled && values.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("$label：${remoteValueLabel(selected)}") }
        DropdownMenu(open, { open = false }, modifier = Modifier.heightIn(max = 280.dp)) {
            values.forEach { value -> DropdownMenuItem(text = { Text(remoteValueLabel(value)) }, onClick = { onSelect(value); open = false }) }
        }
    }
}
internal fun formatTemperature(value: Double?): String = value?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } ?: "—"
internal fun remoteValueLabel(value: String): String = mapOf("cool" to "制冷", "heat" to "制热", "dry" to "除湿", "fan_only" to "送风", "auto" to "自动", "heat_cool" to "冷暖", "low" to "低", "mid" to "中", "medium" to "中", "high" to "高", "on" to "开", "off" to "关")[value] ?: value
internal fun remoteStateLabel(state: IrRemoteState?): String = state?.let { s -> listOfNotNull(
    s.power?.let { if (it) "开" else "关" }, s.mode?.let(::remoteValueLabel), s.temperature?.let { "${formatTemperature(it)}°" }, s.fan?.let { "${remoteValueLabel(it)}风" }, s.swing?.let { "扫风${remoteValueLabel(it)}" }).joinToString(" · ").ifBlank { "未知" } } ?: "未知"

@Composable
internal fun UpgradeRemoteDialog(home: HomeTools, device: IrPairedDevice, onDismiss: () -> Unit, onAiEnabled: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val state by home.state.collectAsState()
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf<SmartIrPreset?>(null) }
    var confirmed by remember { mutableStateOf(emptySet<String>()) }
    var pending by remember { mutableStateOf<IrPairingAction?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var allow by remember { mutableStateOf(true) }
    LaunchedEffect(device.id) {
        try {
            val kind = SmartIrKind.entries.single { it.directory == device.kind }
            val loaded = SmartIrRepository(context).preset(SmartIrEntry(kind, device.code, device.brand, ""))
            val old = state.irProfile?.commands.orEmpty().filter { it.id in device.commandIds }
            val matched = loaded.commands.filter { c -> old.any { it.pattern == c.pattern && it.carrierHz == 38000 } }.map { it.path }.toSet()
            require(old.isNotEmpty() && old.all { key -> loaded.commands.any { it.pattern == key.pattern } }) { "原按键与当前码库不一致，请保留原设备并重新添加遥控器。" }
            preset = loaded; confirmed = matched
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "未读取到原方案。" }
    }
    val actions = preset?.let(IrPairingPlanner::actions).orEmpty()
    val ready = preset?.let { IrRemoteProfile.from(it).matchingReady(confirmed) } == true
    AlertDialog(onDismissRequest = { if (!working) onDismiss() }, title = { Text("补全${device.name}") }, text = {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("保留原按键，核对原方案后补齐温度、模式和风速。保存时单独授权整套控制。")
            if (preset == null && error.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
            actions.forEach { action ->
                OutlinedButton(onClick = { scope.launch {
                    working = true
                    try { val result = home.previewIr(IrPairingPlanner.command(requireNotNull(preset), action, device.name))
                        check(result.optBoolean("signal_sent")) { "未确认发码成功，请观察设备。" }; pending = action
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "试用未完成。" }
                    finally { working = false }
                } }, enabled = !working && pending == null) { Text("${action.label}${if (action.path in confirmed) " ✓" else ""}") }
            }
            pending?.let { action ->
                Text("设备对这个按键有反应吗？")
                Row { TextButton(onClick = { confirmed = confirmed + action.path; pending = null }) { Text("有反应") }
                    TextButton(onClick = { confirmed = confirmed - action.path; pending = null; error = "此项不匹配，建议重新添加遥控器。" }) { Text("没反应") } }
            }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("允许胖嘟控制整套", Modifier.weight(1f)); Switch(allow, { allow = it }, enabled = !working) }
            if (!ready) Text("确认一个温度设定及关机键后可保存。", style = MaterialTheme.typography.bodySmall)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { TextButton(onClick = { scope.launch {
        working = true
        try { home.saveRemote(requireNotNull(preset), confirmed, device.name, allow, device.id); if (allow) onAiEnabled(); onDismiss() }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "未保存。" }
        finally { working = false }
    } }, enabled = !working && ready && pending == null) { Text("保存完整遥控器") } }, dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("返回") } })
}
