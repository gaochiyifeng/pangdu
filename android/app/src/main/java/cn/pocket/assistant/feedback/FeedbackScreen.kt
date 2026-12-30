package cn.pocket.assistant.feedback

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.pocket.assistant.BuildConfig
import kotlinx.coroutines.launch

internal class FeedbackViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = FeedbackRepository(FeedbackEncryptedStore(application), FeedbackClient(), BuildConfig.VERSION_NAME,
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    val state = repository.state
    init { viewModelScope.launch { repository.load() } }
    fun edit(kind: String? = null, message: String? = null, contact: String? = null, info: Boolean? = null) {
        viewModelScope.launch { repository.edit(kind, message, contact, info) }
    }
    fun submit() { viewModelScope.launch { repository.submit() } }
    fun refresh(id: String) { viewModelScope.launch { repository.refresh(id) } }
    fun retryLoad() { viewModelScope.launch { repository.load() } }
}

@Composable
fun FeedbackScreen() {
    val vm: FeedbackViewModel = viewModel()
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    var websiteError by remember { mutableStateOf(false) }
    val enabled = state.writable && !state.submitting
    if (state.loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    Column(Modifier.fillMaxSize().testTag("feedback_screen").verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("让胖嘟更好用", style = MaterialTheme.typography.titleMedium)
        Text("建议、问题和更新愿望，都可以直接告诉我们。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            feedbackKinds.forEach { (kind, label) ->
                FilterChip(selected = state.draft.kind == kind, onClick = { vm.edit(kind = kind) }, enabled = enabled, label = { Text(label) })
            }
        }
        OutlinedTextField(value = state.draft.message, onValueChange = { vm.edit(message = it) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("feedback_message"), label = { Text("反馈内容") }, minLines = 5, maxLines = 10,
            placeholder = { Text("遇到了什么问题？希望如何改进？请至少写 10 个字。") },
            supportingText = { Text("${state.draft.message.length}/4000") })
        OutlinedTextField(value = state.draft.contact, onValueChange = { vm.edit(contact = it) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("feedback_contact"), label = { Text("联系方式（选填）") }, singleLine = true,
            placeholder = { Text("邮箱等，方便需要时联系你") })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = state.draft.includeSystemInfo, onCheckedChange = { vm.edit(info = it) }, enabled = enabled, modifier = Modifier.testTag("feedback_system_info"))
            Text("附带 Android 版本，方便排查", style = MaterialTheme.typography.bodySmall)
        }
        Text("仅发送你填写的内容、联系方式和胖嘟版本；不会自动上传聊天、模型密钥或设备标识。请勿在内容中填写密码或密钥。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = vm::submit, modifier = Modifier.fillMaxWidth().testTag("feedback_submit"), enabled = enabled && state.refreshingId == null && state.draft.message.trim().length >= 10) {
            if (state.submitting) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
            Text(if (state.submitting) "正在提交…" else if (state.draft.attemptedVersion != null) "重试提交" else "提交反馈")
        }
        if (state.notice.isNotBlank()) SelectionContainer { Text(state.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        if (state.error.isNotBlank()) Text(state.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (!state.writable) TextButton(onClick = vm::retryLoad) { Text("重新读取记录") }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("我的反馈", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = {
                websiteError = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FEEDBACK_WEBSITE))) }.isFailure
            }) { Text("胖嘟官网") }
        }
        if (websiteError) Text("未找到浏览器，请安装浏览器后重试。", style = MaterialTheme.typography.bodySmall)
        if (state.receipts.isEmpty()) Text("提交后，可在这里查看处理进度和回复。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.receipts.forEach { receipt ->
            OutlinedCard(Modifier.fillMaxWidth().testTag("feedback_receipt_${receipt.id}")) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(feedbackStatuses.getValue(receipt.status), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { vm.refresh(receipt.id) }, modifier = Modifier.testTag("feedback_refresh_${receipt.id}"), enabled = !state.submitting && state.refreshingId == null,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text(if (state.refreshingId == receipt.id) "查询中…" else "刷新")
                        }
                    }
                    if (receipt.summary.isNotBlank()) Text(receipt.summary, style = MaterialTheme.typography.bodySmall)
                    SelectionContainer { Text("回执 ${receipt.id}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(receipt.updatedAt.replace('T', ' ').removeSuffix("Z"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (receipt.reply.isNotBlank()) {
                        HorizontalDivider()
                        Text("回复", style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(receipt.reply, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        if (state.receipts.isNotEmpty()) Text("本机保留最近 20 条回执；卸载或清除数据后无法继续查询。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
    }
}
