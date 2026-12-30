package cn.pocket.assistant.pc

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Rev 3 M5: AI Commander + Multi-Instance Live Agent Terminal Screen.
 * - Strict back return to exact origin screen
 * - Top bar clickable Commander Engine Selector (Cloud API model OR Local logged-in CLI account)
 * - Tab 0 = 🧠 总指挥 (chat with Commander + structured Worker Feedback Cards with [同意 y] / [拒绝 n] / [进终端] / [桌面续聊])
 * - Tab 1..N = Concurrent multi-instance ConPTY worker terminals (Claude #1, Claude #2, Codex #1, PS #1...)
 *   with real native desktop CLI session resume commands (`claude --resume <id>` / `codex resume --last`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentTerminalScreen(
    pc: Computer,
    initialSessionId: String = "",
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var viewMode by remember { mutableStateOf(if (initialSessionId.isNotBlank()) initialSessionId else "commander") }
    var commanderConfig by remember { mutableStateOf(CommanderConfigDto()) }
    var commanderMsgs by remember { mutableStateOf<List<CommanderMessageDto>>(emptyList()) }
    var sessions by remember { mutableStateOf<List<LiveAgentSessionSummary>>(emptyList()) }

    var terminalText by remember { mutableStateOf("") }
    var statusBanner by remember { mutableStateOf("正在同步电脑总指挥与多开终端…") }
    var streamError by remember { mutableStateOf<String?>(null) }
    var activeStream by remember { mutableStateOf<AndroidTunnelStream?>(null) }
    var inputDraft by remember { mutableStateOf("") }
    var cmdDraft by remember { mutableStateOf("") }
    var dispatching by remember { mutableStateOf(false) }

    var showNewBar by remember { mutableStateOf(false) }
    var newAgentId by remember { mutableStateOf("claude") }
    var newCwd by remember { mutableStateOf("") }
    var newPrompt by remember { mutableStateOf("") }
    var startingNew by remember { mutableStateOf(false) }
    var showCommanderSheet by remember { mutableStateOf(false) }

    val workspacesMap by PcDirectBridge.workspaces.collectAsState()
    val ws = workspacesMap[pc.id]
    val termScroll = rememberScrollState()
    val cmdScroll = rememberScrollState()

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "已复制：$text", Toast.LENGTH_SHORT).show()
    }

    fun refreshCommanderAndSessions() {
        scope.launch {
            runCatching {
                if (ws == null) runCatching { PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) }
                PcDirectBridge.fetchCommanderState(context, pc)
            }.onSuccess { state ->
                commanderConfig = state.config
                commanderMsgs = state.messages
                sessions = state.sessions
                if (viewMode != "commander" && state.sessions.none { it.id == viewMode }) {
                    viewMode = "commander"
                }
                if (state.sessions.isEmpty()) {
                    statusBanner = "总指挥就绪 · 点「＋ 多开」或直接发话启动多个并发终端"
                }
            }.onFailure {
                // Fallback to legacy list if older PC version
                runCatching { PcDirectBridge.listLiveAgents(context, pc) }.onSuccess { list ->
                    sessions = list
                }.onFailure { err ->
                    streamError = err.message ?: "无法读取电脑实时终端"
                }
            }
        }
    }

    LaunchedEffect(pc.id) {
        refreshCommanderAndSessions()
        while (true) {
            delay(4500)
            if (viewMode == "commander") {
                runCatching { PcDirectBridge.fetchCommanderState(context, pc) }.onSuccess { st ->
                    commanderConfig = st.config
                    commanderMsgs = st.messages
                    sessions = st.sessions
                }
            }
        }
    }

    // Attach live ConPTY stream whenever a specific worker tab is selected
    LaunchedEffect(pc.id, viewMode) {
        activeStream?.let { old -> runCatching { old.close() }; activeStream = null }
        if (viewMode == "commander" || viewMode.isBlank()) return@LaunchedEffect
        val sid = viewMode
        streamError = null
        terminalText = ""
        statusBanner = "正在接入实时终端流…"
        withContext(Dispatchers.IO) {
            var localStream: AndroidTunnelStream? = null
            try {
                val st = PcDirectBridge.openLiveAgentAttachStream(context, pc, sid)
                localStream = st
                withContext(Dispatchers.Main) { activeStream = st }
                val reader = BufferedReader(InputStreamReader(st.inputStream, Charsets.UTF_8))
                val acc = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (msg.optString("type")) {
                        "snapshot" -> {
                            val out = msg.optString("output")
                            acc.clear()
                            acc.append(out)
                            val sObj = msg.optJSONObject("session")
                            val state = sObj?.optString("state", "running") ?: "running"
                            val cwd = sObj?.optString("cwd").orEmpty()
                            withContext(Dispatchers.Main) {
                                terminalText = acc.toString()
                                statusBanner = (if (state == "running") "● 直播中" else if (state == "done") "✓ 已完成" else "■ 已结束") +
                                    if (cwd.isNotBlank()) " · $cwd" else ""
                            }
                        }
                        "chunk" -> {
                            val chunk = msg.optString("text")
                            if (chunk.isNotEmpty()) {
                                acc.append(chunk)
                                if (acc.length > 90_000) acc.delete(0, acc.length - 75_000)
                                val snap = acc.toString()
                                withContext(Dispatchers.Main) { terminalText = snap }
                            }
                        }
                        "exit" -> {
                            val stText = msg.optString("state", "done")
                            val code = msg.optInt("exitCode", 0)
                            withContext(Dispatchers.Main) {
                                statusBanner = (if (stText == "done") "✓ 已完成" else "■ 已终止") + " (exit=$code)"
                                refreshCommanderAndSessions()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (viewMode == sid) streamError = e.message ?: "实时流已断开"
                }
            } finally {
                runCatching { localStream?.close() }
                withContext(Dispatchers.Main) {
                    if (activeStream == localStream) activeStream = null
                }
            }
        }
    }

    LaunchedEffect(terminalText.length) {
        if (terminalText.isNotEmpty()) termScroll.scrollTo(termScroll.maxValue)
    }
    LaunchedEffect(commanderMsgs.size) {
        if (commanderMsgs.isNotEmpty()) cmdScroll.scrollTo(cmdScroll.maxValue)
    }

    DisposableEffect(Unit) {
        onDispose {
            val st = activeStream
            activeStream = null
            if (st != null) Thread { runCatching { st.close() } }.start()
        }
    }

    fun sendToCurrentWorker(raw: String) {
        val sid = viewMode
        if (sid == "commander" || sid.isBlank()) return
        val st = activeStream
        scope.launch(Dispatchers.IO) {
            if (st != null) {
                runCatching {
                    val line = JSONObject().put("type", "input").put("text", raw).toString() + "\n"
                    st.outputStream.write(line.toByteArray(Charsets.UTF_8))
                    st.outputStream.flush()
                }.onFailure {
                    runCatching { PcDirectBridge.sendLiveAgentInput(context, pc, sid, raw) }
                }
            } else {
                runCatching { PcDirectBridge.sendLiveAgentInput(context, pc, sid, raw) }
            }
        }
    }

    fun dispatchToCommander(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || dispatching) return
        dispatching = true
        scope.launch {
            val cwd = newCwd.ifBlank { ws?.workspaces?.firstOrNull().orEmpty() }
            runCatching { PcDirectBridge.dispatchCommander(context, pc, clean, cwd) }
                .onSuccess {
                    cmdDraft = ""
                    refreshCommanderAndSessions()
                }
                .onFailure {
                    Toast.makeText(context, "派发失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
            dispatching = false
        }
    }

    val currentSummary = sessions.firstOrNull { it.id == viewMode }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF100F1B))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // 1. Sleek Top Bar: Strict Back + Clickable Commander Config + Multi-Spawn + Kill All
        Row(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF19172A))
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = Color.White, modifier = Modifier.size(18.dp))
            }
            Surface(
                onClick = { showCommanderSheet = true },
                color = Color(0xFF2E2654),
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    "🧠 总指挥:${commanderConfig.badge} ▾",
                    color = Color(0xFFE9D5FF),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                )
            }
            Surface(
                onClick = { showNewBar = !showNewBar },
                color = Color(0xFF2C2844),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("＋ 多开", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
            }
            Surface(
                onClick = {
                    scope.launch {
                        val n = runCatching { PcDirectBridge.killAllLiveAgents(context, pc) }.getOrDefault(0)
                        Toast.makeText(context, "已急停 $n 个终端", Toast.LENGTH_SHORT).show()
                        refreshCommanderAndSessions()
                    }
                },
                color = Color(0xFFDC2626),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("■ 急停", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
            }
        }

        // 2. Multi-Instance Tab Strip: [🧠 总指挥] + [Claude #1] [Claude #2] [Codex #1] [PS #1]...
        Row(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF141323))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val isCmd = viewMode == "commander"
            Surface(
                onClick = { viewMode = "commander"; refreshCommanderAndSessions() },
                shape = RoundedCornerShape(999.dp),
                color = if (isCmd) Color(0xFF6846EF) else Color(0xFF26233C)
            ) {
                Text(
                    "🧠 总指挥",
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = if (isCmd) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp)
                )
            }
            sessions.forEach { s ->
                val sel = viewMode == s.id
                val dotColor = when (s.state) {
                    "running" -> Color(0xFF4ADE80)
                    "done" -> Color(0xFF60A5FA)
                    else -> Color(0xFFF87171)
                }
                Surface(
                    onClick = { viewMode = s.id },
                    shape = RoundedCornerShape(999.dp),
                    color = if (sel) Color(0xFF5D3FD9) else Color(0xFF232036)
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(Modifier.size(7.dp).background(dotColor, CircleShape))
                        Text(s.displayTitle, color = Color.White, fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }

        // 3. Inline Multi-Spawn Bar (+ 多开 Claude / Codex / Gemini / PowerShell)
        AnimatedVisibility(visible = showNewBar) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1D1B30))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val choices = buildList {
                        add("claude" to "Claude Code")
                        add("codex" to "Codex CLI")
                        add("gemini" to "Gemini CLI")
                        add("powershell" to "PowerShell")
                        ws?.agents?.filter { it.installed && it.id !in setOf("claude", "codex", "gemini", "powershell") }
                            ?.forEach { add(it.id to it.name) }
                    }
                    choices.forEach { (id, label) ->
                        FilterChip(
                            selected = newAgentId == id,
                            onClick = { newAgentId = id },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = newPrompt,
                    onValueChange = { newPrompt = it },
                    placeholder = { Text("首条指令（可选，支持同工具无限多开）", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF8B6BFF),
                        unfocusedBorderColor = Color(0xFF3E395E)
                    )
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (startingNew) return@Button
                            startingNew = true
                            scope.launch {
                                val cwd = newCwd.ifBlank { ws?.workspaces?.firstOrNull().orEmpty() }
                                runCatching { PcDirectBridge.startLiveAgent(context, pc, newAgentId, cwd, "full", newPrompt.trim()) }
                                    .onSuccess { created ->
                                        newPrompt = ""
                                        showNewBar = false
                                        viewMode = created.id
                                        refreshCommanderAndSessions()
                                        Toast.makeText(context, "已多开 ${created.displayTitle}", Toast.LENGTH_SHORT).show()
                                    }
                                    .onFailure { Toast.makeText(context, "多开失败：${it.message}", Toast.LENGTH_SHORT).show() }
                                startingNew = false
                            }
                        },
                        enabled = !startingNew,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) { Text(if (startingNew) "启动中…" else "立即多开此终端", fontSize = 12.5.sp) }
                    OutlinedButton(onClick = { showNewBar = false }, shape = RoundedCornerShape(10.dp)) {
                        Text("取消", fontSize = 12.sp, color = Color(0xFFCBD5E1))
                    }
                }
            }
        }

        // 4. Main Content Area: Commander View vs Live ConPTY Worker View
        if (viewMode == "commander") {
            // Meta bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF171628))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "并发 ${sessions.size} 终端 · ${if (commanderConfig.syncNativeCliHistory) "📝 已计入桌面原生 CLI 历史" else "临时会话"}",
                    color = Color(0xFFA5B4FC),
                    fontSize = 10.5.sp,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "接入设置",
                    color = Color(0xFF4ADE80),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { showCommanderSheet = true }.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            // Commander Chat + Inline Worker Feedback Cards
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(cmdScroll)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (streamError != null) {
                    Text(streamError.orEmpty(), color = Color(0xFFFCA5A5), fontSize = 12.sp)
                }
                commanderMsgs.forEach { msg ->
                    if (msg.role == "user") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Surface(
                                color = Color(0xFF4C35B8),
                                shape = RoundedCornerShape(15.dp, 15.dp, 4.dp, 15.dp),
                                modifier = Modifier.widthIn(max = 290.dp)
                            ) {
                                Text(msg.text, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(10.dp))
                            }
                        }
                    } else {
                        Surface(
                            color = Color(0xFF1A192D),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(0.7.dp, Color(0xFF2D2A4A)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("🧠 胖嘟总指挥（${commanderConfig.badge}）", color = Color(0xFFC4B5FD), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                Text(msg.text, color = Color(0xFFE5E7EB), fontSize = 12.5.sp, lineHeight = 18.sp)
                                msg.feedbackCards.forEach { fc ->
                                    val isWait = fc.state == "wait"
                                    Surface(
                                        color = if (isWait) Color(0x28D98218) else Color(0x2212A173),
                                        border = BorderStroke(0.8.dp, if (isWait) Color(0x66D98218) else Color(0x5512A173)),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(fc.title, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                                            if (fc.nativeResumeCmd.isNotBlank()) {
                                                Text(
                                                    "📝 桌面可续聊：${fc.nativeResumeCmd}",
                                                    color = Color(0xFFA5B4FC),
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.sp
                                                )
                                            }
                                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                if (isWait) {
                                                    SmallTermPill("✓ 同意继续 (y)", bg = Color(0xFF6846EF)) {
                                                        scope.launch {
                                                            PcDirectBridge.replyCommanderFeedback(context, pc, fc.sessionId, true)
                                                            refreshCommanderAndSessions()
                                                        }
                                                    }
                                                    SmallTermPill("✕ 拒绝 (n)", bg = Color(0xFFDC2626)) {
                                                        scope.launch {
                                                            PcDirectBridge.replyCommanderFeedback(context, pc, fc.sessionId, false)
                                                            refreshCommanderAndSessions()
                                                        }
                                                    }
                                                }
                                                SmallTermPill("👁 进终端") { viewMode = fc.sessionId }
                                                if (fc.nativeResumeCmd.isNotBlank()) {
                                                    SmallTermPill("↗ 桌面续聊") { copyToClipboard("resume", fc.nativeResumeCmd) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Quick Commander chips + input bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF151425))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SmallTermPill("＋ 多开Claude") { dispatchToCommander("多开一个 Claude 终端并汇报进度") }
                SmallTermPill("⚡ 并发派活") { dispatchToCommander("让 Claude 和 Codex 并发检查当前项目并汇报") }
                SmallTermPill("🔄 刷新反馈") { refreshCommanderAndSessions() }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF19172A))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = cmdDraft,
                    onValueChange = { cmdDraft = it },
                    placeholder = { Text("跟总指挥说一句话，多开并指挥电脑终端…", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { dispatchToCommander(cmdDraft) }),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF8B6BFF),
                        unfocusedBorderColor = Color(0xFF3A355A)
                    )
                )
                Button(
                    onClick = { dispatchToCommander(cmdDraft) },
                    enabled = !dispatching && cmdDraft.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(48.dp)
                ) { Text(if (dispatching) "…" else "派发", fontSize = 13.sp) }
            }
        } else {
            // Worker ConPTY Live Terminal View
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF171628))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    statusBanner,
                    color = Color(0xFF7BF5C2),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val resumeCmd = currentSummary?.resumeCommand.orEmpty()
                if (resumeCmd.isNotBlank()) {
                    SmallTermPill("📝 续聊", bg = Color(0xFF282648)) { copyToClipboard("resume", resumeCmd) }
                }
                if (currentSummary?.state == "running") {
                    SmallTermPill("■ 停", bg = Color(0xFFDC2626)) {
                        scope.launch {
                            PcDirectBridge.killLiveAgent(context, pc, currentSummary.id)
                            refreshCommanderAndSessions()
                        }
                    }
                }
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color(0xFF0C0B14))
                    .verticalScroll(termScroll)
                    .padding(10.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = streamError ?: terminalText.ifEmpty { "等待终端输出…" },
                        color = if (streamError != null) Color(0xFFFCA5A5) else Color(0xFFE6ECFF),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }

            // Quick interactive terminal keys
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF151425))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SmallTermPill("↵ 回车") { sendToCurrentWorker("\r") }
                SmallTermPill("✓ y 同意", bg = Color(0xFF15803D)) { sendToCurrentWorker("y\r") }
                SmallTermPill("✕ n 拒绝", bg = Color(0xFFB91C1C)) { sendToCurrentWorker("n\r") }
                SmallTermPill("Ctrl+C") { sendToCurrentWorker("\u0003") }
                SmallTermPill("📋 复制输出") { copyToClipboard("terminal", terminalText.takeLast(8000)) }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF19172A))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = inputDraft,
                    onValueChange = { inputDraft = it },
                    placeholder = { Text("插话 ${currentSummary?.displayTitle ?: "终端"}（自动计入桌面历史）…", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        sendToCurrentWorker(inputDraft + "\r"); inputDraft = ""
                    }),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF8B6BFF),
                        unfocusedBorderColor = Color(0xFF3A355A)
                    )
                )
                Button(
                    onClick = { sendToCurrentWorker(inputDraft + "\r"); inputDraft = "" },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.height(48.dp)
                ) { Text("发送", fontSize = 13.sp) }
            }
        }
    }

    // Commander Engine Config Bottom Sheet (Cloud API Model OR Local Logged-in CLI Account)
    if (showCommanderSheet) {
        var mode by remember(commanderConfig) { mutableStateOf(commanderConfig.mode) }
        var apiModel by remember(commanderConfig) { mutableStateOf(commanderConfig.apiModel) }
        var apiUrl by remember(commanderConfig) { mutableStateOf(commanderConfig.apiBaseUrl) }
        var apiKey by remember { mutableStateOf("") }
        var localCli by remember(commanderConfig) { mutableStateOf(commanderConfig.localCliTool) }
        var autoFb by remember(commanderConfig) { mutableStateOf(commanderConfig.autoFeedback) }
        var syncHist by remember(commanderConfig) { mutableStateOf(commanderConfig.syncNativeCliHistory) }
        var saving by remember { mutableStateOf(false) }

        ModalBottomSheet(onDismissRequest = { showCommanderSheet = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("选定总指挥 · API / 本机账号接入与原生历史", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mode == "api", onClick = { mode = "api" }, label = { Text("☁ 云端 API 模型") }, modifier = Modifier.weight(1f))
                    FilterChip(selected = mode == "local_cli", onClick = { mode = "local_cli" }, label = { Text("🖥 本机已登录账号") }, modifier = Modifier.weight(1f))
                }
                if (mode == "api") {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("GPT-6.3 Astra", "Claude Opus 4.5", "Gemini 3 Pro", "Codex Auto Review", "DeepSeek R2").forEach { m ->
                            FilterChip(selected = apiModel == m, onClick = { apiModel = m }, label = { Text(m, fontSize = 11.5.sp) })
                        }
                    }
                    OutlinedTextField(apiUrl, { apiUrl = it }, label = { Text("API 地址（OpenAI 兼容 / 中转站）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        apiKey, { apiKey = it },
                        label = { Text("API Key（留空保持当前：${commanderConfig.apiKeyMasked}）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text("直接调用电脑上已登录订阅的官方 CLI 当总指挥，无需额外 API Key：", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("claude" to "Claude Code", "codex" to "Codex CLI", "antigravity" to "Antigravity", "gemini" to "Gemini CLI").forEach { (id, label) ->
                            FilterChip(selected = localCli == id, onClick = { localCli = id }, label = { Text(label, fontSize = 12.sp) })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("子终端自动回报与确认推送", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text("完成、报错或遇到 y/n 确认时实时回传总指挥", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = autoFb, onCheckedChange = { autoFb = it })
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("计入桌面端 Claude / Codex 原生历史", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text("真实写入 ~/.claude 与 ~/.codex，电脑终端可直接 --resume 续聊", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = syncHist, onCheckedChange = { syncHist = it })
                }
                Button(
                    onClick = {
                        if (saving) return@Button
                        saving = true
                        scope.launch {
                            runCatching {
                                PcDirectBridge.updateCommanderConfig(context, pc, mode, apiModel, apiUrl, apiKey.ifBlank { null }, localCli, autoFb, syncHist)
                            }.onSuccess { updated ->
                                commanderConfig = updated
                                showCommanderSheet = false
                                Toast.makeText(context, "已同步总指挥配置到电脑：${updated.badge}", Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                Toast.makeText(context, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
                            }
                            saving = false
                        }
                    },
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp)
                ) { Text(if (saving) "同步中…" else "保存并同步到电脑", fontWeight = FontWeight.Bold) }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun SmallTermPill(label: String, bg: Color = Color(0xFF28253E), onClick: () -> Unit) {
    Surface(onClick = onClick, color = bg, shape = RoundedCornerShape(8.dp)) {
        Text(
            label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            maxLines = 1
        )
    }
}
