package cn.pocket.assistant.updates

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import cn.pocket.assistant.PangduApplication
import cn.pocket.assistant.StoredState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class Preview(val batch: PortableBackup, val before: StoredState, val changes: String)
private class LegacyPreview(val source: PortableBackup.LegacyConversation, val before: StoredState)

@Composable
internal fun BackupSection() {
    val context = LocalContext.current
    val vm = (context.applicationContext as PangduApplication).assistant
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(false) }
    var pendingFile by remember { mutableStateOf<Uri?>(null) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var legacyPreview by remember { mutableStateOf<LegacyPreview?>(null) }
    var paste by remember { mutableStateOf(false) }
    var encrypted by remember { mutableStateOf<ByteArray?>(null) }
    var counts by remember { mutableStateOf("") }

    fun work(failure: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        info = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { info = failure }
            finally { busy = false }
        }
    }

    fun readLegacy(source: () -> PortableBackup.LegacyConversation) {
        work("请提供一条胖嘟导出的完整对话。文件需为 UTF-8，大小不超过 8 MiB。") {
            val before = vm.data
            legacyPreview = LegacyPreview(withContext(Dispatchers.IO) { source() }, before)
        }
    }

    fun read(uri: Uri, pass: CharArray) {
        work("请核对口令、文件和项目数量。导入未完成，本机记录已保留。") {
            try {
                val before = vm.data
                preview = withContext(Dispatchers.IO) {
                    val bytes = resolver.openInputStream(uri)?.use(BackupCipher::read) ?: error("read")
                    val batch = try {
                        PortableBackup.open(bytes, pass)
                    } finally { bytes.fill(0) }
                    Preview(batch, before, batch.merge(before).summary)
                }
            } finally { pass.fill('\u0000') }
        }
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = encrypted
        encrypted = null
        if (uri == null) info = "已取消导出"
        else if (bytes == null) info = "界面已重建，请重新导出。"
        else work("文件未能写入或校验，请保留原应用并更换保存位置。") {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("write")
                val saved = resolver.openInputStream(uri)?.use(BackupCipher::read) ?: error("verify")
                check(bytes.contentEquals(saved))
            }
            info = "备份已保存并校验。\n$counts"
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { pendingFile = it }
    val legacy = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readLegacy {
            val bytes = resolver.openInputStream(uri)?.use(BackupCipher::read) ?: error("read")
            try { PortableBackup.previewLegacy(bytes) } finally { bytes.fill(0) }
        }
    }

    var expanded by remember { mutableStateOf(false) }
    val ready = !busy && !vm.loading && !vm.connectionBusy && vm.runningTaskCount == 0 && encrypted == null
    TextButton(onClick = { expanded = !expanded }, enabled = !busy) {
        Text(if (expanded) "收起对话迁移" else "备份与迁移对话")
    }
    if (expanded) {
        Text("备份项目、文字对话、归档和草稿。正文可能含私人信息，请妥善保管文件。", style = MaterialTheme.typography.bodySmall)
        Text("不含附件、账本、记忆和设置。换机后需重新填写模型密钥、登录账号、授权系统权限和配对设备。", style = MaterialTheme.typography.bodySmall)
        if (vm.runningTaskCount > 0) Text("任务结束后可迁移。")
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedButton(onClick = { exporting = true }, enabled = ready) { Text("导出加密备份") }
        OutlinedButton(onClick = { open.launch(arrayOf("*/*")) }, enabled = ready) { Text("导入加密备份") }
        TextButton(onClick = { legacy.launch(arrayOf("*/*")) }, enabled = ready) { Text("导入旧版对话 · Markdown 明文") }
        TextButton(onClick = { paste = true }, enabled = ready) { Text("粘贴旧版分享的对话") }
        if (info.isNotBlank()) Text(info, style = MaterialTheme.typography.bodySmall)
    }
    if (paste) LegacyPasteDialog(onDismiss = { paste = false }, onPreview = { text ->
        paste = false
        readLegacy { PortableBackup.previewPaste(text) }
    })
    legacyPreview?.let { item ->
        LegacyReviewDialog(item.source, ready && vm.data === item.before, onDismiss = { legacyPreview = null }) { joins ->
            if (legacyPreview === item && !busy) {
                legacyPreview = null
                work("导入未完成。请核对空白分段、本机存储和当前任务，再重新预览。") {
                    val batch = withContext(Dispatchers.Default) { item.source.build(joins) }
                    info = vm.mergeBackup(batch, item.before)
                }
            }
        }
    }
    if (exporting || pendingFile != null) {
        val file = pendingFile
        var password by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf("") }
        fun clear() { exporting = false; pendingFile = null; password = ""; confirm = "" }
        AlertDialog(onDismissRequest = ::clear, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (file == null) "设置备份口令" else "解锁备份") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("12 到 128 个字符。胖嘟不会保存口令，遗忘后无法恢复。")
                    OutlinedTextField(password, { password = it }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(), label = { Text("独立备份口令") })
                    if (file == null) OutlinedTextField(confirm, { confirm = it }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(), label = { Text("再次输入口令") })
                }
            },
            dismissButton = { TextButton(onClick = ::clear) { Text("取消") } },
            confirmButton = {
                Button(enabled = ready && password.isNotBlank() && password.length in 12..128 &&
                    (file != null || password == confirm), onClick = {
                    val pass = password.toCharArray()
                    clear()
                    if (file != null) read(file, pass)
                    else work("请确认已有可迁移记录，且备份内容不超过 8 MiB。") {
                        try {
                            val batch = vm.collectBackup()
                            counts = batch.summary
                            encrypted = withContext(Dispatchers.Default) { batch.encrypted(pass) }
                            try { create.launch("胖嘟对话-" + System.currentTimeMillis() + ".pdbk") }
                            catch (e: Exception) { encrypted = null; throw e }
                        } finally { pass.fill('\u0000') }
                    }
                }) { Text(if (file == null) "选择保存位置" else "预览") }
            })
    }
    preview?.let { item ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text("确认导入内容") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(item.batch.summary)
                Text(item.changes)
                Text("同名项目合并。已有对话保持原样，即使备份里有新消息也会跳过。新对话只读，选择模型后可继续。")
            } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("取消") } },
            confirmButton = { Button(enabled = ready, onClick = {
                preview = null
                work("未能导入。请确认本机数据未变化、空间充足且没有运行中任务，再重新预览。") {
                    info = vm.mergeBackup(item.batch, item.before)
                }
            }) { Text("确认导入") } })
    }
}

