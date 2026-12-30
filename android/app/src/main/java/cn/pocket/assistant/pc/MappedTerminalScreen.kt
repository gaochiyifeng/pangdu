package cn.pocket.assistant.pc

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private val ansiRegex = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")

/**
 * Interactive ConPTY Mapped Terminal for any discovered PC agent (PowerShell / Claude Code / Codex / Gemini / ...).
 * Supports picking workspace directory directly from the PC and uploading phone files/screenshots straight into the working dir.
 */
@Composable
internal fun MappedTerminalScreen(
    pc: Computer,
    initialAgent: String = "powershell",
    initialCwd: String = "",
    initialPermission: String = "full",
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()

    var workspace by remember { mutableStateOf<PcWorkspaceInfo?>(null) }
    var selectedAgent by remember { mutableStateOf(initialAgent.ifBlank { "powershell" }) }
    var selectedCwd by remember { mutableStateOf(initialCwd) }
    var permission by remember { mutableStateOf(initialPermission) }
    var routeKind by remember { mutableStateOf("") }
    var stream by remember { mutableStateOf<AndroidTunnelStream?>(null) }
    var output by remember { mutableStateOf("正在连接 ${pc.name}…\n") }
    var inputDraft by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    var showDirPicker by remember { mutableStateOf(false) }
    var launchNonce by remember { mutableIntStateOf(0) }

    fun sendRaw(text: String) {
        val st = stream ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                st.outputStream.write(text.toByteArray(Charsets.UTF_8))
                st.outputStream.flush()
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            uploading = true
            try {
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    var name = "file_${System.currentTimeMillis()}.bin"
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) name = c.getString(0) ?: name
                    }
                    val buf = ByteArrayOutputStream()
                    context.contentResolver.openInputStream(uri)?.use { ins ->
                        val tmp = ByteArray(16384)
                        var total = 0
                        while (true) {
                            val n = ins.read(tmp)
                            if (n <= 0) break
                            total += n
                            if (total > 4 * 1024 * 1024) throw IllegalStateException("终端直传单文件上限 4MB")
                            buf.write(tmp, 0, n)
                        }
                    }
                    name to buf.toByteArray()
                }
                val dir = selectedCwd.ifBlank { workspace?.workspaces?.firstOrNull().orEmpty() }.ifBlank { "C:\\" }
                val remotePath = PcDirectBridge.uploadFileToDirectory(context, pc, dir, fileName, bytes)
                output += "\n[已传到电脑] $remotePath\n"
                inputDraft = if (inputDraft.isBlank()) remotePath else "$inputDraft $remotePath"
            } catch (e: Exception) {
                output += "\n[上传失败] ${e.message}\n"
            } finally {
                uploading = false
            }
        }
    }

    LaunchedEffect(pc.id) {
        runCatching {
            val info = PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc)
            workspace = info
            if (selectedCwd.isBlank()) selectedCwd = info.workspaces.firstOrNull().orEmpty()
        }
    }

    LaunchedEffect(pc.id, selectedAgent, selectedCwd, permission, launchNonce) {
        runCatching { stream?.close() }
        stream = null
        output = "▶ 正在启动 $selectedAgent（目录：${selectedCwd.ifBlank { "默认项目目录" }}）…\n"
        var opened: AndroidTunnelStream? = null
        try {
            val (route, st) = PcDirectBridge.openMappedShell(
                context, pc, selectedAgent, selectedCwd, permission, cols = 96, rows = 30
            )
            routeKind = route
            opened = st
            stream = st
            withContext(Dispatchers.IO) {
                val buf = ByteArray(4096)
                val acc = StringBuilder()
                while (st.isOpen) {
                    val n = st.inputStream.read(buf)
                    if (n <= 0) break
                    val rawChunk = String(buf, 0, n, Charsets.UTF_8)
                    val clean = ansiRegex.replace(rawChunk, "").replace("\r\n", "\n").replace('\r', '\n')
                    acc.append(clean)
                    if (acc.length > 36000) acc.delete(0, acc.length - 28000)
                    val snap = acc.toString()
                    withContext(Dispatchers.Main) { output = snap }
                }
            }
        } catch (e: Exception) {
            output += "\n[终端已断开] ${e.message.orEmpty()}\n"
        } finally {
            runCatching { opened?.close() }
            stream = null
        }
    }

    LaunchedEffect(output.length) {
        runCatching { scroll.scrollTo(scroll.maxValue) }
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { stream?.close() } }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF13111E)).imePadding()) {
        // Header bar
        Surface(color = Color(0xFF1C192C)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onExit, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text("${pc.name} · 映射终端", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(
                            "${routeKind.ifBlank { "连接中" }} · ${selectedCwd.ifBlank { "默认目录" }}",
                            color = Color(0xFFB3ADD1),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { showDirPicker = !showDirPicker }
                        )
                    }
                    TextButton(onClick = { showDirPicker = !showDirPicker }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                        Text(if (showDirPicker) "收起目录" else "选目录", color = Color(0xFFC4B5FD), fontSize = 12.sp)
                    }
                    IconButton(onClick = { launchNonce++ }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Refresh, "重启终端", tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }

                // Agent / Shell chips discovered from PC
                val installed = workspace?.agents?.filter { it.installed }.orEmpty().ifEmpty {
                    listOf(PcAgentInfo("powershell", "PowerShell", "", "shell", true, false, ""))
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    installed.forEach { a ->
                        val active = a.id.equals(selectedAgent, ignoreCase = true)
                        Surface(
                            onClick = { if (!active) selectedAgent = a.id },
                            shape = RoundedCornerShape(99.dp),
                            color = if (active) Color(0xFF6B46E5) else Color(0xFF2A2640)
                        ) {
                            Text(
                                a.name,
                                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }

        // Inline Directory Picker (no modal dialog!)
        if (showDirPicker) {
            InlinePcDirectoryBrowser(
                pc = pc,
                initialPath = selectedCwd,
                workspaces = workspace?.workspaces.orEmpty(),
                drives = workspace?.drives.orEmpty(),
                onSelectDir = { dir ->
                    selectedCwd = dir
                    showDirPicker = false
                },
                onClose = { showDirPicker = false }
            )
        }

        // Dark Monospace Live Terminal Output
        SelectionContainer(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(12.dp)
        ) {
            Text(
                text = output,
                color = Color(0xFFE4E7FF),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }

        // Quick Control Keys + File Upload + Direct Input Bar
        Surface(color = Color(0xFF1C192C)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "Ctrl+C" to "\u0003",
                        "Tab" to "\t",
                        "↑" to "\u001B[A",
                        "↓" to "\u001B[B",
                        "清屏" to "cls\r",
                        "Esc" to "\u001B"
                    ).forEach { (label, seq) ->
                        Surface(
                            onClick = { sendRaw(seq) },
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF2B2742)
                        ) {
                            Text(label, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), color = Color(0xFFE2E0F5), fontSize = 11.sp)
                        }
                    }
                    Surface(
                        onClick = { if (!uploading) filePicker.launch(arrayOf("*/*")) },
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF1E3A5F)
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.AttachFile, null, tint = Color(0xFF93C5FD), modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (uploading) "上传中…" else "传文件/图进目录", color = Color(0xFFBFDBFE), fontSize = 11.sp)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = inputDraft,
                        onValueChange = { inputDraft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("输入命令或给 $selectedAgent 发消息…", fontSize = 13.sp, color = Color(0xFF9C96B8)) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF7C5DFA),
                            unfocusedBorderColor = Color(0xFF3A3554)
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            sendRaw(inputDraft + "\r")
                            inputDraft = ""
                        })
                    )
                    Button(
                        onClick = {
                            sendRaw(inputDraft + "\r")
                            inputDraft = ""
                        },
                        shape = RoundedCornerShape(10.dp)
                    ) { Text("发送") }
                }
            }
        }
    }
}

