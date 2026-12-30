package cn.pocket.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextCompactor
import cn.pocket.assistant.context.ContextEstimate
import cn.pocket.assistant.core.ModelCapabilitiesResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CompressedOriginal(val sourceIndex: Int, val user: Boolean, val text: String, val attachmentCount: Int)
internal data class CompressedHistory(
    val requestCount: Int,
    val sourceCount: Int,
    val originals: List<CompressedOriginal>,
    val summary: String?
)

/** Reconstruct the exact request projection, then use its indices only to select public originals.
 * No attachment hydration, tool receipts, provider payloads or generated replay text enter the UI. */
internal fun verifiedCompressedHistory(state: StoredState): CompressedHistory? {
    val key = state.activeConversationKey ?: return null
    if (key in state.archivedConversationKeys || key in state.readOnlyConversationKeys) return null
    val history = state.sessions[key] ?: return null
    val snapshot = state.conversationSummaries[key] ?: return null
    val route = SessionHistory.route(state, key) ?: return null
    if (route.connectionId != state.selectedConnection || route.modelId != state.selectedModel) return null
    val saved = state.connections.firstOrNull { it.connection.id == route.connectionId && it.ready } ?: return null
    val model = saved.models.firstOrNull { it.id == route.modelId } ?: return null
    if (ContextBudget.resolve(saved.connection, model).identity?.key != snapshot.routeKey) return null
    val compactor = ContextCompactor()
    if (!compactor.restore(key, snapshot)) return null
    val boundary = state.conversationContextStarts[key] ?: 0
    if (boundary !in 0..history.size) return null
    val vision = ModelCapabilitiesResolver.resolve(saved.connection, model).imageInput != false
    val projected = ConversationReplay.indexedForRequest(history, boundary, vision)
    if (!compactor.matchesPrefix(projected.turns)) return null

    val indices = projected.sourceIndices.take(snapshot.prefixCount).distinct()
    val originals = indices.mapNotNull { index ->
        val turn = history[index]
        if (turn.internalNote || turn.imageDataUrl != null || turn.toolCalls.isNotEmpty() || turn.toolCallId != null ||
            (turn.role != "user" && turn.role != "assistant") || (turn.text.isBlank() && turn.attachments.isEmpty())) null
        else CompressedOriginal(index, turn.role == "user", turn.text, turn.attachments.size)
    }
    // Both model summaries and local excerpts can repeat hidden tool inputs or expanded files.
    val publicTextOnly = originals.size == indices.size && indices.all { index ->
        val turn = history[index]
        turn.attachments.isEmpty() && turn.attachmentText == null && turn.attachmentImageDataUrls.isEmpty()
    }
    return CompressedHistory(snapshot.prefixCount, indices.size, originals,
        snapshot.summary.takeIf { publicTextOnly && it.isNotBlank() })
}

/** A long original is laid out one visible block at a time without splitting a surrogate pair. */
internal class HistoryReading(val title: String, private val text: String) {
    private val blockSize = 1536
    val blockCount = if (text.isEmpty()) 0 else 1 + (text.length - 1) / blockSize
    private fun edge(block: Int): Int {
        if (block == blockCount) return text.length
        val offset = block * blockSize
        return if (offset > 0 && text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate()) offset - 1 else offset
    }
    fun block(index: Int): String = text.substring(edge(index), edge(index + 1))
}

@Composable
internal fun CompressedHistoryAccess(vm: AssistantViewModel) {
    val state = vm.data
    val key = state.activeConversationKey ?: return
    val snapshot = state.conversationSummaries[key] ?: return
    // A changed conversation, model, source or summary closes the old dialog immediately.
    androidx.compose.runtime.key(key, snapshot, state.sessions[key], state.conversationContextStarts[key],
        state.selectedConnection, state.selectedModel, state.conversationRoutes[key], vm.selected,
        key in state.readOnlyConversationKeys, key in state.archivedConversationKeys) {
        HistoryAction(state)
    }
}

@Composable
private fun HistoryAction(state: StoredState) {
    var checking by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<CompressedHistory?>(null) }
    TextButton(onClick = { checking = true }, enabled = !checking, modifier = Modifier.testTag("context-history-open")) {
        Text(if (checking) "正在核对本机记录…" else "查看压缩范围和原文")
    }
    if (checking) {
        LaunchedEffect(Unit) {
            history = withContext(Dispatchers.Default) {
                try { verifiedCompressedHistory(state) } catch (_: RuntimeException) { null }
            }
            checking = false
            open = true
        }
    }
    if (!open) return
    var reading by remember { mutableStateOf<HistoryReading?>(null) }
    fun dismiss() {
        if (reading != null) reading = null
        else { open = false; history = null }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(reading?.title ?: "压缩范围和原文") },
        text = {
            val content = history
            val full = reading
            when {
                content == null -> Text("当前会话、模型或历史记录与已保存的摘要不一致。请在聊天中核对原消息。",
                    modifier = Modifier.testTag("context-history-invalid"))
                full != null -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("context-history-reading")) {
                    items(full.blockCount) { index -> Text(full.block(index), style = MaterialTheme.typography.bodyMedium) }
                }
                else -> CompressedHistoryList(content) { reading = it }
            }
        },
        confirmButton = {
            TextButton(onClick = ::dismiss, modifier = Modifier.testTag("context-history-close")) {
                Text(if (reading == null) "关闭" else "返回列表")
            }
        }
    )
}

@Composable
private fun CompressedHistoryList(history: CompressedHistory, onRead: (HistoryReading) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("摘要覆盖前 ${history.requestCount} 条请求记录，涉及 ${history.sourceCount} 条原记录。可查看 ${history.originals.size} 条聊天原文。",
            modifier = Modifier.testTag("context-history-boundary"), style = MaterialTheme.typography.bodySmall)
        if (history.summary != null) {
            TextButton(onClick = { onRead(HistoryReading("已保存的摘要", history.summary)) },
                modifier = Modifier.testTag("context-history-summary")) { Text("查看已保存的摘要") }
        } else {
            Text("仅展示可见聊天内容。附件请在原对话中查看。", style = MaterialTheme.typography.labelSmall)
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("context-history-list"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(history.originals, key = { it.sourceIndex }) { original ->
                val caption = "第 ${original.sourceIndex + 1} 条原记录 · " + if (original.user) "我" else "助手"
                val preview = remember(original) { ContextEstimate.head(original.text, 640) }
                val more = preview.length < original.text.length
                HorizontalDivider()
                Text(caption, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(preview + if (more) "…" else "", modifier = Modifier.testTag("context-history-original-${original.sourceIndex}"),
                    style = MaterialTheme.typography.bodyMedium)
                if (original.attachmentCount > 0) Text("随消息有 ${original.attachmentCount} 个附件", style = MaterialTheme.typography.labelSmall)
                if (more) TextButton(onClick = { onRead(HistoryReading(caption, original.text)) },
                    modifier = Modifier.testTag("context-history-expand-${original.sourceIndex}")) { Text("查看完整原文") }
            }
        }
    }
}
