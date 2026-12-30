package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun ProjectReviewDialog(review: ProjectReview, fileName: String?) {
    val project = review.project
    val pc = review.owner
    val colors = MaterialTheme.colorScheme
    AlertDialog(onDismissRequest = { review.decide(false) },
        title = { Text("接入电脑上的项目？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(pc.name + " · " + pc.user + " @ " + pc.host, style=MaterialTheme.typography.bodyMedium)
                Surface(color=colors.primaryContainer, shape=RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text(project.agent.label + " · 槽 " + project.slot,
                            style=MaterialTheme.typography.titleSmall, color=colors.onPrimaryContainer)
                        Text(project.directory, Modifier.testTag("pc-review-directory"), style=MaterialTheme.typography.bodyMedium)
                    }
                }
                Text("45 秒内可沿用本次登录。仅填入项目或离开此页将断开。",
                    style=MaterialTheme.typography.bodySmall)
                if(review.reconnect) Text("已开启本次断网自动接回。",style=MaterialTheme.typography.bodySmall)
                if(fileName!=null) Text("附件「" + fileName + "」将在接入后单独预览，不会自动发送。",
                    color=colors.primary,style=MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button({ review.decide(true) },Modifier.testTag("pc-project-join")) { Text("确认接入") } },
        dismissButton = { TextButton({ review.decide(false) },Modifier.testTag("pc-project-fill")) { Text("仅填入") } })
}
