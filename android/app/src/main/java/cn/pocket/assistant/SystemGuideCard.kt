package cn.pocket.assistant

import android.content.Context
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.device.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SystemGuideCard(status: BackgroundStatus, notifications: Boolean, overlay: Boolean,
                             revision: Int, accessibility: Boolean, refresh: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("background_guide", Context.MODE_PRIVATE) }
    var rom by remember { mutableStateOf(RomInfo.detect(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.VERSION.RELEASE)) }
    var steps by remember { mutableStateOf<List<GuideItem>>(emptyList()) }
    LaunchedEffect(context) {
        val result = withContext(Dispatchers.IO) {
            val device = SystemGuide.identify()
            val configs = runCatching { context.assets.open("background_guide.json").bufferedReader().use { it.readText() } }.getOrDefault("")
            device to vendorSteps(device.guide, Build.VERSION.SDK_INT, configs)
        }
        rom = result.first
        steps = result.second
    }
    val prefix = "checked.${rom.guide}.${rom.name}.${rom.version}.${rom.android}."
    var manual by remember(prefix) {
        mutableStateOf(GuideStep.entries.filter { prefs.getBoolean(prefix + it.name, false) }.toSet())
    }
    val history = remember(revision, accessibility) {
        AccessSwitchHistory.record(context)
        AccessSwitchHistory.recent(context)
    }
    var message by remember { mutableStateOf("") }
    SystemGuideContent(rom.label, status, steps, mapOf(
        GuideStep.BATTERY to status.exempt, GuideStep.NOTIFICATIONS to notifications, GuideStep.OVERLAY to overlay
    ), manual, history, message, { step, checked ->
        manual = if (checked) manual + step else manual - step
        prefs.edit().putBoolean(prefix + step.name, checked).apply()
    }, { item -> message = SystemGuide.open(context, item) }, refresh)
}

@Composable
internal fun SystemGuideContent(label: String, status: BackgroundStatus, steps: List<GuideItem>,
    checks: Map<GuideStep, Boolean>, manual: Set<GuideStep>, history: List<AccessChange>, message: String,
    onMark: (GuideStep, Boolean) -> Unit, onSettings: (GuideItem) -> Unit, refresh: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val done = steps.count { checks[it.step] ?: (it.step in manual) }
    val lastOff = history.lastOrNull { !it.enabled }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().testTag("system-guide").clickable { expanded = !expanded }.heightIn(min = 52.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("本机系统 · $label", style = MaterialTheme.typography.titleSmall)
                    Text(status.status, style = MaterialTheme.typography.bodySmall)
                    if (steps.isNotEmpty()) Text("保持后台运行 · 已核对 $done / ${steps.size}", style = MaterialTheme.typography.labelSmall)
                }
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    if (expanded) "收起指引" else "后台设置指引")
            }
            if (expanded) {
                Text(status.detail, style = MaterialTheme.typography.bodySmall)
                Text("按需设置。手动勾选仅记录你已核对的项目。", style = MaterialTheme.typography.bodySmall)
                steps.forEach { item ->
                    val auto = checks[item.step]
                    val marked = auto ?: (item.step in manual)
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (auto == null) {
                            Checkbox(marked, onCheckedChange = { onMark(item.step, it) },
                                modifier = Modifier.testTag("manual-${item.step.name}"))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(item.step.title, style = MaterialTheme.typography.bodyMedium)
                            Text(when (auto) {
                                true -> "系统已允许"
                                false -> "系统未允许"
                                null -> if (marked) "已手动核对" else "手动核对"
                            }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (item.step != GuideStep.RECENTS) TextButton(onClick = { onSettings(item) },
                            modifier = Modifier.testTag("settings-${item.step.name}")) { Text("去设置") }
                    }
                    Text(item.hint, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                Text("无障碍 · 过去 24 小时", style = MaterialTheme.typography.titleSmall)
                if (lastOff == null) Text("未观察到关闭记录。", style = MaterialTheme.typography.bodySmall)
                else {
                    val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    val count = history.count { !it.enabled }
                    Text("观察到关闭 $count 次，最近一次在 ${time.format(Date(lastOff.at))}。", style = MaterialTheme.typography.bodySmall)
                    history.lastOrNull { it.enabled && it.at >= lastOff.at }?.let {
                        Text("再次开启于 ${time.format(Date(it.at))}。", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("只记录检测到的开关变化。关闭原因未知，胖嘟不会擅自开启。", style = MaterialTheme.typography.labelSmall)
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = refresh) { Text("重新检查") }
            }
        }
    }
}