@Composable
internal fun InlinePcDirectoryBrowser(
    pc: Computer,
    initialPath: String,
    workspaces: List<String>,
    drives: List<PcDriveInfo>,
    onSelectDir: (String) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var currentPath by remember { mutableStateOf(initialPath) }
    var parentPath by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<PcDirEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    var newFolderName by remember { mutableStateOf("") }

    fun load(path: String) {
        scope.launch {
            loading = true
            err = null
            runCatching { PcDirectBridge.listDirectory(context, pc, path) }
                .onSuccess { (p, parent, list) ->
                    currentPath = p
                    parentPath = parent
                    entries = list.filter { it.isDir }
                }
                .onFailure { err = it.message }
            loading = false
        }
    }

    LaunchedEffect(pc.id, initialPath) { load(initialPath) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("选择电脑工作目录", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { if (currentPath.isNotBlank()) onSelectDir(currentPath) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("用当前目录", fontSize = 12.sp) }
                IconButton(onClick = onClose, modifier = Modifier.size(26.dp)) {
                    Icon(Icons.Outlined.Close, "关闭", Modifier.size(16.dp))
                }
            }
            // Quick workspace & drive chips
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                workspaces.forEach { w ->
                    AssistChip(onClick = { load(w) }, label = { Text(w.substringAfterLast('\\').ifBlank { w }, fontSize = 11.sp) })
                }
                drives.forEach { d ->
                    AssistChip(onClick = { load(d.name) }, label = { Text(d.name.trimEnd('\\'), fontSize = 11.sp) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (parentPath.isNotBlank()) {
                    FilledTonalButton(onClick = { load(parentPath) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp), modifier = Modifier.height(28.dp)) {
                        Text("↑ 上一级", fontSize = 11.sp)
                    }
                }
                Text(currentPath.ifBlank { "加载中…" }, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            if (err != null) Text(err.orEmpty(), color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            Column(Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState())) {
                entries.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth().clickable { load(item.path) }.padding(vertical = 5.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Outlined.Folder, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(6.dp))
                        Text(item.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("进入", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    placeholder = { Text("新建文件夹名…", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).height(46.dp),
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp)
                )
                FilledTonalButton(
                    onClick = {
                        val name = newFolderName.trim()
                        if (name.isNotEmpty() && currentPath.isNotBlank()) {
                            val target = currentPath.trimEnd('\\') + "\\" + name
                            newFolderName = ""
                            scope.launch {
                                val res = PcDirectBridge.fsRequest(context, pc, org.json.JSONObject().put("action", "mkdir").put("path", target))
                                if (res.optBoolean("ok")) load(target)
                            }
                        }
                    },
                    enabled = newFolderName.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("新建", fontSize = 11.sp) }
            }
        }
    }
}
