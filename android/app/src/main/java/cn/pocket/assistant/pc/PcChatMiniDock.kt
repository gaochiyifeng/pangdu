package cn.pocket.assistant.pc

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.launchUnifiedRemoteDesktop
import cn.pocket.assistant.openComputer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Slim, zero-popup chat companion overlays:
 * 1. Inline non-modal approval card (only when Smart/Strict requires tap)
 * 2. Live Agent Terminal Card (real-time 3-line peek + 1-tap [全屏看终端] + [■ 停])
 * 3. Inline quick-connect strip (9-digit Device Code + Password OR Scan QR) & multi-PC/dir/agent drawer!
 */
@Composable
internal fun PcChatMiniDock(
    conversationKey: String?,
    expanded: Boolean,
    showQuickConnect: Boolean,
    onDismissOverlays: () -> Unit,
    onStartProjectChat: ((Computer, String, String) -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val savedAll by PcDirectBridge.savedComputers.collectAsState()
    val connectedIds by PcDirectBridge.connectedPcIds.collectAsState()
    val routes by PcDirectBridge.routeByPcId.collectAsState()
    val workspacesMap by PcDirectBridge.workspaces.collectAsState()
    val bindVer by PcDirectBridge.bindingVersion.collectAsState()
    val pendingApproval by PcDirectBridge.pendingApproval.collectAsState()
    val liveTask by PcDirectBridge.liveTask.collectAsState()

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { PcDirectBridge.refreshSavedComputers(context) }
    }

    val pairedPcs = remember(savedAll, bindVer) {
        val fromFlow = savedAll.filter { it.isTunnel && it.fingerprint.isNotBlank() && it.pairedPhone.isNotBlank() }
        if (fromFlow.isNotEmpty()) fromFlow else PcDirectBridge.loadPairedComputers(context)
    }

    val binding = remember(conversationKey, bindVer, pairedPcs) {
        PcDirectBridge.bindingFor(conversationKey, pairedPcs.firstOrNull()?.id.orEmpty())
    }
    val mountedIds = remember(binding, pairedPcs) { binding.mountedIds(pairedPcs) }
    val activePc = pairedPcs.firstOrNull { it.id == binding.pcId } ?: pairedPcs.firstOrNull()
    val ws = activePc?.let { workspacesMap[it.id] }
    val displayCwd = binding.cwd.ifBlank { ws?.workspaces?.firstOrNull().orEmpty() }

    var showBrowser by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var quickTarget by remember { mutableStateOf("") }
    var quickPassword by remember { mutableStateOf("") }
    var quickBusy by remember { mutableStateOf(false) }
    var quickErr by remember { mutableStateOf<String?>(null) }

    fun ensureConnect(pc: Computer) {
        if (connecting) return
        scope.launch {
            connecting = true
            connectError = null
            runCatching { PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) }
                .onFailure { connectError = it.message ?: "连接电脑失败" }
            connecting = false
        }
    }

    LaunchedEffect(expanded, activePc?.id) {
        if (expanded && activePc != null && ws == null && !connecting) ensureConnect(activePc)
    }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 1. Inline Non-Modal Permission Card
        val approval = pendingApproval?.takeIf { it.conversationKey == conversationKey || conversationKey == null }
        AnimatedVisibility(visible = approval != null) {
            if (approval != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFFFFF8E6),
                    border = BorderStroke(0.8.dp, Color(0xFFF5C876)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Shield, null, Modifier.size(15.dp), tint = Color(0xFFB45309))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                "${approval.pcName} · ${approval.title}",
                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF92400E),
                                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            approval.detail, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                            color = Color(0xFF78350F), maxLines = 2, overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                onClick = { PcDirectBridge.resolveApproval(approval.id, PcApprovalDecision.ALLOW_ONCE) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp), shape = RoundedCornerShape(8.dp)
                            ) { Text("允许", fontSize = 11.sp) }
                            FilledTonalButton(
                                onClick = { PcDirectBridge.resolveApproval(approval.id, PcApprovalDecision.ALLOW_CONVERSATION) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp), shape = RoundedCornerShape(8.dp)
                            ) { Text("本对话免确认", fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = { PcDirectBridge.resolveApproval(approval.id, PcApprovalDecision.DENY) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp), shape = RoundedCornerShape(8.dp)
                            ) { Text("拒绝", fontSize = 11.sp) }
                        }
                    }
                }
            }
        }

        // 2. Live Agent Terminal Card (Approved in agent_terminal_ui_plan.md!)
        val running = liveTask
        AnimatedVisibility(visible = running != null) {
            if (running != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF141222),
                    border = BorderStroke(0.8.dp, Color(0xFF342E54)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (running.running) {
                                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.8.dp, color = Color(0xFF4ADE80))
                            } else {
                                Box(Modifier.size(7.dp).background(Color(0xFF60A5FA), CircleShape))
                            }
                            Text(
                                "${running.pcName} · ${running.label}",
                                color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                            )
                            Surface(
                                onClick = {
                                    openComputer(
                                        context,
                                        selectPcId = running.pcId,
                                        launchMode = "agent_terminal",
                                        sessionId = running.liveSessionId
                                    )
                                },
                                shape = RoundedCornerShape(7.dp),
                                color = Color(0xFF5D3FD9)
                            ) {
                                Text("全屏看终端", Modifier.padding(horizontal = 8.dp, vertical = 3.dp), color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
                            }
                            if (running.running) {
                                Surface(
                                    onClick = { PcDirectBridge.stopLiveTask() },
                                    shape = RoundedCornerShape(7.dp),
                                    color = Color(0xFFDC2626)
                                ) {
                                    Text("■ 停", Modifier.padding(horizontal = 7.dp, vertical = 3.dp), color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                        if (running.logTail.isNotBlank()) {
                            Text(
                                running.logTail.trim().lines().takeLast(3).joinToString("\n"),
                                color = Color(0xFFCBD5E1),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                lineHeight = 14.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // 3. Inline Quick Connect Strip (9-digit Device Code / LAN IP + Password, ZERO modal AlertDialog!)
        AnimatedVisibility(visible = showQuickConnect) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("免同意直连电脑", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { onDismissOverlays(); openComputer(context, autoScan = true) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) { Text("扫一扫", fontSize = 11.5.sp) }
                        IconButton(onClick = onDismissOverlays, modifier = Modifier.size(26.dp)) {
                            Icon(Icons.Outlined.Close, "收起", Modifier.size(16.dp))
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = quickTarget,
                            onValueChange = { quickTarget = it },
                            placeholder = { Text("9位设备码 或 IP", fontSize = 11.5.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1.25f),
                            textStyle = LocalTextStyle.current.copy(fontSize = 12.5.sp, fontFamily = FontFamily.Monospace),
                            shape = RoundedCornerShape(10.dp)
                        )
                        OutlinedTextField(
                            value = quickPassword,
                            onValueChange = { quickPassword = it },
                            placeholder = { Text("连接密码", fontSize = 11.5.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.weight(1f),
                            textStyle = LocalTextStyle.current.copy(fontSize = 12.5.sp),
                            shape = RoundedCornerShape(10.dp)
                        )
                    }
                    if (quickErr != null) {
                        Text(quickErr.orEmpty(), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Button(
                        onClick = {
                            if (quickBusy) return@Button
                            quickBusy = true
                            quickErr = null
                            scope.launch {
                                runCatching {
                                    PcDirectBridge.connectUnattendedByCode(context, quickTarget.trim(), quickPassword.trim())
                                }.onSuccess { pc ->
                                    PcDirectBridge.toggleMountedPc(conversationKey, pc.id, PcDirectBridge.loadPairedComputers(context))
                                    quickTarget = ""
                                    quickPassword = ""
                                    Toast.makeText(context, "已连上 ${pc.name} 并挂载到对话", Toast.LENGTH_SHORT).show()
                                    onDismissOverlays()
                                }.onFailure {
                                    quickErr = it.message ?: "连接失败"
                                }
                                quickBusy = false
                            }
                        },
                        enabled = !quickBusy && quickTarget.trim().length >= 7 && quickPassword.trim().length >= 4,
                        modifier = Modifier.fillMaxWidth().height(36.dp),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text(if (quickBusy) "正在加密连接…" else "免同意连接并挂载到当前对话", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // 4. Inline Expanded Multi-PC / Workspace / Agent / Permission Drawer
        AnimatedVisibility(visible = expanded && activePc != null) {
            if (activePc != null) {
                val isOnline = activePc.id in connectedIds
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "已挂载 ${mountedIds.size} 台电脑 · 主控 ${activePc.name}",
                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            TextButton(
                                onClick = { if (isOnline) PcDirectBridge.disconnect(activePc.id) else ensureConnect(activePc) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp)
                            ) {
                                Text(
                                    if (connecting) "连接中" else if (isOnline) "断开" else "重连",
                                    fontSize = 11.sp,
                                    color = if (isOnline) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                            }
                            IconButton(onClick = onDismissOverlays, modifier = Modifier.size(26.dp)) {
                                Icon(Icons.Outlined.ExpandMore, "收起", Modifier.size(16.dp))
                            }
                        }
                        if (isOnline) {
                            Text("● ${routes[activePc.id].orEmpty()}", fontSize = 10.5.sp, color = Color(0xFF15803D))
                        }
                        if (connectError != null) {
                            Text(connectError.orEmpty(), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        }
                        // Project Dir
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("目录：", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                displayCwd.ifBlank { "默认目录" },
                                fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { showBrowser = !showBrowser },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(24.dp)
                            ) { Text(if (showBrowser) "收起" else "切换目录", fontSize = 11.sp) }
                        }
                        if (showBrowser) {
                            InlinePcDirectoryBrowser(
                                pc = activePc,
                                initialPath = displayCwd,
                                workspaces = ws?.workspaces.orEmpty(),
                                drives = ws?.drives.orEmpty(),
                                onSelectDir = { dir ->
                                    PcDirectBridge.updateBinding(conversationKey) { it.copy(pcId = activePc.id, cwd = dir) }
                                    showBrowser = false
                                },
                                onClose = { showBrowser = false }
                            )
                        }
                        // Agents + Permissions (compact single row)
                        val installedAgents = ws?.agents?.filter { it.installed && it.kind == "agent" }.orEmpty()
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            FilterChip(
                                selected = !binding.directDispatch,
                                onClick = { PcDirectBridge.updateBinding(conversationKey) { it.copy(agentId = "auto", directDispatch = false) } },
                                label = { Text("胖嘟总控", fontSize = 10.5.sp) }
                            )
                            installedAgents.forEach { a ->
                                FilterChip(
                                    selected = binding.directDispatch && binding.agentId == a.id,
                                    onClick = { PcDirectBridge.updateBinding(conversationKey) { it.copy(agentId = a.id, directDispatch = true) } },
                                    label = { Text("直派 ${a.name}", fontSize = 10.5.sp) }
                                )
                            }
                            listOf("free" to "全权", "smart" to "智能", "strict" to "严格").forEach { (id, label) ->
                                FilterChip(
                                    selected = binding.permissionMode == id,
                                    onClick = { PcDirectBridge.updateBinding(conversationKey) { it.copy(permissionMode = id) } },
                                    label = { Text(label, fontSize = 10.5.sp) }
                                )
                            }
                        }
                        // Quick Actions (Sole Unified 60FPS Native Remote + AI Commander)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilledTonalButton(
                                onClick = { onDismissOverlays(); launchUnifiedRemoteDesktop(context, scope, activePc) },
                                modifier = Modifier.weight(1f).height(30.dp),
                                contentPadding = PaddingValues(0.dp), shape = RoundedCornerShape(9.dp)
                            ) { Text("60FPS 远控", fontSize = 11.sp) }
                            FilledTonalButton(
                                onClick = { onDismissOverlays(); openComputer(context, selectPcId = activePc.id, launchMode = "agent_terminal") },
                                modifier = Modifier.weight(1f).height(30.dp),
                                contentPadding = PaddingValues(0.dp), shape = RoundedCornerShape(9.dp)
                            ) { Text("AI 总指挥", fontSize = 11.sp) }
                            if (onStartProjectChat != null) {
                                OutlinedButton(
                                    onClick = { onDismissOverlays(); onStartProjectChat(activePc, displayCwd, binding.agentId) },
                                    modifier = Modifier.height(30.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), shape = RoundedCornerShape(9.dp)
                                ) { Text("新对话", fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}