@Composable
internal fun LegacyPasteDialog(onDismiss: () -> Unit, onPreview: (String) -> Unit) {
    // Volatile by design. No clipboard access, persistence or automatic import.
    var draft by remember { mutableStateOf("") }
    var tooLong by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("粘贴旧版对话") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("在旧版分享时复制正文，再长按下方粘贴。只在本机预览。")
            OutlinedTextField(draft, {
                tooLong = it.length > PortableBackup.MAX_PASTE_CHARS
                if (!tooLong) draft = it
            }, modifier = Modifier.fillMaxWidth().testTag("legacy-text"), minLines = 3, maxLines = 7,
                label = { Text("含「# 胖嘟对话记录」的正文") }, isError = tooLong)
            Text(if (tooLong) "内容太长，未粘贴。请改用文件导入。" else "最多 10 万字符，长对话建议选文件。")
        } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { Button(enabled = draft.isNotBlank() && !tooLong, onClick = { onPreview(draft) }) { Text("预览") } })
}

@Composable
internal fun LegacyReviewDialog(source: PortableBackup.LegacyConversation, ready: Boolean,
                               onDismiss: () -> Unit, onConfirm: (Set<Int>) -> Unit) {
    val joins = remember(source) { mutableStateMapOf<Int, Boolean>() }
    var submitted by remember(source) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("核对对话 · " + (source.size - joins.size) + " 条") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("legacy-sections"),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { Text(if (ready) "若正文标题被识别成新消息，请合并到上一条。已有对话会跳过，新对话只读。"
                    else "本机记录已变化或任务运行中，请取消后重新预览。", style = MaterialTheme.typography.bodySmall) }
                items(source.size, key = { it }) { index ->
                    val joined = index in joins
                    val speaker = source.speaker(index)
                    val text = remember(source, index) { source.text(index) }
                    Column {
                        HorizontalDivider()
                        Text(if (joined) "已合并 · ### $speaker" else speaker,
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        LegacyBody(text)
                        if (index > 0) TextButton(onClick = {
                            if (joined) joins.remove(index) else joins[index] = true
                        }, modifier = Modifier.testTag("legacy-join-$index")) {
                            Text(if (joined) "撤销合并" else "合并到上一条")
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { Button(enabled = ready && !submitted, onClick = {
            if (!submitted) {
                submitted = true
                onConfirm(joins.keys.toSet())
            }
        }) { Text("确认导入") } })
}

/** Layout a bounded portion of long messages. Never split a surrogate pair across pages. */
@Composable
private fun LegacyBody(text: String) {
    val offsets = remember(text) {
        buildList {
            var start = 0
            add(start)
            while (start + 1000 < text.length) {
                start += 1000
                if (text[start].isLowSurrogate()) start--
                add(start)
            }
            add(text.length)
        }
    }
    var page by remember(text) { mutableIntStateOf(0) }
    Text(text.substring(offsets[page], offsets[page + 1]).ifEmpty { "（空段，请合并标题）" })
    if (offsets.size > 2) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = page > 0, onClick = { page-- }) { Text("上一页") }
        Text("第 " + (page + 1) + " / " + (offsets.size - 1) + " 页", style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = page < offsets.size - 2, onClick = { page++ }) { Text("下一页") }
    }
}
