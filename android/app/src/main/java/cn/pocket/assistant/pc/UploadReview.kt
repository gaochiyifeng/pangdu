package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun UploadDraftChip(item: UploadDraft, detail: String, remove: () -> Unit) {
    Surface(Modifier.fillMaxWidth().testTag("pc-upload-chip"), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Description, null, Modifier.size(20.dp))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(remove, Modifier.testTag("pc-drop-upload")) { Text("移除") }
        }
    }
}

@Composable
internal fun UploadReview(item: UploadDraft, question: String, agent: String, computer: String,
                          dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("发送给 $agent？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("$computer · ${item.name}", style = MaterialTheme.typography.titleSmall)
                Text("正文会随问题提交给所选工具，可能发送到其模型服务。请先检查隐私信息。")
                HorizontalDivider()
                Text(question, style = MaterialTheme.typography.bodyLarge)
                Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
                    SelectionContainer {
                        Text(item.text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { Button(confirm, Modifier.testTag("pc-send-upload")) { Text("仅发送这一次") } },
        dismissButton = { TextButton(dismiss, Modifier.testTag("pc-edit-upload")) { Text("返回修改") } })
}
