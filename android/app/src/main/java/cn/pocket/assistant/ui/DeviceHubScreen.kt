package cn.pocket.assistant.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.AssistantViewModel
import cn.pocket.assistant.launchUnifiedRemoteDesktop
import cn.pocket.assistant.openComputer
import cn.pocket.assistant.pinRemoteDesktopShortcut
import cn.pocket.assistant.pc.Computer
import cn.pocket.assistant.pc.DeviceCode
import cn.pocket.assistant.pc.LanBeaconDiscovery
import cn.pocket.assistant.pc.PcDirectBridge
import cn.pocket.assistant.pc.PcKeepAliveService
import cn.pocket.assistant.pc.PcRelayNode
import cn.pocket.assistant.pc.RelayPoolStore
import cn.pocket.assistant.stream.PhoneMirrorService
import cn.pocket.assistant.stream.StreamRoute
import cn.pocket.assistant.stream.WarmPunchPhase
import cn.pocket.assistant.stream.WarmPunchPool
import cn.pocket.assistant.updates.PortalAccountDevice
import cn.pocket.assistant.updates.PortalAccountStore
import cn.pocket.assistant.updates.PortalBetaClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class DeviceNetSnapshot(
    val controlMs: Int,
    val controlRoute: String,
    val direct21118Ms: Int,
    val relayLabel: String,
    val relayMs: Int,
    val speedMbps: Double,
    val isDirectLan: Boolean,
    val estimatedRoute: String,
    val estimatedDelayMs: Int,
    val estimatedFps: String
)

private suspend fun measureDeviceNetSnapshot(
    context: Context,
    pc: Computer,
    bestRelay: PcRelayNode?
): DeviceNetSnapshot = withContext(Dispatchers.IO) {
    val controlMs = runCatching { PcDirectBridge.measurePcLatencyMs(context, pc) }.getOrDefault(-1)
    val controlRoute = PcDirectBridge.routeKindFor(pc.id).orEmpty()
    val streamDirectPort = if (cn.pocket.assistant.BuildConfig.NATIVE_VIEWER) 21118 else cn.pocket.assistant.stream.PangduStreamProtocol.DEFAULT_STREAM_PORT
    val direct21118Ms = if (pc.host.isNotBlank() && !pc.host.startsWith("127.")) {
        RelayPoolStore.probeTcpMedianMs(pc.host, streamDirectPort, samples = 3, timeoutMs = 700)
    } else -1
    val meshIp = PcDirectBridge.cachedMeshIp(context, pc.id, pc)
    val mesh21118Ms = if (direct21118Ms <= 0 && RelayPoolStore.isCgnatMeshIpv4(meshIp) && meshIp != pc.host) {
        RelayPoolStore.probeTcpMedianMs(meshIp, streamDirectPort, samples = 2, timeoutMs = 900)
    } else -1
    val relayLabel = bestRelay?.name?.substringBefore("（")?.substringAfter("· ")?.trim().orEmpty().ifBlank { "自建节点" }
    val relayMs = bestRelay?.lastPingMs ?: -1
    val speedMbps = bestRelay?.lastSpeedMbps ?: -1.0

    val isDirectLan = direct21118Ms > 0 || mesh21118Ms > 0
    val estRoute: String
    val estDelay: Int
    val estFps: String
    when {
        direct21118Ms > 0 -> {
            estRoute = "局域网直连"
            estDelay = direct21118Ms
            estFps = if (direct21118Ms <= 25) "60 FPS（原画）" else "50–60 FPS"
        }
        mesh21118Ms > 0 -> {
            estRoute = "Tailscale Mesh 直连"
            estDelay = mesh21118Ms
            estFps = if (mesh21118Ms <= 60) "60 FPS（Mesh 原画）" else "45–60 FPS（Mesh）"
        }
        controlMs > 0 || relayMs > 0 -> {
            val baseDelay = when {
                relayMs > 0 && controlMs > 0 -> minOf(relayMs, controlMs)
                relayMs > 0 -> relayMs
                else -> controlMs
            }
            estDelay = baseDelay
            estRoute = if (speedMbps >= 6.0 || baseDelay in 1..150) "跨网 P2P / $relayLabel" else "${relayLabel}中继"
            estFps = when {
                speedMbps >= 10.0 && baseDelay < 150 -> "55–60 FPS（流畅）"
                speedMbps >= 5.0 || baseDelay < 220 -> "45–60 FPS（均衡）"
                speedMbps >= 2.0 || baseDelay < 360 -> "30–45 FPS（均衡）"
                else -> "20–30 FPS（省流）"
            }
        }
        else -> {
            estRoute = "待连上检测"
            estDelay = -1
            estFps = "—"
        }
    }
    DeviceNetSnapshot(
        controlMs = controlMs,
        controlRoute = controlRoute,
        direct21118Ms = direct21118Ms,
        relayLabel = relayLabel,
        relayMs = relayMs,
        speedMbps = speedMbps,
        isDirectLan = isDirectLan,
        estimatedRoute = estRoute,
        estimatedDelayMs = estDelay,
        estimatedFps = estFps
    )
}

