package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.home.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun HomeScenesPanel(home: HomeTools, disabled: Boolean, run: (suspend () -> String) -> Unit) {
    val state by home.state.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf(emptyList<HomeSceneStep>()) }
    var target by remember { mutableStateOf("") }
    var operation by remember { mutableStateOf("turn_off") }
    var argument by remember { mutableStateOf("24") }
    var targetMenu by remember { mutableStateOf(false) }
    var actionMenu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var allow by remember { mutableStateOf(true) }
    val remotes = state.remoteDevices.filter { it.allowed }
    val entities = state.entities.filter { it.id in state.allowedEntities }
    val remote = remotes.firstOrNull { it.id == target }
    val entity = entities.firstOrNull { it.id == target }
    val names = (remotes.map { it.id to it.name } + entities.map { it.id to it.name }).toMap()
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起场景与计划" else "场景与计划") }
    if (!expanded) return
    Text("多个家电按顺序执行；遇到失败或未知结果停止，不重发前面的动作。", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { adding = !adding }, enabled = !disabled) { Text(if (adding) "收起新场景" else "添加场景") }
    if (adding) {
        var profile by remember(remote?.id, remote?.profileHash) { mutableStateOf<IrRemoteProfile?>(null) }
        LaunchedEffect(remote?.id, remote?.profileHash) {
            if (remote != null) {
                try { profile = home.remoteProfile(remote.id) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "读取遥控方案失败。" }
            }
        }
        val remoteActions = remember(profile, remote) {
            val p = profile
            buildMap<String, Pair<String, JSONObject>> {
                if (remote == null || p == null) return@buildMap
                if (p.states.isNotEmpty() || p.direct(IrMediaPower.on.toSet()) != null)
                    put("turn_on", "开启" to JSONObject().put("power", true))
                if (p.direct(IrMediaPower.off.toSet()) != null)
                    put("turn_off", "关闭" to JSONObject().put("power", false))
                val setting = p.panelState(remote).copy(power = true)
                p.states.singleOrNull { it.state == setting }?.let {
                    put("saved_setting", "使用已保存的设定" to JSONObject().put("command", it.path))
                }
                p.direct(IrMediaPower.toggle.toSet())?.let {
                    put("power_toggle", "切换电源" to JSONObject().put("command", it.path))
                }
                if (p.kind == "media_player") {
                    p.direct(setOf("volume_up", "volumeup"))?.let { put("volume_up", "音量加" to JSONObject().put("command", it.path)) }
                    p.direct(setOf("volume_down", "volumedown"))?.let { put("volume_down", "音量减" to JSONObject().put("command", it.path)) }
                    p.direct(setOf("mute"))?.let { put("mute", "静音键" to JSONObject().put("command", it.path)) }
                }
            }
        }
        val actions = if (remote != null) remoteActions.keys.toList() else entity?.let { HomePolicy.availableActions(it, state.services) }.orEmpty()
        fun labelFor(value: String) = remoteActions[value]?.first ?: sceneActionLabel(value)
        OutlinedTextField(name, { name = it.take(60) }, label = { Text("场景名称，例如睡觉") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Box {
            OutlinedButton(onClick = { targetMenu = true }, enabled = !disabled) { Text(names[target] ?: "选择已授权家电") }
            DropdownMenu(targetMenu, { targetMenu = false }, modifier = Modifier.heightIn(max = 260.dp)) {
                names.forEach { (id, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { target = id; targetMenu = false; operation = "turn_off"; error = "" }) }
            }
        }
        Box {
            OutlinedButton(onClick = { actionMenu = true }, enabled = !disabled && actions.isNotEmpty()) { Text(if (operation in actions) labelFor(operation) else "选择操作") }
            DropdownMenu(actionMenu, { actionMenu = false }, modifier = Modifier.heightIn(max = 260.dp)) {
                actions.forEach { value -> DropdownMenuItem(text = { Text(labelFor(value)) }, onClick = { operation = value; actionMenu = false }) }
            }
        }
        if (remote != null && operation == "saved_setting") {
            Text("加入设定 · ${remoteStateLabel(profile?.panelState(remote)?.copy(power = null))}", style = MaterialTheme.typography.bodySmall)
            if (!remote.temperatureTurnsOn) Text("执行时若记录为关机，只保存下次开机设定。", style = MaterialTheme.typography.bodySmall)
        }
        if (remote != null && operation == "power_toggle")
            Text("切换一次电源，无法指定开启或关闭。重复执行可能反转上次操作。", style = MaterialTheme.typography.bodySmall)
        val needsValue = operation !in setOf("turn_on", "turn_off", "saved_setting")
        if (entity != null && needsValue) {
            OutlinedTextField(argument, { argument = it }, label = { Text(if (operation == "set_temperature" && entity.state == "heat_cool") "下限,上限，例如23,24" else "参数值") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            val field = operation.removePrefix("set_")
            entity.attributes.optJSONArray("${field}s")?.let { choices -> Text("可选：${(0 until choices.length()).joinToString("、") { choices.getString(it) }}", style = MaterialTheme.typography.bodySmall) }
        }
        OutlinedButton(onClick = {
            try {
                require(draft.size < 20) { "最多20步。" }; require(operation in actions) { "请选择此设备支持的操作。" }
                val step = if (remote != null) {
                    val data = remoteActions.getValue(operation).second
                    HomeSceneStep("native_ir", remote.id, "remote", data.toString())
                } else {
                    requireNotNull(entity)
                    val data = when (operation) {
                        "set_temperature" -> if (entity.state == "heat_cool") {
                            val split = argument.split(',', '，'); require(split.size == 2)
                            JSONObject().put("target_temp_low", split[0].trim().toDouble()).put("target_temp_high", split[1].trim().toDouble())
                        } else JSONObject().put("temperature", argument.toDouble())
                        "set_hvac_mode" -> JSONObject().put("hvac_mode", argument.trim())
                        "set_fan_mode", "set_swing_mode", "set_preset_mode" -> JSONObject().put(operation.removePrefix("set_"), argument.trim())
                        "set_humidity" -> JSONObject().put("humidity", argument.toInt())
                        "set_percentage" -> JSONObject().put("percentage", argument.toInt())
                        "volume_set" -> JSONObject().put("volume_level", argument.toDouble())
                        "volume_mute" -> JSONObject().put("is_volume_muted", argument.trim().toBooleanStrict())
                        else -> JSONObject()
                    }
                    HomePolicy.action(entity, operation, data, state.services)
                    HomeSceneStep("home_assistant", entity.id, operation, data.toString())
                }
                draft = draft + step; error = ""
            } catch (e: Exception) { error = e.message ?: "参数不正确。" }
        }, enabled = !disabled && operation in actions) { Text("加入步骤") }
        draft.forEachIndexed { index, step ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1}. ${names[step.deviceId] ?: step.deviceId} · ${sceneActionLabel(step.service)} ${step.data}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { draft = draft.filterIndexed { i, _ -> i != index } }) { Text("移除") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) { Text("允许胖嘟执行和安排此场景", Modifier.weight(1f)); Switch(allow, { allow = it }) }
        Button(onClick = { val submitted = draft; val label = name; val grant = allow; run {
            home.saveScene(label, submitted, grant); "场景已保存。"
        } }, enabled = !disabled && draft.isNotEmpty() && name.isNotBlank()) { Text("保存场景") }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    }
    state.scenes.forEach { scene ->
        var minutes by remember(scene.id) { mutableStateOf("30") }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${scene.name} · ${scene.steps.size}步", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许胖嘟执行", Modifier.weight(1f)); Switch(scene.allowed, { value -> run { home.authorizeScene(scene.id, value); "场景授权已更新。" } }, enabled = !disabled)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { run { home.runScene(scene.id, requireAi = false).toString() } }, enabled = !disabled) { Text("立即执行") }
                    TextButton(onClick = { run { home.removeScene(scene.id); "场景和未开始计划已移除。" } }, enabled = !disabled) { Text("删除") }
                }
                OutlinedTextField(minutes, { minutes = it.take(5) }, label = { Text("延时分钟") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { val delay = minutes.toIntOrNull(); if (delay == null) error = "请输入分钟整数。" else run { home.scheduleScene(scene.id, delay) } }, enabled = !disabled && scene.allowed) { Text("安排一次") }
            }
        }
    }
    if (state.scenes.isNotEmpty()) Text("手机计划由系统调度，可能延迟；超时15分钟作废。手机关机、被强停或红外未对准时无法保证执行，离家可靠计划应交给联网家电或固定网关。", style = MaterialTheme.typography.bodySmall)
    state.sceneRuns.takeLast(6).reversed().forEach { item ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp)) {
                Text("${item.scene.name} · ${sceneStatusLabel(item.status)}", style = MaterialTheme.typography.bodyMedium)
                Text(SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.scheduledAt)) + " · " + item.message, style = MaterialTheme.typography.bodySmall)
                if (item.status in setOf("scheduled", "running")) TextButton(onClick = { home.cancelSceneRun(item.id) }) { Text("取消后续") }
                item.results.forEach { raw -> val receipt = JSONObject(raw); Text("${receipt.optInt("step")}. ${receipt.optString("message")}", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
private fun sceneActionLabel(value: String) = mapOf("turn_on" to "开启", "turn_off" to "关闭", "saved_setting" to "使用上次设定", "remote" to "遥控设定", "set_temperature" to "温度", "set_hvac_mode" to "模式", "set_fan_mode" to "风速", "set_swing_mode" to "扫风", "set_preset_mode" to "预设", "set_humidity" to "湿度", "set_percentage" to "风速百分比", "volume_set" to "音量0–1", "volume_mute" to "静音true/false")[value] ?: value
private fun sceneStatusLabel(value: String) = mapOf("scheduled" to "等待", "running" to "执行中", "completed" to "已提交", "partial" to "部分完成", "failed" to "失败", "cancelled" to "已取消", "expired" to "已过期", "unknown" to "结果未知")[value] ?: value
