package cn.pocket.assistant.localagent

import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun LocalAssistantScreen() {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var folder by remember { mutableStateOf<LocalDocuments?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var signal by remember { mutableStateOf<CancellationSignal?>(null) }
    var report by remember { mutableStateOf("") }
    var documents by remember { mutableStateOf<List<LocalEntry>>(emptyList()) }
    var filter by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var action by remember { mutableStateOf("") }
    var exportable by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<LocalReport?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf("") }
    val saveReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = pending
        pending = null
        if (uri != null && snapshot != null) {
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        require(localReportTarget(uri.scheme, uri.authority, DocumentsContract.getDocumentId(uri)))
                        snapshot.saveAndCheck({ resolver.openOutputStream(uri, "wt") }, { resolver.openInputStream(uri) })
                    }
                    saved = "报告已保存并核对。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalArgumentException) {
                    saved = "请在本机普通文件夹中新建 TXT 文件。其他位置可能留下空文件。"
                } catch (_: Exception) {
                    saved = "无法确认保存结果，请检查文件内容和剩余空间。"
                } finally { saving = false }
            }
        }
    }
    fun stop() {
        job?.cancel()
        signal?.cancel()
        signal = null
        job = null
        saved = ""; exportable = false
        report = "已停止，未写入文件。"
    }
    DisposableEffect(Unit) { onDispose { job?.cancel(); signal?.cancel() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            stop()
            action = ""; prompt = ""; filter = ""; documents = emptyList()
            folder = runCatching { LocalDocuments(resolver, uri) }.getOrNull()
            report = if (folder == null) "请选择本机存储中的普通文件夹，暂不支持网盘和存储根目录。" else ""
        }
    }
    fun run(title: String, document: LocalEntry? = null) {
        val source = folder ?: return
        if (job != null) return
        val cancel = CancellationSignal()
        signal = cancel
        action = if (document == null) title else "摘录 · ${document.path}"
        report = ""; saved = ""; exportable = false
        if (document == null) { documents = emptyList(); filter = "" }
        job = scope.launch {
            try {
                if (document == null) {
                    val result = withContext(Dispatchers.IO) {
                        val review = source.scan(cancel)
                        review.documents to if (title == "文档摘要") {
                            if (review.documents.isEmpty()) "未找到可摘录的文本文件。"
                            else "找到 ${review.documents.size} 份文档。选择一份后才会读取正文。" +
                                if (review.partial) "仅列出已扫描部分。" else ""
                        } else review.report(title == "梳理项目")
                    }
                    report = result.second
                    if (title == "文档摘要") documents = result.first
                } else {
                    report = withContext(Dispatchers.IO) { source.summary(document, cancel) }
                }
                if (signal === cancel) exportable = report.isNotBlank() && (document != null || title != "文档摘要")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                if (signal === cancel) report = "当前文件夹无法访问，请重新选择。"
            } catch (_: Exception) {
                if (signal === cancel) report = "读取未完成，请确认文件仍存在，文档为 128 KiB 以内的 UTF-8 文本。"
            } finally {
                if (signal === cancel) { signal = null; job = null }
            }
        }
    }
    val busy = job != null || saving || pending != null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("本机文件助手", style = MaterialTheme.typography.titleMedium)
        Text("离线分析，不修改源文件。需要保留结果时，可另存为文本报告。",
            style = MaterialTheme.typography.bodySmall)
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Text(folder?.label ?: "尚未选择工作目录")
                Text("仅本页面使用，扫描最多 6 层、2,500 项。", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = { picker.launch(null) }, enabled = !busy, modifier = Modifier.testTag("local-choose")) {
                        Text(if (folder == null) "选择本机文件夹" else "更换目录")
                    }
                    if (folder != null) TextButton(enabled = !saving && pending == null, onClick = {
                        stop(); folder = null; documents = emptyList(); action = ""; prompt = ""; report = ""; filter = ""
                    }) { Text("清空") }
                }
            }
        }
        if (folder != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("目录统计", "梳理项目", "文档摘要").forEach { name ->
                    FilledTonalButton(onClick = { run(name) }, enabled = !busy,
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 3.dp)) { Text(name) }
                }
            }
            OutlinedTextField(prompt, { prompt = it.take(150) }, enabled = !busy, singleLine = true,
                label = { Text("想了解目录大小、项目结构或文档要点？") }, modifier = Modifier.fillMaxWidth())
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (job != null) Button(onClick = { stop() }, modifier = Modifier.testTag("local-stop")) { Text("停止") }
            } else {
                Button(onClick = {
                    val task = localTask(prompt)
                    if (task != null) { prompt = ""; run(task) }
                    else { action = ""; exportable = false; saved = ""; report = "仅支持目录统计、梳理项目和文档摘录。请选择上方操作。"; documents = emptyList() }
                }, enabled = prompt.isNotBlank()) { Text("在本机处理") }
            }
        }
        if (action.isNotBlank()) Text(action, style = MaterialTheme.typography.titleSmall)
        if (report.isNotBlank()) SelectionContainer { Text(report, style = MaterialTheme.typography.bodyMedium) }
        if (exportable) {
            OutlinedButton(onClick = {
                saved = ""
                pending = LocalReport(action, report)
                try { saveReport.launch("胖嘟报告-${System.currentTimeMillis()}.txt") }
                catch (_: android.content.ActivityNotFoundException) { pending = null; saved = "未找到系统文件选择器。" }
            }, enabled = !busy, modifier = Modifier.testTag("local-export")) { Text("另存这份报告") }
            if (saved.isNotBlank()) Text(saved, style = MaterialTheme.typography.bodySmall)
        }
        if (documents.isNotEmpty() && !busy) {
            Text("支持 Markdown、TXT、RST，限 UTF-8 且不超过 128 KiB。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(filter, { filter = it.take(100) }, label = { Text("搜索文档") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            val matched = documents.filter { it.path.contains(filter.trim(), ignoreCase = true) }
            if (matched.size > 12) Text("显示前 12 份，可搜索完整文件名。")
            if (matched.isEmpty()) Text("没有匹配的文档。")
            matched.take(12).forEach { item ->
                TextButton(onClick = { run("文档摘要", item) }, enabled = (item.bytes ?: 0) <= MAX_TEXT_BYTES) {
                    Text(item.path + if ((item.bytes ?: 0) > MAX_TEXT_BYTES) " · 过大" else "")
                }
            }
        }
    }
}