/**
 * Slim-chrome, spacious Device Hub (Screen 3):
 * - No giant banner wasting half the screen: slim action bar + explicit "后台保持电脑在线" switch + inline zero-consent code/password connect
 * - Auto-discovered nearby LAN PCs + crisp per-PC cards with 4 direct actions (高清远控 / 极速远控 / AI终端 / 挂到对话)
 */
@Composable
internal fun DeviceHubScreen(
    vm: AssistantViewModel,
    active: Boolean = true,
    onSwitchToChat: (() -> Unit)? = null,
    open: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) resumeTick++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(active, resumeTick) {
        if (active) {
            withContext(Dispatchers.IO) {
                runCatching { cn.pocket.assistant.updates.PortalRelayTicketManager.refreshAndSync(context) }
                PcDirectBridge.refreshSavedComputers(context)
                if (PcDirectBridge.isKeepAliveEnabled(context)) {
                    runCatching { PcDirectBridge.preWarmAllAsync(context) }
                }
            }
        }
    }

    val savedPcs by PcDirectBridge.savedComputers.collectAsState()
    val connectedPcIds by PcDirectBridge.connectedPcIds.collectAsState()
    val routesByPc by PcDirectBridge.routeByPcId.collectAsState()
    val latencyByPc by PcDirectBridge.latencyMsByPcId.collectAsState()
    val keepAliveOn by PcDirectBridge.keepAliveEnabled.collectAsState()
    val warmByPc by WarmPunchPool.statusByPc.collectAsState()
    val mirrorState by PhoneMirrorService.uiState.collectAsState()
    LaunchedEffect(active) {
        if (active) PhoneMirrorService.ensureCredentials(context)
    }
    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            PhoneMirrorService.startWithProjection(context, res.resultCode, data)
            Toast.makeText(context, "已开启电脑控手机（高清投屏模式）", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "未授权录屏，已取消开启", Toast.LENGTH_SHORT).show()
        }
    }
    var networkChangeTick by remember { mutableIntStateOf(0) }
    var probingLatency by remember { mutableStateOf(false) }
    var latencyReport by remember { mutableStateOf<List<String>>(emptyList()) }
    var netByPc by remember { mutableStateOf<Map<String, DeviceNetSnapshot>>(emptyMap()) }
    var probingPcId by remember { mutableStateOf<String?>(null) }

    // Listen for Wi-Fi <-> 5G changes so WarmPunchPool clears 60s failure cooldown and retries automatically!
    DisposableEffect(active) {
        if (!active) return@DisposableEffect onDispose { }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                WarmPunchPool.onNetworkChanged()
                networkChangeTick++
            }
        }
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
        onDispose { runCatching { cm?.unregisterNetworkCallback(cb) } }
    }

    fun resolveSignalAddrsForPunch(): List<String> {
        return RelayPoolStore.orderedSignalServers(context)
    }

    // Effortless auto-probe + Scheme A+ auto pre-punch on DeviceHub entry / network change!
    LaunchedEffect(active, savedPcs.map { it.id }, networkChangeTick) {
        if (!active) return@LaunchedEffect
        val paired = savedPcs.filter { it.isTunnel && it.fingerprint.isNotBlank() }
        if (paired.isEmpty()) return@LaunchedEffect
        val loadedPool = RelayPoolStore.load(context)
        val poolNow = if (loadedPool.nodes.none { it.lastPingMs > 0 }) {
            runCatching { RelayPoolStore.probeAll(context) }.getOrDefault(loadedPool)
        } else loadedPool
        val bestRelay = poolNow.nodes.filter { it.enabled && it.lastPingMs > 0 }.minByOrNull { it.lastPingMs }
            ?: poolNow.activePrimary()
        val unmeasured = paired.filter { it.id !in netByPc }.take(3)
        if (unmeasured.isNotEmpty()) {
            val measured = coroutineScope {
                unmeasured.map { pc -> async { pc.id to measureDeviceNetSnapshot(context, pc, bestRelay) } }.awaitAll()
            }
            netByPc = netByPc + measured
        }
        // Smart background pre-punch across ALL authorized signaling servers (avoids cross-node false offline!)
        val sigAddrs = RelayPoolStore.orderedSignalServers(context)
        if (sigAddrs.isNotEmpty()) {
            paired.take(2).forEach { pc ->
                val snap = netByPc[pc.id]
                val code = DeviceCode.of(pc).orEmpty()
                if (code.isNotBlank() && snap?.isDirectLan != true) {
                    WarmPunchPool.triggerPrePunch(pc.id, pc.name, code, sigAddrs, forceManual = false)
                }
            }
        }
    }

    var nearbyPcs by remember { mutableStateOf<List<cn.pocket.assistant.pc.DiscoveredPc>>(emptyList()) }
    LaunchedEffect(active) {
        if (active) {
            LanBeaconDiscovery.observeNearbyPcs().collect { foundList ->
                nearbyPcs = foundList
                foundList.forEach { f ->
                    PcDirectBridge.updateHostFromLanDiscovery(context, f.fingerprint, f.host, f.port, f.nativeP2pId)
                }
            }
        }
    }

    var showCodeForm by remember { mutableStateOf(false) }
    var targetInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var connectingCode by remember { mutableStateOf(false) }
    var codeError by remember { mutableStateOf<String?>(null) }
    var showPhoneTools by remember { mutableStateOf(false) }
    var openingRemotePcId by remember { mutableStateOf<String?>(null) }

    // Same-account cloud-discovered PCs (Plan A: auto-list PCs, ask PC access password once per phone)
    var accountSignedIn by remember { mutableStateOf(false) }
    var accountEmail by remember { mutableStateOf("") }
    var accountDevices by remember { mutableStateOf<List<PortalAccountDevice>>(emptyList()) }
    var loadingAccountDevices by remember { mutableStateOf(false) }
    var accountDevicesError by remember { mutableStateOf<String?>(null) }
    var cloudConnectTarget by remember { mutableStateOf<PortalAccountDevice?>(null) }
    var cloudPwInput by remember { mutableStateOf("") }
    var cloudConnecting by remember { mutableStateOf(false) }
    var cloudConnectError by remember { mutableStateOf<String?>(null) }
    var unbindConfirmTarget by remember { mutableStateOf<PortalAccountDevice?>(null) }

    fun refreshAccountDevices() {
        val sess = PortalAccountStore(context).load()
        accountSignedIn = sess.isSignedIn
        accountEmail = sess.email
        if (!sess.isSignedIn) {
            accountDevices = emptyList()
            accountDevicesError = null
            return
        }
        if (loadingAccountDevices) return
        loadingAccountDevices = true
        accountDevicesError = null
        scope.launch {
            runCatching { PortalBetaClient(context).fetchAccountDevices() }
                .onSuccess { list -> accountDevices = list }
                .onFailure { err -> accountDevicesError = err.message ?: "刷新账号设备列表失败" }
            loadingAccountDevices = false
        }
    }

    LaunchedEffect(active, resumeTick) {
        if (active) refreshAccountDevices()
    }

    fun launchNativeRemoteOneTap(pc: Computer, hintNativeId: String = "") {
        if (openingRemotePcId == pc.id) return
        launchUnifiedRemoteDesktop(
            context = context,
            scope = scope,
            pc = pc,
            hintNativeId = hintNativeId,
            onLoadingChanged = { loading -> openingRemotePcId = if (loading) pc.id else null }
        )
    }

    val a11yOn = remember(resumeTick) { vm.device.accessibilityEnabled }
    val overlayOn = remember(resumeTick) { Settings.canDrawOverlays(context) }
    val notifOn = remember(resumeTick) {
        (android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Slim Quick-Action Row (Replaces giant 180dp purple banner -> instant access to devices!)
        item(key = "quick_actions") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { showCodeForm = !showCodeForm },
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) {
                    Icon(Icons.Outlined.Key, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("设备码/密码连", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = { openComputer(context, autoScan = true) },
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) {
                    Icon(Icons.Outlined.QrCodeScanner, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("扫一扫 0点击连", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // 2. Inline Zero-Consent Device Code + Password Form
        item(key = "code_form") {
            AnimatedVisibility(visible = showCodeForm) {
                MuseCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "输入电脑 9 位设备码（同网/跨网自动优选）或局域网 IP，加无人值守密码免同意直连：",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = targetInput,
                            onValueChange = { targetInput = it },
                            label = { Text("9位设备码 或 局域网IP（如 192.168.1.102）", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.5.sp),
                            shape = RoundedCornerShape(12.dp)
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text("电脑连接密码", fontSize = 12.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )
                        if (codeError != null) {
                            Text(codeError.orEmpty(), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error)
                        }
                        Button(
                            onClick = {
                                if (connectingCode) return@Button
                                connectingCode = true
                                codeError = null
                                val cleanTarget = targetInput.trim()
                                val cleanPw = passwordInput.trim()
                                val hint = nearbyPcs.firstOrNull {
                                    val digits = cleanTarget.filter(Char::isDigit)
                                    it.host == cleanTarget || (digits.length == 9 && DeviceCode.ofFingerprint(it.fingerprint) == digits)
                                }
                                scope.launch {
                                    runCatching {
                                        PcDirectBridge.connectUnattendedByCode(
                                            context = context,
                                            targetRaw = cleanTarget,
                                            password = cleanPw,
                                            lanHintHost = hint?.host.orEmpty(),
                                            lanHintPort = hint?.port ?: 21120
                                        )
                                    }.onSuccess { pc ->
                                        targetInput = ""
                                        passwordInput = ""
                                        showCodeForm = false
                                        Toast.makeText(context, "已免同意连上 ${pc.name}", Toast.LENGTH_SHORT).show()
                                    }.onFailure {
                                        codeError = it.message ?: "连接失败"
                                    }
                                    connectingCode = false
                                }
                            },
                            enabled = !connectingCode && targetInput.trim().length >= 7 && passwordInput.trim().length >= 4,
                            modifier = Modifier.fillMaxWidth().height(42.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(if (connectingCode) "正在免同意加密连接…" else "立即连接并记住这台电脑", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // 3. Explicit Background Keep-Alive + 1-Tap Parallel Multi-Device & Relay Latency Checkup
        item(key = "keep_alive") {
            MuseCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        MuseIconBadge(
                            icon = Icons.Outlined.Sync,
                            tint = if (keepAliveOn) Color(0xFF16A34A) else Color(0xFF64748B),
                            size = 36
                        )
                        Column(Modifier.padding(horizontal = 10.dp).weight(1f)) {
                            Text("后台保持电脑在线", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (keepAliveOn) "切应用或 Wi-Fi/5G 切换并发无感重连" else "开启后可在对话与远控间零等待切换",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                if (probingLatency) return@FilledTonalButton
                                probingLatency = true
                                scope.launch {
                                    val pool = RelayPoolStore.probeAll(context)
                                    val bestRelay = pool.nodes.filter { it.enabled && it.lastPingMs > 0 }.minByOrNull { it.lastPingMs }
                                        ?: pool.activePrimary()
                                    val lines = mutableListOf<String>()
                                    val paired = savedPcs.filter { it.isTunnel && it.fingerprint.isNotBlank() }
                                    val measuredPairs = coroutineScope {
                                        paired.take(4).map { pc ->
                                            async { pc to measureDeviceNetSnapshot(context, pc, bestRelay) }
                                        }.awaitAll()
                                    }
                                    netByPc = netByPc + measuredPairs.associate { (pc, snap) -> pc.id to snap }
                                    measuredPairs.forEach { (pc, snap) ->
                                        val lanPart = if (snap.direct21118Ms > 0) "直连${snap.direct21118Ms}ms" else "跨网模式"
                                        val ctrlPart = if (snap.controlMs > 0) "控制${snap.controlMs}ms" else "控制未连"
                                        lines.add("🖥 ${pc.name}：${snap.estimatedRoute} · 预计 ${snap.estimatedFps}（$ctrlPart · $lanPart）")
                                    }
                                    pool.nodes.forEach { n ->
                                        val shortName = n.name.substringBefore("（").take(12)
                                        val spd = if (n.lastSpeedMbps > 0.05) " · ${String.format(java.util.Locale.US, "%.1f", n.lastSpeedMbps)} Mbps" else ""
                                        lines.add(if (n.lastPingMs > 0) "🌐 $shortName：${n.lastPingMs}ms$spd" else "🌐 $shortName：暂不可达")
                                    }
                                    latencyReport = lines
                                    probingLatency = false
                                }
                            },
                            enabled = !probingLatency,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(if (probingLatency) "测速中…" else "⚡ 测速体检", fontSize = 11.sp)
                        }
                        Spacer(Modifier.width(6.dp))
                        Switch(
                            checked = keepAliveOn,
                            onCheckedChange = { enabled ->
                                PcDirectBridge.setKeepAliveEnabled(context, enabled)
                                if (enabled) scope.launch { PcDirectBridge.preWarmAllAsync(context) }
                            }
                        )
                    }
                    AnimatedVisibility(visible = latencyReport.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("实测直连与官方中转延迟", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    Text(
                                        "收起",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.clickable { latencyReport = emptyList() }
                                    )
                                }
                                latencyReport.forEach { line ->
                                    Text(line, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Nearby Auto-Discovered LAN PCs
        if (nearbyPcs.isNotEmpty()) {
            item(key = "nearby_pcs") {
                MuseCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    accentBorder = Color(0xFF16A34A).copy(alpha = 0.35f),
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MuseStatusDot(online = true, size = 10.dp)
                            Spacer(Modifier.width(7.dp))
                            Text("附近同网电脑（${nearbyPcs.size}）", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text("自动发现", fontSize = 11.sp, color = Color(0xFF15803D))
                        }
                        nearbyPcs.forEach { found ->
                            val matched = savedPcs.firstOrNull { it.fingerprint == found.fingerprint && it.isTunnel }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .clickable {
                                        if (matched != null) {
                                            launchNativeRemoteOneTap(matched, found.nativeP2pId)
                                        } else {
                                            targetInput = "${found.host}:${found.port}"
                                            showCodeForm = true
                                        }
                                    }
                                    .padding(horizontal = 11.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(found.name, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${found.host}:${found.port}" + (if (found.relayOnline) " · 跨网就绪" else ""),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    if (matched != null) "直接远控 ›" else "密码直连 ›",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4.5. Same-Account Auto-Discovered PCs (Plan A: zero password stored on server)
        if (accountSignedIn) {
            item(key = "account_devices") {
                val onlineCount = accountDevices.count { it.online }
                MuseCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    accentBorder = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.CloudDone, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (accountDevices.isEmpty()) "账号名下电脑（自动发现）"
                                    else "账号名下电脑（在线 $onlineCount / ${accountDevices.size}）",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (accountEmail.isNotBlank()) {
                                    Text(
                                        accountEmail,
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            TextButton(
                                onClick = { refreshAccountDevices() },
                                enabled = !loadingAccountDevices,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(if (loadingAccountDevices) "同步中…" else "刷新", fontSize = 11.5.sp)
                            }
                        }
                        if (accountDevicesError != null) {
                            Text(accountDevicesError.orEmpty(), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        } else if (accountDevices.isEmpty() && !loadingAccountDevices) {
                            Text(
                                "在电脑端登录同一个胖嘟账号后，设备会自动出现在这里，无需抄设备码。",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            accountDevices.forEach { dev ->
                                val matched = savedPcs.firstOrNull { it.isTunnel && DeviceCode.of(it) == dev.deviceCode }
                                val netHint = buildList {
                                    when (dev.platform) {
                                        "macos" -> add("macOS")
                                        "linux" -> add("Linux")
                                        else -> add("Windows")
                                    }
                                    if (dev.lanIps.isNotEmpty()) add(dev.lanIps.first())
                                    if (dev.lanIpv6s.isNotEmpty()) add("IPv6")
                                    if (dev.meshIp.isNotBlank()) add("Mesh")
                                }.joinToString(" · ")
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                        .clickable {
                                            if (matched != null) {
                                                launchNativeRemoteOneTap(matched)
                                            } else {
                                                cloudConnectTarget = dev
                                                cloudPwInput = ""
                                                cloudConnectError = null
                                            }
                                        }
                                        .padding(horizontal = 11.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MuseStatusDot(online = dev.online, size = 9.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                dev.hostName,
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                if (dev.online) "在线" else "离线",
                                                fontSize = 10.5.sp,
                                                color = if (dev.online) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            "${DeviceCode.format(dev.deviceCode)} · $netHint",
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        if (matched != null) "直接远控 ›" else "首次连 ›",
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    IconButton(
                                        onClick = { unbindConfirmTarget = dev },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            Icons.Outlined.Close,
                                            contentDescription = "从账号解绑",
                                            modifier = Modifier.size(15.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Primary Content: Spacious Saved Computers List (Each PC = 1 clean card with 4 direct actions!)
        if (savedPcs.isEmpty()) {
            item(key = "empty_pcs") {
                MuseCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(24.dp)
                ) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MuseIconBadge(Icons.Outlined.LaptopWindows, MaterialTheme.colorScheme.primary, size = 48)
                        Text("还没有已连接的电脑", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (accountSignedIn) "在电脑端登录同一胖嘟账号会自动出现在上方，或点「设备码/密码连」/「扫一扫」连接。"
                            else "登录胖嘟账号可自动发现名下所有在线电脑，也可点上方「设备码/密码连」或「扫一扫」连接。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!accountSignedIn) {
                            FilledTonalButton(
                                onClick = { open("updates") },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("登录账号自动发现电脑", fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
        } else {
            items(savedPcs, key = { "pc:${it.id}" }) { pc ->
                val online = pc.id in connectedPcIds
                val routeNote = routesByPc[pc.id]
                val devCode = remember(pc.fingerprint) { DeviceCode.of(pc) }
                MuseCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    accentBorder = if (online) Color(0xFF16A34A).copy(alpha = 0.36f) else null,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    val warmStatus = warmByPc[pc.id]
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MuseStatusDot(online = online, size = 11.dp)
                            Column(Modifier.padding(horizontal = 9.dp).weight(1f)) {
                                Text(pc.name, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val rtt = latencyByPc[pc.id]
                                val rttTag = if (rtt != null && rtt > 0) " · ${rtt}ms" else ""
                                Text(
                                    (if (online) "在线$rttTag · ${routeNote ?: "加密直连"}" else "${pc.host}${if (devCode != null) " · 设备码 ${DeviceCode.format(devCode)}" else ""}"),
                                    fontSize = 11.5.sp,
                                    color = if (online) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            val isProbingThis = probingPcId == pc.id
                            val isPunchingThis = warmStatus?.phase == WarmPunchPhase.PUNCHING
                            TextButton(
                                onClick = {
                                    if (isPunchingThis) return@TextButton
                                    val code = devCode.orEmpty()
                                    val sigAddrs = resolveSignalAddrsForPunch()
                                    if (code.isBlank() || sigAddrs.isEmpty()) {
                                        Toast.makeText(context, "请先配对电脑并配置可用信令节点", Toast.LENGTH_SHORT).show()
                                    } else {
                                        WarmPunchPool.triggerPrePunch(pc.id, pc.name, code, sigAddrs, forceManual = true)
                                    }
                                },
                                enabled = !isPunchingThis,
                                contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(
                                    when {
                                        isPunchingThis -> "打洞中…"
                                        warmStatus?.isWarmReady == true -> "🟢已通"
                                        else -> "🎯打洞"
                                    },
                                    fontSize = 11.5.sp,
                                    color = if (warmStatus?.isWarmReady == true) Color(0xFF15803D) else MaterialTheme.colorScheme.primary
                                )
                            }
                            TextButton(
                                onClick = {
                                    if (isProbingThis) return@TextButton
                                    probingPcId = pc.id
                                    scope.launch {
                                        val pool = RelayPoolStore.probeAll(context)
                                        val bestRelay = pool.nodes.filter { it.enabled && it.lastPingMs > 0 }.minByOrNull { it.lastPingMs }
                                            ?: pool.activePrimary()
                                        val res = measureDeviceNetSnapshot(context, pc, bestRelay)
                                        netByPc = netByPc + (pc.id to res)
                                        probingPcId = null
                                    }
                                },
                                enabled = !isProbingThis,
                                contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) { Text(if (isProbingThis) "测速中…" else "⚡测速", fontSize = 11.5.sp) }
                            TextButton(
                                onClick = { openComputer(context, selectPcId = pc.id) },
                                contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) { Text("管理", fontSize = 11.5.sp) }
                        }

                        // Live IPv6 / IPv4 Pre-Punch Warm Hole Status Banner (Scheme A+)
                        if (warmStatus != null && warmStatus.phase != WarmPunchPhase.IDLE) {
                            val isWarm = warmStatus.isWarmReady
                            val isFail = warmStatus.phase == WarmPunchPhase.FAILED
                            val tint = when {
                                isWarm -> Color(0xFF15803D)
                                isFail -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.primary
                            }
                            val bg = when {
                                isWarm -> Color(0xFF16A34A).copy(alpha = 0.11f)
                                isFail -> MaterialTheme.colorScheme.surfaceContainerLow
                                else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            }
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = bg,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    val headline = if (isWarm) {
                                        val rLabel = when {
                                            warmStatus.isTcpDirect -> "IPv6 TCP 直连就绪"
                                            warmStatus.route == StreamRoute.P2P_V6 -> "IPv6 双向打洞热洞"
                                            else -> "IPv4 UDP 打洞热洞"
                                        }
                                        val rttPart = if (warmStatus.rttMs > 0) " · ${warmStatus.rttMs}ms" else ""
                                        "🟢 $rLabel$rttPart · 点远控 0.3s 秒连直出"
                                    } else {
                                        warmStatus.summary
                                    }
                                    Text(
                                        headline,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tint,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (warmStatus.detail.isNotBlank()) {
                                        Text(
                                            warmStatus.detail,
                                            fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        // Per-Device Concrete Latency, Speed & Estimated FPS Strip!
                        val pcSnap = netByPc[pc.id]
                        if (pcSnap != null) {
                            val accent = if (pcSnap.isDirectLan) Color(0xFF15803D) else MaterialTheme.colorScheme.primary
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = accent.copy(alpha = 0.08f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    val delayTxt = if (pcSnap.estimatedDelayMs > 0) "${pcSnap.estimatedDelayMs}ms" else "—"
                                    val speedTxt = if (pcSnap.speedMbps > 0.05) " · ${String.format(java.util.Locale.US, "%.1f", pcSnap.speedMbps)} Mbps" else ""
                                    Text(
                                        "预计：${pcSnap.estimatedRoute} · $delayTxt · ${pcSnap.estimatedFps}$speedTxt",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accent,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val details = listOfNotNull(
                                        if (pcSnap.controlMs > 0) "控制 ${pcSnap.controlMs}ms" else null,
                                        if (pcSnap.direct21118Ms > 0) "60FPS直连 ${pcSnap.direct21118Ms}ms" else "非同网(走P2P/中继)",
                                        if (pcSnap.relayMs > 0) "${pcSnap.relayLabel} ${pcSnap.relayMs}ms" else null
                                    ).joinToString(" · ")
                                    Text(
                                        details,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        // Unified Zero-JPEG Actions: Sole Native 60FPS Remote Desktop + AI Commander Terminal!
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val isFetchingRemote = openingRemotePcId == pc.id
                            val warmReady = warmByPc[pc.id]?.isWarmReady == true
                            Button(
                                onClick = { launchNativeRemoteOneTap(pc) },
                                enabled = !isFetchingRemote,
                                modifier = Modifier.weight(1.25f).height(38.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp)
                            ) {
                                Icon(Icons.Outlined.DesktopWindows, null, Modifier.size(15.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    when {
                                        isFetchingRemote -> "获取 ID…"
                                        warmReady -> "🚀 秒连 60FPS"
                                        else -> "60FPS 远控"
                                    },
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            FilledTonalButton(
                                onClick = { openComputer(context, selectPcId = pc.id, launchMode = "agent_terminal") },
                                modifier = Modifier.weight(1f).height(38.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp)
                            ) {
                                Icon(Icons.Outlined.Terminal, null, Modifier.size(15.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("AI 总指挥", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // Secondary quick mount to chat + pin desktop shortcut + connect/disconnect
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            OutlinedButton(
                                onClick = {
                                    PcDirectBridge.toggleMountedPc(vm.data.activeConversationKey, pc.id, PcDirectBridge.loadPairedComputers(context))
                                    scope.launch { runCatching { PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) } }
                                    Toast.makeText(context, "已挂载 ${pc.name} 到当前对话", Toast.LENGTH_SHORT).show()
                                    onSwitchToChat?.invoke()
                                },
                                modifier = Modifier.weight(1f).height(33.dp),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outlineVariant),
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Icon(Icons.Outlined.AddComment, null, Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("挂到对话", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = { pinRemoteDesktopShortcut(context, pc.id, pc.name) },
                                modifier = Modifier.weight(0.95f).height(33.dp),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outlineVariant),
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Text("📌 放桌面", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    if (online) PcDirectBridge.disconnect(pc.id)
                                    else scope.launch {
                                        runCatching { PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) }
                                            .onFailure { Toast.makeText(context, "连接失败：${it.message}", Toast.LENGTH_SHORT).show() }
                                    }
                                },
                                modifier = Modifier.height(33.dp),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.7.dp, MaterialTheme.colorScheme.outlineVariant),
                                contentPadding = PaddingValues(horizontal = 10.dp)
                            ) {
                                Text(if (online) "断开" else "连接", fontSize = 11.sp, color = if (online) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }

        // 5a. PC -> Phone Reverse Remote Control Card (Zero-Root, E2EE LAN + Cross-Network Relay!)
        item(key = "pc_to_phone_control") {
            MuseCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        MuseIconBadge(
                            Icons.Outlined.ScreenShare,
                            if (mirrorState.running) Color(0xFF15803D) else Color(0xFF4F46E5),
                            size = 36
                        )
                        Column(Modifier.padding(horizontal = 11.dp).weight(1f)) {
                            Text("电脑控手机（本机被控）", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (mirrorState.running) {
                                    val sigInfo = if (mirrorState.signalingOnlineCount > 0) "跨网已就绪" else "局域网就绪"
                                    val fpsInfo = if (mirrorState.fps > 0) " · ${mirrorState.fps} FPS" else ""
                                    "${mirrorState.statusText} · $sigInfo$fpsInfo"
                                } else {
                                    "免 Root / 免插线 · 电脑输入下方设备码与密码即可查看并操控本机"
                                },
                                fontSize = 11.sp,
                                color = if (mirrorState.running) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                val fmtCode = if (mirrorState.deviceCode.length == 9) {
                                    "${mirrorState.deviceCode.substring(0, 3)} ${mirrorState.deviceCode.substring(3, 6)} ${mirrorState.deviceCode.substring(6, 9)}"
                                } else mirrorState.deviceCode.ifBlank { "生成中…" }
                                Text(
                                    "手机设备码：$fmtCode",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    "密码：${mirrorState.password.ifBlank { "—" }}${if (mirrorState.lanIp.isNotBlank()) "  ·  IP: ${mirrorState.lanIp}" else ""}",
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("pangdu_phone_code", "${mirrorState.deviceCode} ${mirrorState.password}"))
                                    Toast.makeText(context, "已复制手机设备码与密码", Toast.LENGTH_SHORT).show()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("复制", fontSize = 11.5.sp)
                            }
                            TextButton(
                                onClick = {
                                    PhoneMirrorService.regeneratePassword(context)
                                    Toast.makeText(context, "已刷新本机控制密码", Toast.LENGTH_SHORT).show()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("换密码", fontSize = 11.5.sp)
                            }
                        }
                    }

                    if (!a11yOn) {
                        Surface(
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFFFFF7ED),
                            border = BorderStroke(0.6.dp, Color(0xFFFED7AA)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "未开启「胖嘟 · 手机控制」无障碍服务（仅能看画面、无法鼠标点击），点此前往开启 ›",
                                    fontSize = 11.sp,
                                    color = Color(0xFF9A3412)
                                )
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!mirrorState.running) {
                            Button(
                                onClick = {
                                    PhoneMirrorService.ensureCredentials(context)
                                    val mpm = context.getSystemService(MediaProjectionManager::class.java)
                                    if (mpm != null) {
                                        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                                    } else {
                                        PhoneMirrorService.startA11yFallback(context)
                                    }
                                },
                                modifier = Modifier.weight(1f).height(38.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp)
                            ) {
                                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("开启电脑控手机", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    PhoneMirrorService.stop(context)
                                    Toast.makeText(context, "已停止电脑控制本机", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f).height(38.dp),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
                            ) {
                                Icon(Icons.Outlined.StopCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.width(5.dp))
                                Text("停止被控", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // 5b. Multi-Region Relay & P2P Server Pool Entry
        item(key = "relay_pool") {
            MuseCard(
                onClick = { open("relay_servers") },
                haptic = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    MuseIconBadge(Icons.Outlined.Dns, MaterialTheme.colorScheme.primary, size = 36)
                    Column(Modifier.padding(horizontal = 11.dp).weight(1f)) {
                        Text("官方中转与直连加速", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Text("登录胖嘟邮箱账号启用官方中转 · 优先局域网 / IPv6 直连", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // 6. Collapsible Compact Footer for Phone Control & Smart Home (keeps PCs front & center!)
        item(key = "phone_tools") {
            MuseCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { showPhoneTools = !showPhoneTools },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MuseIconBadge(Icons.Outlined.Smartphone, Color(0xFF2563EB), size = 34)
                        Spacer(Modifier.width(10.dp))
                        Text("手机自动化权限与智能家居", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(
                            if (a11yOn && overlayOn) "已就绪" else "去开启",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (a11yOn && overlayOn) Color(0xFF15803D) else MaterialTheme.colorScheme.primary
                        )
                        Icon(if (showPhoneTools) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
                    }
                    AnimatedVisibility(visible = showPhoneTools) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                StatusPill("无障碍", a11yOn, Modifier.weight(1f))
                                StatusPill("悬浮窗", overlayOn, Modifier.weight(1f))
                                StatusPill("通知", notifOn, Modifier.weight(1f))
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilledTonalButton(onClick = { open("permissions") }, modifier = Modifier.weight(1f).height(34.dp), shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(0.dp)) {
                                    Text("手机权限", fontSize = 12.sp)
                                }
                                FilledTonalButton(onClick = { open("execution") }, modifier = Modifier.weight(1f).height(34.dp), shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(0.dp)) {
                                    Text("后台屏", fontSize = 12.sp)
                                }
                                FilledTonalButton(onClick = { open("home") }, modifier = Modifier.weight(1f).height(34.dp), shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(0.dp)) {
                                    Text("智能家居", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
        item(key = "bottom_pad") { Spacer(Modifier.height(6.dp)) }
    }

    cloudConnectTarget?.let { dev ->
        AlertDialog(
            onDismissRequest = { if (!cloudConnecting) cloudConnectTarget = null },
            title = { Text("首次连接 · ${dev.hostName}", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "设备码 ${DeviceCode.format(dev.deviceCode)} 已由账号自动同步。为保护电脑安全，服务器不存密码；本机仅需输一次电脑访问密码，之后一键直连：",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = cloudPwInput,
                        onValueChange = { cloudPwInput = it },
                        label = { Text("电脑访问密码", fontSize = 12.sp) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    if (cloudConnectError != null) {
                        Text(cloudConnectError.orEmpty(), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (cloudConnecting) return@Button
                        cloudConnecting = true
                        cloudConnectError = null
                        val cleanPw = cloudPwInput.trim()
                        val lanHint = dev.lanIps.firstOrNull().orEmpty()
                        scope.launch {
                            runCatching {
                                PcDirectBridge.connectUnattendedByCode(
                                    context = context,
                                    targetRaw = dev.deviceCode,
                                    password = cleanPw,
                                    lanHintHost = lanHint,
                                    lanHintPort = dev.controlPort
                                )
                            }.onSuccess { pc ->
                                cloudConnectTarget = null
                                cloudPwInput = ""
                                Toast.makeText(context, "已绑定并连上 ${pc.name}（之后免输密码）", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                cloudConnectError = err.message ?: "连接失败，请核对电脑密码与在线状态"
                            }
                            cloudConnecting = false
                        }
                    },
                    enabled = !cloudConnecting && cloudPwInput.trim().length >= 4
                ) {
                    Text(if (cloudConnecting) "加密连接中…" else "连接并记住")
                }
            },
            dismissButton = {
                TextButton(onClick = { if (!cloudConnecting) cloudConnectTarget = null }) { Text("取消") }
            }
        )
    }

    unbindConfirmTarget?.let { dev ->
        AlertDialog(
            onDismissRequest = { unbindConfirmTarget = null },
            title = { Text("从账号解绑电脑", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "确定将「${dev.hostName}」（${DeviceCode.format(dev.deviceCode)}）从当前账号的自动发现列表中移除吗？移除后若该电脑继续登录同一账号，下次心跳会自动重新上线。",
                    fontSize = 12.5.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = dev
                        unbindConfirmTarget = null
                        scope.launch {
                            runCatching { PortalBetaClient(context).removeAccountDevice(target.deviceCode) }
                                .onSuccess {
                                    accountDevices = accountDevices.filterNot { it.deviceCode == target.deviceCode }
                                    Toast.makeText(context, "已从账号列表移除 ${target.hostName}", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "移除失败", Toast.LENGTH_SHORT).show()
                                }
                        }
                    }
                ) { Text("确认移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { unbindConfirmTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
internal fun IconBadge(icon: ImageVector, tint: Color, size: Int = 40) {
    MuseIconBadge(icon = icon, tint = tint, size = size)
}

@Composable
private fun StatusPill(label: String, ready: Boolean, modifier: Modifier = Modifier) {
    val bg = if (ready) Color(0xFF16A34A).copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (ready) Color(0xFF15803D) else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(modifier = modifier, shape = RoundedCornerShape(9.dp), color = bg) {
        Row(
            Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(6.dp).background(if (ready) Color(0xFF16A34A) else Color(0xFF9CA3AF), CircleShape))
            Spacer(Modifier.width(4.dp))
            Text("$label ${if (ready) "开" else "关"}", fontSize = 11.sp, color = fg, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}
