package cn.pocket.assistant.privacy

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * T09-08 “设置 → 隐私记录”: 每次读屏/读通知/读短信的本地流水，按 App 撤销，读屏限流设置。
 */
@Composable
fun PrivacySettingsScreen() {
    val context = LocalContext.current.applicationContext
    val center = remember(context) { PrivacyCenter.get(context) }
    var entries by remember { mutableStateOf(center.ledger.load()) }
    var limit by remember { mutableStateOf(center.limiter.limit) }
    var acknowledged by remember { mutableStateOf(!center.notice.shouldShow(RiskNoticeGate.SHOP_READ)) }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("隐私记录", style = MaterialTheme.typography.titleMedium)
        Text(
            "这里记录胖嘟读过的通知、短信和读屏动作，只存在本机。撤销会删除这类记录，并把你带到系统设置关掉对应授权——系统权限只能由你自己关闭。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!acknowledged) {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("读屏风险说明", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(RiskNoticeGate.TEXT, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            center.notice.acknowledge(RiskNoticeGate.SHOP_READ); acknowledged = true
                        }) { Text("知道了，继续", fontSize = 12.sp) }
                        TextButton(onClick = { }) { Text("先不用", fontSize = 12.sp) }
                    }
                }
            }
        }

        Text("读屏频率（每个平台每小时）", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(2, 4, 6).forEach { n ->
                FilterChip(
                    selected = limit == n,
                    onClick = { center.limiter.limit = n; limit = center.limiter.limit },
                    label = { Text("$n 次", fontSize = 12.sp) }
                )
            }
        }
        Text("上限固定为 6 次，只能调小，不能调大。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider()
        Text("最近的读取记录（最多 ${PrivacyLedger.MAX_ENTRIES} 条）", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        if (entries.isEmpty()) {
            Text("还没有记录。授权通知/短信读取后，这里会出现对应条目。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val grouped = entries.groupBy { it.app }
        grouped.forEach { (app, list) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(app, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text("${list.size} 条 · 最近 ${format(list.first().time)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = {
                    center.revoke(app)
                    entries = center.ledger.load()
                    openNotificationAccessSettings(context)
                }) { Text("撤销", fontSize = 12.sp) }
            }
            list.take(3).forEach {
                Text("· ${format(it.time)} 读取「${it.what}」，用于${it.purpose}", fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider()
        }
        if (entries.isNotEmpty()) {
            TextButton(onClick = { center.ledger.clear(); entries = emptyList() }) { Text("清空全部记录", fontSize = 12.sp) }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun format(millis: Long): String =
    SimpleDateFormat("M-d HH:mm", Locale.CHINA).format(Date(millis))

private fun openNotificationAccessSettings(context: android.content.Context) {
    runCatching {
        context.startActivity(
            android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
