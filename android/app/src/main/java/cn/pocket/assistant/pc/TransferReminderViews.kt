package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PendingTransfers(
    entries: List<TransferReminder>,
    choose: (TransferReminder) -> Unit,
    discard: (TransferReminder) -> Unit
) {
    if (entries.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var clearing by remember(entries) { mutableStateOf<TransferReminder?>(null) }
    var showAll by remember(entries) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("file-pending")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("待核对 · ${entries.size} 项", style = type.titleSmall, color = colors.primary)
            Text("重选原文件和目录，校验一致后续传。手机暂存和提示在 24 小时后到期。",
                style = type.bodySmall, color = colors.onSurfaceVariant)
            val visible = if (showAll) entries else entries.take(2)
            for (entry in visible) {
                HorizontalDivider()
                val sent = entry.sending
                val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.updated))
                Text((if (sent) "手机 → 电脑" else "电脑 → 手机") + "  ·  " + time, style = type.labelLarge)
                Text((if (sent) "上次发送 " else "手机暂存 ") +
                    "${transferSize(entry.position)} / ${transferSize(entry.total)}", style = type.bodyMedium)
                val notice = when {
                    sent && entry.position == entry.total -> "未确认电脑保存回执。请先核对电脑目录，避免重复发送。"
                    entry.position == entry.total -> "暂存已满，请先核对接收目录，避免重复保存。"
                    sent -> "电脑也需选择原接收目录，实际进度以电脑校验为准。"
                    else -> "电脑也需重选同一文件并确认。"
                }
                Text(notice, style = type.bodySmall, color = colors.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    FilledTonalButton({ choose(entry) }, Modifier.testTag("file-reselect")) {
                        Text(if (sent) "重选原文件" else "重选原目录")
                    }
                    TextButton({ clearing = entry }, Modifier.testTag("file-clear")) {
                        Text(if (sent) "移除提示" else "清理暂存")
                    }
                }
            }
            if (entries.size > 2) TextButton({ showAll = !showAll }) {
                Text(if (showAll) "收起" else "查看全部 ${entries.size} 项")
            }
        }
    }
    clearing?.let { entry ->
        AlertDialog(
            onDismissRequest = { clearing = null },
            title = { Text(if (entry.sending) "移除这条发送提示？" else "清理这份手机暂存？") },
            text = {
                Text(if (entry.sending) "只移除此提示。手机原文件和电脑上的文件都将保留。"
                    else "将删除手机内的 ${transferSize(entry.position)} 私有暂存，之后需要重新接收。" +
                        "已保存的文件和电脑原件将保留。")
            },
            confirmButton = {
                TextButton({ clearing = null; discard(entry) }, Modifier.testTag("file-confirm-clear")) {
                    Text(if (entry.sending) "确认移除" else "确认清理", color = colors.error)
                }
            },
            dismissButton = { TextButton({ clearing = null }) { Text("取消") } }
        )
    }
}
