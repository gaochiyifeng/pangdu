package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextOptions
import cn.pocket.assistant.core.ModelContextLimits
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

@Composable
fun ContextSettingsScreen(vm: AssistantViewModel, onSaved: (() -> Unit)? = null) {
    val available = vm.data.connections.filter { it.ready && it.models.isNotEmpty() }
    var connectionId by remember { mutableStateOf(vm.selected?.connection?.id ?: available.firstOrNull()?.connection?.id) }
    val record = available.firstOrNull { it.connection.id == connectionId } ?: available.firstOrNull()
    var modelId by remember(record?.connection?.id) { mutableStateOf(vm.model?.id?.takeIf { id -> record?.models?.any { it.id == id } == true } ?: record?.models?.firstOrNull()?.id) }
    val model = record?.models?.firstOrNull { it.id == modelId } ?: record?.models?.firstOrNull()
    var connectionMenu by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val saved = remember(record?.connection?.id, record?.connection?.platformId, model?.id, vm.contextRevision) {
        if (record != null && model != null) vm.contextOptions(record.connection.id, model.id) else ContextOptions()
    }
    var manual by remember(record?.connection?.id, model?.id, saved) { mutableStateOf(saved.manualContextWindow?.toString().orEmpty()) }
    var automatic by remember(record?.connection?.id, model?.id, saved) { mutableStateOf(saved.autoSummarize) }
    var threshold by remember(record?.connection?.id, model?.id, saved) { mutableStateOf(saved.compactionPercent.toFloat()) }
    var scope by remember(record?.connection?.id, model?.id) { mutableStateOf("model") }
    var advanced by remember { mutableStateOf(false) }
    if (record == null || model == null) {
        Text("连接并验证模型后即可设置。", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
        return
    }

    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun dismissKeyboard() {
        focus.clearFocus(force = true)
        keyboard?.hide()
    }
    var message by remember(record.connection.id, model.id) { mutableStateOf("") }
    var error by remember(record.connection.id, model.id) { mutableStateOf(false) }
    fun resetFeedback() { message = ""; error = false }
    val value = manual.trim().toIntOrNull()
    val options = ContextOptions(value, automatic, threshold.roundToInt())
    val limits = remember(model) { ModelContextLimits.stored(model) }
    val preview = remember(record.connection, model, options) { ContextBudget.resolve(record.connection, model, options) }
    val source = remember(record.connection.id, record.connection.platformId, model.id, vm.contextRevision) {
        vm.contextSource(record.connection.id, model.id)
    }
    val ceiling = ContextBudget.windowCeiling(limits, preview.outputReserve)
    val localOnly = limits.total == null && limits.input == null
    val validation = when {
        manual.isNotBlank() && (value == null || value !in ContextBudget.MIN_MANUAL_CONTEXT..ContextBudget.MAX_MANUAL_CONTEXT) ->
            "请输入 ${ContextBudget.MIN_MANUAL_CONTEXT}–${ContextBudget.MAX_MANUAL_CONTEXT} 的整数，或留空。"
        value != null && !localOnly && value > ceiling -> "不能超过当前中转上限 $ceiling。"
        else -> null
    }
    fun write(change: () -> Unit): Boolean {
        dismissKeyboard()
        val revision = vm.contextRevision
        val success = try {
            change()
            vm.contextRevision != revision
        } catch (_: Exception) { false }
        error = !success
        if (!success) message = "未能保存设置，请检查本机存储后重试。"
        return success
    }
    fun showEffective(effective: ContextOptions) {
        manual = effective.manualContextWindow?.toString().orEmpty()
        automatic = effective.autoSummarize
        threshold = effective.compactionPercent.toFloat()
        scope = "model"
    }
    fun inherit() {
        if (!write { vm.inheritContextOptions(record.connection.id, model.id) }) return
        showEffective(vm.contextOptions(record.connection.id, model.id))
        message = "已清除此模型覆盖，恢复继承"
    }
    fun save() {
        if (validation != null) {
            dismissKeyboard()
            error = true
            message = validation
            return
        }
        if (!write {
            vm.saveContextOptions(record.connection.id, model.id, options, scope)
            if (scope == "model") check(vm.contextOptions(record.connection.id, model.id) == options)
        }) return
        val effective = vm.contextOptions(record.connection.id, model.id)
        message = when {
            scope == "model" -> "已保存，下次请求生效"
            effective == options -> "已保存默认设置，下次请求生效"
            else -> "已保存默认设置。当前模型仍使用优先级更高的设置。"
        }
        showEffective(effective)
        onSaved?.invoke()
    }

    // Only the form scrolls. Keep feedback and Save above the IME in both the sheet and full page.
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("上下文与压缩", style = MaterialTheme.typography.titleMedium)
            Box {
                TextButton(onClick = { dismissKeyboard(); connectionMenu = true }) { Text("${record.connection.name} ▾") }
                DropdownMenu(connectionMenu, { connectionMenu = false }) {
                    available.forEach { item -> DropdownMenuItem(text = { Text(item.connection.name) }, onClick = { connectionId = item.connection.id; connectionMenu = false }) }
                }
            }
            OutlinedButton(onClick = { dismissKeyboard(); query = ""; modelMenu = true }, modifier = Modifier.fillMaxWidth()) { Text("${model.name} ▾") }
            Text(when {
                limits.total != null -> "中转总窗口：${limits.total} token" + (limits.input?.let { " · 输入上限 $it" } ?: "")
                limits.input != null -> "中转输入上限：${limits.input} token（未提供总窗口）"
                else -> "中转未声明窗口 · 本机预算 $ceiling"
            }, style = MaterialTheme.typography.bodySmall)
            Text(source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(manual, { manual = it; resetFeedback() }, label = { Text("使用长度") },
                placeholder = { Text(if (localOnly) "使用本机预算" else "跟随中转上限") },
                trailingIcon = {
                    if (manual.isNotEmpty()) TextButton(onClick = {
                        dismissKeyboard()
                        manual = ""
                        resetFeedback()
                    }, modifier = Modifier.testTag("context-follow-upstream")) { Text(if (localOnly) "恢复默认" else "跟随上限") }
                },
                supportingText = { Text(when {
                    localOnly -> "中转未声明窗口，默认 ${ContextBudget.DEFAULT_CONTEXT_WINDOW}，可按模型真实上限手动调整（最高 ${ContextBudget.MAX_MANUAL_CONTEXT}）。"
                    limits.total == null -> "留空跟随中转。计入输出预留后，本机总预算上限为 $ceiling。"
                    else -> "使用长度含输出预留，留空跟随中转上限。"
                }) },
                singleLine = true, isError = error && validation != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { dismissKeyboard() }),
                modifier = Modifier.fillMaxWidth().testTag("context-window-input"))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("自动压缩", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(automatic, { automatic = it; resetFeedback() }, modifier = Modifier.testTag("context-auto-compress"))
            }
            Text("预算 ${preview.contextWindow} · 可用输入 ${preview.inputBudget} · 输出预留 ${preview.outputReserve} · 安全余量 ${preview.safetyReserve}",
                modifier = Modifier.testTag("context-budget-preview"), style = MaterialTheme.typography.bodySmall)
            Text("同一中转的同一模型共享设置。各对话的历史和摘要独立。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级设置" else "高级设置") }
            if (advanced) {
                Text("保存范围", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("model" to "当前模型", "connection" to "此中转", "provider" to "厂家默认").forEach { (id, label) ->
                        FilterChip(scope == id, { scope = id; resetFeedback() }, label = { Text(label) })
                    }
                }
                if (scope != "model") Text("作为未单独设置模型的默认值；已有模型覆盖继续保留。", style = MaterialTheme.typography.labelSmall)
                Text("压缩触发：历史预算的 ${options.compactionPercent}%", style = MaterialTheme.typography.bodySmall)
                Slider(threshold, { threshold = it; resetFeedback() }, valueRange = 50f..95f, steps = 44, enabled = automatic,
                    modifier = Modifier.testTag("context-compression-threshold"))
                Text("预算包含系统提示、工具和附件。用量以实际请求为准，压缩后原消息保留在本机。", style = MaterialTheme.typography.bodySmall)
                Text("能力来源：当前连接的模型列表" + if (model.capabilitiesFetchedAtMillis > 0) " · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(model.capabilitiesFetchedAtMillis))}" else " · 尚无同步时间", style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = { inherit() }) { Text("清除此模型覆盖") }
            }
            if (validation == null && preview.blockedReason != null) Text(preview.blockedReason,
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (record.connection.id == vm.data.selectedConnection && model.id == vm.data.selectedModel) {
                TextButton(onClick = vm::compactCurrentConversation, enabled = !vm.busy && vm.compactingConversation == null && vm.history.isNotEmpty()) {
                    Text(if (vm.compactingConversation != null) "正在压缩…" else "立即压缩当前对话")
                }
                Text("立即压缩使用已保存的设置。模型摘要计入用量，原聊天保留在本机。", style = MaterialTheme.typography.labelSmall)
                CompressedHistoryAccess(vm)
            }
        }
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            if (message.isNotBlank()) Text(message,
                modifier = Modifier.testTag(if (error) "context-error" else "context-saved")
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall)
            Button(onClick = { save() }, enabled = !vm.loading,
                modifier = Modifier.fillMaxWidth().testTag("context-save")) { Text("保存设置") }
        }
    }
    if (modelMenu) AlertDialog(onDismissRequest = { modelMenu = false }, title = { Text("选择模型") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(query, { query = it }, label = { Text("搜索模型") }, singleLine = true)
            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                items(record.models.filter { query.isBlank() || "${it.id} ${it.name}".contains(query, true) }, key = { it.id }) { item ->
                    TextButton(onClick = { modelId = item.id; modelMenu = false }, modifier = Modifier.fillMaxWidth()) { Text(item.name) }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { modelMenu = false }) { Text("关闭") } })
}
