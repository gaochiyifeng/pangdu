package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentRef
import cn.pocket.assistant.attachments.AttachmentStore
import kotlinx.coroutines.CancellationException

/** Selection is explicit; this component never sends a message or opens files automatically. */
@Composable
fun ChatAttachmentInput(
    pending: List<AttachmentRef>,
    onRemove: (AttachmentRef) -> Unit,
    enabled: Boolean = true,
    loading: Boolean = false
) {
    if (pending.isEmpty() && !loading) return
    Column {
        if (pending.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(horizontal = 6.dp)) {
            items(pending, key = { it.id }) { ref -> AttachmentCard(ref, enabled && !loading) { onRemove(ref) } }
        }
        if (pending.isNotEmpty()) Text("最多 4 个 · 图片、UTF-8 文本 ≤128 KB · PDF/DOCX 仅提取文字", modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (loading) Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("正在读取附件…", fontSize = 10.sp)
        }
    }
}

/** History remains visible for attachment-only messages and after the payload is compacted. */
@Composable
fun ChatAttachmentSummary(refs: List<AttachmentRef>) {
    if (refs.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(refs, key = { it.id }) { AttachmentCard(it) }
    }
}

@Composable
private fun AttachmentCard(ref: AttachmentRef, removable: Boolean = false, onRemove: (() -> Unit)? = null) {
    val context = LocalContext.current
    val store = remember(context) { AttachmentStore(context) }
    var preview by remember(ref.id) { mutableStateOf<Bitmap?>(null) }
    var unavailable by remember(ref.id) { mutableStateOf(false) }
    LaunchedEffect(ref.id) {
        if (ref.kind == AttachmentKind.IMAGE) {
            try { preview = store.thumbnail(ref); unavailable = preview == null }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { unavailable = true }
        }
    }
    var reading by remember(ref) { mutableStateOf(false) }
    val document = ref.name.substringAfterLast('.').lowercase() in setOf("pdf", "docx")
    if (reading) AttachmentTextReader(store, ref, document) { reading = false }
    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.width(152.dp).then(if (ref.kind == AttachmentKind.TEXT)
            Modifier.clickable(onClickLabel = "查看附件文字") { reading = true } else Modifier)) {
        Column(Modifier.padding(7.dp)) {
            if (ref.kind == AttachmentKind.IMAGE) {
                val bitmap = preview
                if (bitmap != null) Image(bitmap.asImageBitmap(), "图片预览：${ref.name}", Modifier.width(138.dp).height(70.dp), contentScale = ContentScale.Fit)
                else Row(Modifier.height(70.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Image, null, Modifier.size(24.dp))
                    Text(if (unavailable) "本地图片不可用" else "图片附件", fontSize = 10.sp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (ref.kind == AttachmentKind.TEXT) Icon(Icons.Outlined.Description, null, Modifier.size(18.dp))
                Text(ref.name, Modifier.weight(1f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (onRemove != null) IconButton(onClick = onRemove, enabled = removable, modifier = Modifier.size(28.dp)) { Icon(Icons.Outlined.Close, "移除附件 ${ref.name}", Modifier.size(16.dp)) }
            }
            Text(if (ref.kind == AttachmentKind.IMAGE) "${ref.width}×${ref.height} · ${(ref.sizeBytes + 1023) / 1024} KB" else (if (document) "查看提取文字" else "查看文本") + " · ${(ref.sizeBytes + 1023) / 1024} KB", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Only the integrity-checked private copy is shown. The text is never interpreted as markup. */
@Composable
private fun AttachmentTextReader(store: AttachmentStore, ref: AttachmentRef, document: Boolean, close: () -> Unit) {
    var lines by remember(ref) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(ref) {
        lines = try {
            val body = store.text(ref)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                buildList {
                    var start = 0
                    while (start < body.length) {
                        var end = minOf(start + 2048, body.length)
                        if (end < body.length && body[end - 1].isHighSurrogate()) end--
                        add(body.substring(start, end))
                        start = end
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { listOf("本地文件缺失或校验失败，请重新添加附件。") }
    }
    // Create the secure dialog with the verified snapshot already available. This avoids
    // a second composition across two windows when the IO result arrives during attach.
    val parts = lines ?: return
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(ref.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (document) Text("仅显示本机提取的文字。长文可能截断，扫描页和图片可能缺失。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 460.dp)) {
                    items(parts) { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
                TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text("关闭") }
            }
        }
    }
}
