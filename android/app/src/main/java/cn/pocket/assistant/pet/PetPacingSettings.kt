package cn.pocket.assistant.pet

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun PetPacingSettings(prefs: PetPreferences) {
    var activity by remember { mutableFloatStateOf(prefs.activity.toFloat()) }
    var speed by remember { mutableFloatStateOf(prefs.speed) }
    var duration by remember { mutableFloatStateOf(prefs.actionSeconds.toFloat()) }
    var interval by remember { mutableFloatStateOf(prefs.intervalSeconds.toFloat()) }
    var quiet by remember { mutableStateOf(prefs.quietEnabled) }
    var start by remember { mutableIntStateOf(prefs.quietStartHour) }
    var end by remember { mutableIntStateOf(prefs.quietEndHour) }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text("动作节奏", style = MaterialTheme.typography.titleSmall)
        Text("单击宠物暂停 / 恢复，双击或长按悬浮宠物打开聊天菜单；拖动移动位置。壁纸模式的双击进入语音聊天，是否收到手势取决于桌面。", style = MaterialTheme.typography.bodySmall)
        Text("活动程度 · ${activity.toInt()}%", style = MaterialTheme.typography.bodySmall)
        Slider(activity, { activity = it }, valueRange = 0f..100f, onValueChangeFinished = { prefs.activity = activity.toInt() })
        Text("0% 时主要观察、坐下和休息；调高会更常散步。", style = MaterialTheme.typography.labelSmall)
        Text("移动速度 · ${String.format(Locale.ROOT, "%.2f", speed)} 倍", style = MaterialTheme.typography.bodySmall)
        Slider(speed, { speed = it }, valueRange = .25f..2f, onValueChangeFinished = { prefs.speed = speed })
        Text("动作时长基准 · ${duration.toInt()} 秒", style = MaterialTheme.typography.bodySmall)
        Slider(duration, { duration = it }, valueRange = 2f..30f, onValueChangeFinished = { prefs.actionSeconds = duration.toInt() })
        Text("散步、招呼和休息按各自动作比例变化；每次动作之间回到站立呼吸。", style = MaterialTheme.typography.labelSmall)
        Text("动作间隔 · ${interval.toInt()} 秒", style = MaterialTheme.typography.bodySmall)
        Slider(interval, { interval = it }, valueRange = 1f..60f, onValueChangeFinished = { prefs.intervalSeconds = interval.toInt() })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("安静时段自动暂停", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Switch(quiet, { quiet = it; prefs.quietEnabled = it })
        }
        if (quiet) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HourPicker("开始", start) { start = it; prefs.quietStartHour = it }
                HourPicker("结束", end) { end = it; prefs.quietEndHour = it }
            }
            Text(if (start == end) "起止相同表示全天安静。" else "按手机本地时间 $start:00 至 $end:00 暂停自主动作，支持跨午夜；时段结束自动恢复。", style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun HourPicker(label: String, hour: Int, changed: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text("$label ${hour.toString().padStart(2, '0')}:00") }
        DropdownMenu(expanded, { expanded = false }) {
            (0..23).forEach { value -> DropdownMenuItem(text = { Text("${value.toString().padStart(2, '0')}:00") }, onClick = { changed(value); expanded = false }) }
        }
    }
}
