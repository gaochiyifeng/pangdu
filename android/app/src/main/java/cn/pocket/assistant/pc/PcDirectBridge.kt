package cn.pocket.assistant.pc

import android.content.Context
import android.util.Base64
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class PcAgentInfo(
    val id: String,
    val name: String,
    val path: String,
    val kind: String,
    val installed: Boolean,
    val supportsPermissions: Boolean,
    val version: String
)

internal data class PcDriveInfo(
    val name: String,
    val label: String,
    val freeGb: Double
)

internal data class PcDirEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modified: String
)

internal data class PcWorkspaceInfo(
    val pcId: String,
    val host: String,
    val user: String,
    val homeDir: String,
    val desktopDir: String = "",
    val routeKind: String,
    val aiEnabled: Boolean,
    val remoteDesktopAutoAccept: Boolean,
    val aiPermissionMode: String,
    val agentPermissionMode: String,
    val nativeP2pId: String = "",
    val nativeP2pPassword: String = "",
    val lanIp: String = "",
    val meshIp: String = "",
    val nativeIdServer: String = "",
    val nativeRelayServer: String = "",
    val nativePublicKey: String = "",
    val drives: List<PcDriveInfo>,
    val workspaces: List<String>,
    val agents: List<PcAgentInfo>,
    val fetchedAt: Long = System.currentTimeMillis()
)

internal data class LiveAgentSessionSummary(
    val id: String,
    val pcId: String,
    val pcName: String,
    val agentId: String,
    val agentName: String,
    val label: String = "",
    val nativeSessionId: String = "",
    val resumeCommand: String = "",
    val nativeHistoryNote: String = "",
    val cwd: String,
    val permission: String,
    val source: String,
    val prompt: String,
    val state: String,
    val exitCode: Int,
    val elapsedSec: Long,
    val canInput: Boolean,
    val tailPreview: String
) {
    val displayTitle: String get() = label.ifBlank { agentName }
}

internal data class CommanderConfigDto(
    val mode: String = "api", // "api" | "local_cli"
    val apiModel: String = if (BuildConfig.OPEN_SOURCE_MODE) "" else "GPT-6.3 Astra",
    val apiBaseUrl: String = "",
    val apiKeyMasked: String = "",
    val localCliTool: String = "claude",
    val autoFeedback: Boolean = true,
    val syncNativeCliHistory: Boolean = true,
    val badge: String = if (BuildConfig.OPEN_SOURCE_MODE) "未配置 API（可直连本机 CLI）" else "API · GPT-6.3 Astra"
)

internal data class CommanderFeedbackCardDto(
    val id: String,
    val sessionId: String,
    val label: String,
    val state: String, // "wait" | "done" | "error" | "resolved"
    val title: String,
    val detail: String,
    val nativeResumeCmd: String,
    val time: String
)

internal data class CommanderMessageDto(
    val id: String,
    val role: String,
    val text: String,
    val source: String,
    val time: String,
    val feedbackCards: List<CommanderFeedbackCardDto>
)

internal data class CommanderStateDto(
    val config: CommanderConfigDto,
    val messages: List<CommanderMessageDto>,
    val sessions: List<LiveAgentSessionSummary>
)

internal data class PcChatBinding(
    val pcId: String = "",
    val selectedPcIds: Set<String> = emptySet(),
    val cwd: String = "",
    val agentId: String = "auto",           // "auto" (Chat AI orchestrator) or "claude" | "codex" | ...
    val directDispatch: Boolean = false,    // true = Qoder-style direct stream to selected PC agent
    val permissionMode: String = "free",    // "free" | "smart" | "strict"
    val agentPermission: String = "full"    // "full" | "workspace" | "readonly"
) {
    fun mountedIds(paired: List<Computer>): List<String> {
        val valid = paired.map { it.id }.toSet()
        val chosen = selectedPcIds.filter { it in valid }
        if (chosen.isNotEmpty()) return chosen
        val single = pcId.takeIf { it in valid } ?: paired.firstOrNull()?.id
        return listOfNotNull(single)
    }
}

internal enum class PcApprovalDecision { ALLOW_ONCE, ALLOW_CONVERSATION, DENY }

internal data class PendingPcApproval(
    val id: String,
    val conversationKey: String,
    val pcName: String,
    val title: String,
    val detail: String,
    val cwd: String,
    internal val deferred: CompletableDeferred<PcApprovalDecision>
)

internal data class LivePcTaskStatus(
    val id: String,
    val pcId: String,
    val pcName: String,
    val label: String,
    val cwd: String,
    val startedAt: Long,
    val logTail: String = "",
    val running: Boolean = true,
    val liveSessionId: String = "",
    internal val cancelAction: () -> Unit = {}
)

/**
 * App-wide persistent E2EE connection pool and direct PC control bridge.
 * Survives screen navigation, Back presses, and tab switches — never drops until the user explicitly disconnects.
 */
internal object PcDirectBridge {
    private class PooledSession(
        val pc: Computer,
        val session: AndroidTunnelSession,
        val endpoint: String,
        val routeKind: String
    ) {
        val alive: Boolean get() = session.connected
        fun close() { runCatching { session.close() } }
    }

    private val poolLock = Any()
    private val pool = LinkedHashMap<String, PooledSession>()
    private val workspaceCache = ConcurrentHashMap<String, PcWorkspaceInfo>()
    private val conversationBindings = ConcurrentHashMap<String, PcChatBinding>()
    private val conversationAutoAllowed = ConcurrentHashMap<String, Boolean>()

    private val _connectedPcIds = MutableStateFlow<Set<String>>(emptySet())
    val connectedPcIds: StateFlow<Set<String>> = _connectedPcIds.asStateFlow()

    private val _routeByPcId = MutableStateFlow<Map<String, String>>(emptyMap())
    val routeByPcId: StateFlow<Map<String, String>> = _routeByPcId.asStateFlow()

    private val _latencyMsByPcId = MutableStateFlow<Map<String, Int>>(emptyMap())
    val latencyMsByPcId: StateFlow<Map<String, Int>> = _latencyMsByPcId.asStateFlow()

    private val _workspaces = MutableStateFlow<Map<String, PcWorkspaceInfo>>(emptyMap())
    val workspaces: StateFlow<Map<String, PcWorkspaceInfo>> = _workspaces.asStateFlow()

    private val _bindingVersion = MutableStateFlow(0)
    val bindingVersion: StateFlow<Int> = _bindingVersion.asStateFlow()

    private val _pendingApproval = MutableStateFlow<PendingPcApproval?>(null)
    val pendingApproval: StateFlow<PendingPcApproval?> = _pendingApproval.asStateFlow()

    private val _liveTask = MutableStateFlow<LivePcTaskStatus?>(null)
    val liveTask: StateFlow<LivePcTaskStatus?> = _liveTask.asStateFlow()

    private val _keepAliveEnabled = MutableStateFlow(true)
    val keepAliveEnabled: StateFlow<Boolean> = _keepAliveEnabled.asStateFlow()

    private val _savedComputers = MutableStateFlow<List<Computer>>(emptyList())
    val savedComputers: StateFlow<List<Computer>> = _savedComputers.asStateFlow()

    private val _liveAgentSessions = MutableStateFlow<Map<String, List<LiveAgentSessionSummary>>>(emptyMap())
    val liveAgentSessions: StateFlow<Map<String, List<LiveAgentSessionSummary>>> = _liveAgentSessions.asStateFlow()

    private val directRoute = DirectRoute(resolve = { desktopAddresses(InetAddress.getAllByName(it).toList()) })

    fun isKeepAliveEnabled(context: Context): Boolean {
        val v = context.applicationContext
            .getSharedPreferences("pc_direct_prefs", Context.MODE_PRIVATE)
            .getBoolean("keep_alive", true)
        _keepAliveEnabled.value = v
        return v
    }

    fun setKeepAliveEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences("pc_direct_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("keep_alive", enabled).apply()
        _keepAliveEnabled.value = enabled
        PcKeepAliveService.sync(context)
    }

    fun saveNativeEndpoint(context: Context, pcId: String, nativeId: String, password: String) {
        if (pcId.isBlank()) return
        val cleanId = nativeId.filter(Char::isDigit)
        if (cleanId.length !in 6..10) return
        val prefs = context.applicationContext.getSharedPreferences("pc_native_endpoints", Context.MODE_PRIVATE)
        val edit = prefs.edit().putString("id_$pcId", cleanId)
        if (password.isNotBlank()) edit.putString("pw_$pcId", password)
        edit.apply()
    }

    fun saveMeshIp(context: Context, pcId: String, meshIp: String) {
        if (pcId.isBlank()) return
        val clean = meshIp.trim()
        if (!RelayPoolStore.isCgnatMeshIpv4(clean)) return
        context.applicationContext
            .getSharedPreferences("pc_native_endpoints", Context.MODE_PRIVATE)
            .edit().putString("mesh_$pcId", clean).apply()
    }

    fun cachedMeshIp(context: Context, pcId: String, pc: Computer? = null): String {
        val wsMesh = workspaceCache[pcId]?.meshIp?.trim().orEmpty()
        if (RelayPoolStore.isCgnatMeshIpv4(wsMesh)) return wsMesh
        val saved = context.applicationContext
            .getSharedPreferences("pc_native_endpoints", Context.MODE_PRIVATE)
            .getString("mesh_$pcId", "").orEmpty().trim()
        if (RelayPoolStore.isCgnatMeshIpv4(saved)) return saved
        if (pc != null) {
            if (RelayPoolStore.isCgnatMeshIpv4(pc.altHost)) return pc.altHost.trim()
            if (RelayPoolStore.isCgnatMeshIpv4(pc.host)) return pc.host.trim()
        }
        return ""
    }

    fun cachedNativeEndpoint(context: Context, pcId: String): Pair<String, String> {
        val ws = workspaceCache[pcId]
        if (ws != null && ws.nativeP2pId.length in 6..10) {
            return ws.nativeP2pId to ws.nativeP2pPassword
        }
        val prefs = context.applicationContext.getSharedPreferences("pc_native_endpoints", Context.MODE_PRIVATE)
        val id = prefs.getString("id_$pcId", "").orEmpty()
        val pw = prefs.getString("pw_$pcId", "").orEmpty()
        return id to pw
    }

    fun refreshSavedComputers(context: Context): List<Computer> {
        val list = loadAllComputers(context)
        _savedComputers.value = list
        return list
    }

    fun upsertBookmark(context: Context, pc: Computer): List<Computer> {
        val app = context.applicationContext
        val current = loadAllComputers(app).toMutableList()
        val existingIdx = current.indexOfFirst {
            it.id == pc.id || (pc.fingerprint.isNotBlank() && it.fingerprint == pc.fingerprint && it.mode == pc.mode)
        }
        val toSave = if (existingIdx >= 0) {
            val prev = current[existingIdx]
            pc.copy(
                id = prev.id,
                name = pc.name.ifBlank { prev.name },
                lastConnected = System.currentTimeMillis()
            )
        } else {
            pc.copy(lastConnected = System.currentTimeMillis())
        }
        if (existingIdx >= 0) current[existingIdx] = toSave else current.add(0, toSave)
        val arr = JSONArray()
        current.take(100).forEach { arr.put(it.bookmark()) }
        app.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            .edit().putString("contacts", arr.toString()).apply()
        _savedComputers.value = current.sortedByDescending { it.lastConnected }
        _bindingVersion.value++
        return _savedComputers.value
    }

    fun toggleMountedPc(conversationKey: String?, pcId: String, paired: List<Computer>) {
        updateBinding(conversationKey) { cur ->
            val currentMounted = cur.mountedIds(paired).toMutableSet()
            if (pcId in currentMounted) {
                if (currentMounted.size > 1) currentMounted.remove(pcId)
            } else {
                currentMounted.add(pcId)
            }
            val primary = if (pcId in currentMounted) pcId else currentMounted.firstOrNull().orEmpty()
            cur.copy(pcId = primary, selectedPcIds = currentMounted, cwd = if (cur.pcId == primary) cur.cwd else "")
        }
    }

    suspend fun preWarmAllAsync(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val paired = loadPairedComputers(app)
        refreshSavedComputers(app)
        if (paired.isEmpty()) return@withContext
        // Parallel pre-warm so 1 offline PC NEVER blocks another nearby/online PC!
        coroutineScope {
            paired.take(4).map { pc ->
                async {
                    if (!isConnected(pc.id)) {
                        runCatching { ensureConnectedAndFetchWorkspace(app, pc) }
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun reconnectAllAsync(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val paired = loadPairedComputers(app)
        if (paired.isEmpty()) return@withContext
        disconnectAll()
        // Parallel reconnect after Wi-Fi/5G switch so all online PCs recover simultaneously!
        coroutineScope {
            paired.take(4).map { pc ->
                async { runCatching { ensureConnectedAndFetchWorkspace(app, pc) } }
            }.awaitAll()
        }
    }

    /** Measures true steady-state end-to-end RTT (ms) to a paired PC (connects/warms up first if cold, then times a live RPC). */
    suspend fun measurePcLatencyMs(context: Context, pc: Computer): Int = withContext(Dispatchers.IO) {
        if (!isConnected(pc.id)) {
            val warmed = runCatching { ensureConnectedAndFetchWorkspace(context, pc); true }.getOrDefault(false)
            if (!warmed) {
                _latencyMsByPcId.value = _latencyMsByPcId.value - pc.id
                return@withContext -1
            }
        }
        val t0 = System.nanoTime()
        val ok = runCatching { ensureConnectedAndFetchWorkspace(context, pc); true }.getOrDefault(false)
        val ms = if (ok) ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1) else -1
        _latencyMsByPcId.value = _latencyMsByPcId.value.toMutableMap().apply {
            if (ms > 0) put(pc.id, ms) else remove(pc.id)
        }
        ms
    }

    suspend fun connectUnattendedByCode(
        context: Context,
        targetRaw: String,
        password: String,
        relayUrl: String = "https://relay.example.com/pangdu-relay",
        lanHintHost: String = "",
        lanHintPort: Int = 21120,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Computer = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val existing = loadAllComputers(app)
        val digits = targetRaw.filter { it.isDigit() }
        val prior = existing.firstOrNull {
            (digits.length == 9 && DeviceCode.of(it) == digits) ||
                it.host.equals(targetRaw.substringBefore(':').trim(), true)
        }
        val pcId = prior?.id ?: UUID.randomUUID().toString()
        val proof = proofOverride ?: PairingKey.get(pcId, enroll = true)
        val (connected, bookmark) = TunnelClient.connectUnattended(
            targetRaw = targetRaw,
            passwordRaw = password,
            relayUrl = relayUrl,
            proof = proof,
            pcIdForBookmark = pcId,
            lanHintHost = lanHintHost,
            lanHintPort = lanHintPort,
            allowLoopbackRelay = allowLoopbackRelay
        )
        upsertBookmark(app, bookmark)
        val pooled = PooledSession(bookmark, connected.session, connected.endpoint, connected.routeKind)
        synchronized(poolLock) {
            pool[bookmark.id]?.close()
            pool[bookmark.id] = pooled
        }
        publishPoolState()
        runCatching { ensureConnectedAndFetchWorkspace(app, bookmark, proofOverride = proof, allowLoopbackRelay = allowLoopbackRelay) }
        runCatching { PcKeepAliveService.sync(app) }
        bookmark
    }

    private fun publishPoolState() {
        val ids: Set<String>
        val routes: Map<String, String>
        synchronized(poolLock) {
            pool.entries.removeAll { !it.value.alive }
            ids = pool.keys.toSet()
            routes = pool.mapValues { it.value.routeKind }
        }
        _connectedPcIds.value = ids
        _routeByPcId.value = routes
    }

    fun loadPairedComputers(context: Context): List<Computer> = runCatching {
        val raw = context.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            .getString("contacts", "[]") ?: "[]"
        val arr = JSONArray(raw)
        List(arr.length().coerceAtMost(100)) { Computer.restore(arr.getJSONObject(it)) }
            .filter { it.isTunnel && it.fingerprint.isNotBlank() && it.pairedPhone.isNotBlank() }
            .sortedByDescending { it.lastConnected }
    }.getOrDefault(emptyList())

    fun loadAllComputers(context: Context): List<Computer> = runCatching {
        val raw = context.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            .getString("contacts", "[]") ?: "[]"
        val arr = JSONArray(raw)
        List(arr.length().coerceAtMost(100)) { Computer.restore(arr.getJSONObject(it)) }
            .sortedByDescending { it.lastConnected }
    }.getOrDefault(emptyList())

    /** Silently refreshes a saved PC's cached LAN IP & native 60FPS ID whenever UDP LAN beacon hears it on a new Wi-Fi/Hotspot. */
    fun updateHostFromLanDiscovery(context: Context, fingerprint: String, newHost: String, newPort: Int, nativeId: String = "") {
        val fp = fingerprint.trim()
        val host = newHost.trim()
        if (fp.isEmpty() || host.isEmpty()) return
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences("pc_bookmarks", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("contacts", "[]") ?: "[]")
            var changed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("fingerprint").equals(fp, ignoreCase = true)) {
                    val pcId = obj.optString("id")
                    if (nativeId.filter(Char::isDigit).length in 6..10 && pcId.isNotBlank()) {
                        saveNativeEndpoint(context, pcId, nativeId, "")
                    }
                    if (obj.optString("host") != host || (newPort in 1..65535 && obj.optInt("port", 21120) != newPort)) {
                        obj.put("host", host)
                        if (newPort in 1..65535) obj.put("port", newPort)
                        changed = true
                    }
                }
            }
            if (changed) {
                prefs.edit().putString("contacts", arr.toString()).apply()
                refreshSavedComputers(context)
            }
        }
    }

    fun defaultPc(context: Context, pcIdOrName: String? = null): Computer? {
        val paired = loadPairedComputers(context)
        if (!pcIdOrName.isNullOrBlank()) {
            val q = pcIdOrName.trim()
            paired.firstOrNull { it.id == q }?.let { return it }
            paired.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it }
            paired.firstOrNull { it.name.contains(q, ignoreCase = true) }?.let { return it }
        }
        val connectedId = _connectedPcIds.value.firstOrNull()
        if (connectedId != null) paired.firstOrNull { it.id == connectedId }?.let { return it }
        return paired.firstOrNull()
    }

    fun bindingFor(conversationKey: String?, fallbackPcId: String = ""): PcChatBinding {
        val key = conversationKey.orEmpty().ifBlank { "_default_" }
        return conversationBindings[key] ?: conversationBindings["_default_"]?.copy(
            pcId = conversationBindings["_default_"]?.pcId?.ifBlank { fallbackPcId } ?: fallbackPcId
        ) ?: PcChatBinding(pcId = fallbackPcId)
    }

    fun updateBinding(conversationKey: String?, transform: (PcChatBinding) -> PcChatBinding) {
        val key = conversationKey.orEmpty().ifBlank { "_default_" }
        val next = transform(bindingFor(key))
        conversationBindings[key] = next
        conversationBindings["_default_"] = next.copy(directDispatch = false)
        _bindingVersion.value++
    }

    fun setBinding(conversationKey: String?, binding: PcChatBinding) {
        val key = conversationKey.orEmpty().ifBlank { "_default_" }
        conversationBindings[key] = binding
        conversationBindings["_default_"] = binding.copy(directDispatch = false)
        _bindingVersion.value++
    }

    fun isConnected(pcId: String): Boolean {
        synchronized(poolLock) {
            val s = pool[pcId]
            if (s != null && s.alive) return true
            if (s != null) pool.remove(pcId)
        }
        publishPoolState()
        return false
    }

    fun routeKindFor(pcId: String): String? = _routeByPcId.value[pcId]

    fun disconnect(pcId: String) {
        val removed = synchronized(poolLock) { pool.remove(pcId) }
        removed?.close()
        if (_liveTask.value?.pcId == pcId) {
            _liveTask.value?.cancelAction?.invoke()
            _liveTask.value = null
        }
        publishPoolState()
    }

    fun disconnectAll() {
        val all = synchronized(poolLock) {
            val copy = pool.values.toList()
            pool.clear()
            copy
        }
        all.forEach { it.close() }
        _liveTask.value?.cancelAction?.invoke()
        _liveTask.value = null
        publishPoolState()
    }

    fun stopLiveTask() {
        val task = _liveTask.value ?: return
        runCatching { task.cancelAction() }
        _liveTask.value = task.copy(running = false, label = "已停止 · ${task.label}")
    }

    fun resolveApproval(id: String, decision: PcApprovalDecision) {
        val cur = _pendingApproval.value ?: return
        if (cur.id != id) return
        if (decision == PcApprovalDecision.ALLOW_CONVERSATION) {
            conversationAutoAllowed[cur.conversationKey] = true
        }
        _pendingApproval.value = null
        cur.deferred.complete(decision)
    }

    private val riskyCommandRegex = Regex(
        """(?i)(\bdel\b|\brm\b|\brmdir\b|\brd\b|\bremove-item\b|\bstop-process\b|\btaskkill\b|\bgit\s+push\s+--force|\bgit\s+reset\s+--hard|\breg\s+delete|\bshutdown\b|\brestart-computer\b)"""
    )

    suspend fun requestApprovalIfNeeded(
        conversationKey: String,
        pcName: String,
        title: String,
        detail: String,
        cwd: String,
        isMutating: Boolean,
        isRisky: Boolean
    ): Boolean {
        val binding = bindingFor(conversationKey)
        val mode = binding.permissionMode
        if (mode == "free") return true
        if (conversationAutoAllowed[conversationKey] == true) return true
        if (mode == "smart" && !isRisky) return true
        if (mode == "strict" && !isMutating) return true

        val deferred = CompletableDeferred<PcApprovalDecision>()
        val req = PendingPcApproval(
            id = UUID.randomUUID().toString(),
            conversationKey = conversationKey,
            pcName = pcName,
            title = title,
            detail = detail.take(260),
            cwd = cwd,
            deferred = deferred
        )
        _pendingApproval.value = req
        return try {
            when (deferred.await()) {
                PcApprovalDecision.ALLOW_ONCE, PcApprovalDecision.ALLOW_CONVERSATION -> true
                PcApprovalDecision.DENY -> false
            }
        } catch (e: CancellationException) {
            if (_pendingApproval.value?.id == req.id) _pendingApproval.value = null
            throw e
        }
    }

    private fun acquireSessionBlocking(
        pc: Computer,
        proofProvider: () -> PhoneProof,
        allowLoopbackRelay: Boolean = false
    ): PooledSession {
        synchronized(poolLock) {
            val existing = pool[pc.id]
            if (existing != null && existing.alive && existing.pc.sameSessionOwner(pc)) {
                return existing
            }
            if (existing != null) {
                existing.close()
                pool.remove(pc.id)
            }
        }
        val proof = proofProvider()
        val connected = TunnelClient.connect(
            pc = pc,
            route = directRoute,
            proof = proof,
            allowLoopbackRelay = allowLoopbackRelay
        )
        try {
            // Verify paired phone identity once on this persistent E2EE tunnel
            connected.session.openStream("verify-phone").use { verifyStream ->
                proof.exchange(
                    input = verifyStream.inputStream,
                    write = { msg ->
                        verifyStream.outputStream.write(msg.toByteArray(Charsets.UTF_8))
                        verifyStream.outputStream.flush()
                    },
                    pc = pc,
                    code = ""
                )
            }
        } catch (e: Exception) {
            runCatching { connected.session.close() }
            throw e
        }
        val pooled = PooledSession(pc, connected.session, connected.endpoint, connected.routeKind)
        synchronized(poolLock) {
            pool[pc.id]?.close()
            pool[pc.id] = pooled
        }
        publishPoolState()
        return pooled
    }

    private fun openVerifiedStream(
        pc: Computer,
        channel: String,
        cols: Int = 80,
        rows: Int = 24,
        proofProvider: () -> PhoneProof,
        allowLoopbackRelay: Boolean = false
    ): Pair<PooledSession, AndroidTunnelStream> {
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                val pooled = acquireSessionBlocking(pc, proofProvider, allowLoopbackRelay)
                val stream = pooled.session.openStream(channel, cols, rows)
                return pooled to stream
            } catch (e: Exception) {
                lastError = e
                synchronized(poolLock) { pool.remove(pc.id)?.close() }
                publishPoolState()
                if (attempt == 1) throw e
            }
        }
        throw lastError ?: IOException("无法连接电脑")
    }

    private fun readLineUtf8(stream: AndroidTunnelStream): String {
        val reader = BufferedReader(InputStreamReader(stream.inputStream, Charsets.UTF_8))
        return reader.readLine().orEmpty()
    }

    private fun writeLineUtf8(stream: AndroidTunnelStream, json: JSONObject) {
        val bytes = (json.toString() + "\n").toByteArray(Charsets.UTF_8)
        stream.outputStream.write(bytes)
        stream.outputStream.flush()
    }

    suspend fun ensureConnectedAndFetchWorkspace(
        context: Context,
        pc: Computer,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): PcWorkspaceInfo = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val t0 = System.nanoTime()
        val (pooled, stream) = openVerifiedStream(pc, "workspace", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        val raw = stream.use { readLineUtf8(it) }
        val rttMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
        _latencyMsByPcId.value = _latencyMsByPcId.value.toMutableMap().apply { put(pc.id, rttMs) }
        val obj = JSONObject(raw.ifBlank { "{}" })
        if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("message").ifBlank { "获取电脑工作区信息失败" })

        val drives = mutableListOf<PcDriveInfo>()
        obj.optJSONArray("drives")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                drives.add(PcDriveInfo(d.optString("name"), d.optString("label"), d.optDouble("freeGb", 0.0)))
            }
        }
        val workspaces = mutableListOf<String>()
        obj.optJSONArray("workspaces")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optString(i).trim()
                if (p.isNotEmpty()) workspaces.add(p)
            }
        }
        val agents = mutableListOf<PcAgentInfo>()
        obj.optJSONArray("agents")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                agents.add(
                    PcAgentInfo(
                        id = a.optString("id"),
                        name = a.optString("name"),
                        path = a.optString("path"),
                        kind = a.optString("kind"),
                        installed = a.optBoolean("installed"),
                        supportsPermissions = a.optBoolean("supportsPermissions"),
                        version = a.optString("version")
                    )
                )
            }
        }
        val nativeId = obj.optString("nativeP2pId").filter(Char::isDigit)
        val nativePw = obj.optString("nativeP2pPassword")
        val lanIpVal = obj.optString("lanIp").trim()
        val meshIpVal = obj.optString("meshIp").trim()
        if (nativeId.length in 6..10) saveNativeEndpoint(context, pc.id, nativeId, nativePw)
        if (RelayPoolStore.isCgnatMeshIpv4(meshIpVal)) saveMeshIp(context, pc.id, meshIpVal)
        RelayPoolStore.mergeFromDesktop(context, obj.optJSONObject("relayPool"))
        val info = PcWorkspaceInfo(
            pcId = pc.id,
            host = obj.optString("host").ifBlank { pc.name },
            user = obj.optString("user"),
            homeDir = obj.optString("homeDir"),
            desktopDir = obj.optString("desktopDir"),
            routeKind = pooled.routeKind,
            aiEnabled = obj.optBoolean("aiEnabled", true),
            remoteDesktopAutoAccept = obj.optBoolean("remoteDesktopAutoAccept", true),
            aiPermissionMode = obj.optString("aiPermissionMode", "free"),
            agentPermissionMode = obj.optString("agentPermissionMode", "full"),
            nativeP2pId = nativeId,
            nativeP2pPassword = nativePw,
            lanIp = lanIpVal,
            meshIp = meshIpVal,
            nativeIdServer = obj.optString("nativeIdServer"),
            nativeRelayServer = obj.optString("nativeRelayServer"),
            nativePublicKey = obj.optString("nativePublicKey"),
            drives = drives,
            workspaces = workspaces,
            agents = agents
        )
        workspaceCache[pc.id] = info
        _workspaces.value = workspaceCache.toMap()
        // Auto-fill default CWD if binding doesn't have one yet
        val defaultCwd = workspaces.firstOrNull().orEmpty()
        if (defaultCwd.isNotEmpty()) {
            val cur = conversationBindings["_default_"]
            if (cur == null || cur.pcId.isBlank() || (cur.pcId == pc.id && cur.cwd.isBlank())) {
                conversationBindings["_default_"] = (cur ?: PcChatBinding()).copy(pcId = pc.id, cwd = defaultCwd)
                _bindingVersion.value++
            }
        }
        info
    }

    suspend fun runCommand(
        context: Context,
        pc: Computer,
        command: String,
        cwd: String = "",
        shell: String = "powershell",
        timeoutSec: Int = 45,
        conversationKey: String = "",
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): JSONObject {
        val isRisky = riskyCommandRegex.containsMatchIn(command)
        if (conversationKey.isNotBlank()) {
            val ok = requestApprovalIfNeeded(
                conversationKey = conversationKey,
                pcName = pc.name,
                title = "执行电脑终端命令",
                detail = command,
                cwd = cwd,
                isMutating = true,
                isRisky = isRisky
            )
            if (!ok) return JSONObject().put("ok", false).put("code", "user_denied").put("message", "已拒绝本次电脑终端命令")
        }

        return withContext(Dispatchers.IO) {
            val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
            val (pooled, stream) = openVerifiedStream(pc, "exec", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
            val taskId = UUID.randomUUID().toString().take(8)
            _liveTask.value = LivePcTaskStatus(
                id = taskId,
                pcId = pc.id,
                pcName = pc.name,
                label = "终端 · ${command.replace('\n', ' ').take(42)}",
                cwd = cwd,
                startedAt = System.currentTimeMillis(),
                cancelAction = { runCatching { stream.close() } }
            )
            try {
                stream.use { st ->
                    val req = JSONObject()
                        .put("command", command)
                        .put("cwd", cwd)
                        .put("shell", shell)
                        .put("timeoutSec", timeoutSec.coerceIn(5, 300))
                    writeLineUtf8(st, req)
                    val line = readLineUtf8(st)
                    val res = if (line.isBlank()) JSONObject().put("ok", false).put("message", "命令执行已断开或被停止")
                    else JSONObject(line)
                    res.put("route", pooled.routeKind)
                    res.put("pcName", pc.name)
                    res
                }
            } finally {
                if (_liveTask.value?.id == taskId) _liveTask.value = null
            }
        }
    }

    suspend fun fsRequest(
        context: Context,
        pc: Computer,
        payload: JSONObject,
        conversationKey: String = "",
        isMutating: Boolean = false,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): JSONObject {
        if (conversationKey.isNotBlank() && isMutating) {
            val ok = requestApprovalIfNeeded(
                conversationKey = conversationKey,
                pcName = pc.name,
                title = "修改电脑文件",
                detail = "${payload.optString("action")} ${payload.optString("path")}",
                cwd = payload.optString("path"),
                isMutating = true,
                isRisky = false
            )
            if (!ok) return JSONObject().put("ok", false).put("code", "user_denied").put("message", "已拒绝本次电脑文件修改")
        }
        return withContext(Dispatchers.IO) {
            val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
            val (pooled, stream) = openVerifiedStream(pc, "fs", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
            stream.use { st ->
                writeLineUtf8(st, payload)
                val line = readLineUtf8(st)
                val res = if (line.isBlank()) JSONObject().put("ok", false).put("message", "电脑未返回文件结果")
                else JSONObject(line)
                res.put("route", pooled.routeKind)
                res
            }
        }
    }

    suspend fun listDirectory(
        context: Context,
        pc: Computer,
        path: String = "",
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Triple<String, String, List<PcDirEntry>> {
        val res = fsRequest(
            context, pc,
            JSONObject().put("action", "list_dir").put("path", path).put("maxEntries", 150),
            proofOverride = proofOverride,
            allowLoopbackRelay = allowLoopbackRelay
        )
        if (!res.optBoolean("ok", false)) throw IOException(res.optString("message").ifBlank { "读取目录失败" })
        val entries = mutableListOf<PcDirEntry>()
        res.optJSONArray("entries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                entries.add(
                    PcDirEntry(
                        name = e.optString("name"),
                        path = e.optString("path"),
                        isDir = e.optBoolean("isDir"),
                        size = e.optLong("size"),
                        modified = e.optString("modified")
                    )
                )
            }
        }
        return Triple(res.optString("path"), res.optString("parent"), entries)
    }

    suspend fun uploadFileToDirectory(
        context: Context,
        pc: Computer,
        targetDir: String,
        fileName: String,
        bytes: ByteArray,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): String {
        val cleanName = fileName.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120).ifBlank { "upload.bin" }
        val base = targetDir.trimEnd('\\', '/')
        val fullPath = "$base\\.pangdu-uploads\\$cleanName"
        val res = fsRequest(
            context, pc,
            JSONObject()
                .put("action", "upload_b64")
                .put("path", fullPath)
                .put("dataBase64", Base64.encodeToString(bytes, Base64.NO_WRAP)),
            proofOverride = proofOverride,
            allowLoopbackRelay = allowLoopbackRelay
        )
        if (!res.optBoolean("ok", false)) throw IOException(res.optString("message").ifBlank { "上传到电脑失败" })
        return res.optString("path").ifBlank { fullPath }
    }

    suspend fun dispatchAgentTask(
        context: Context,
        pc: Computer,
        agentId: String,
        prompt: String,
        cwd: String = "",
        permission: String = "full",
        timeoutSec: Int = 480,
        conversationKey: String = "",
        onChunk: (String) -> Unit = {},
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): JSONObject {
        if (conversationKey.isNotBlank()) {
            val ok = requestApprovalIfNeeded(
                conversationKey = conversationKey,
                pcName = pc.name,
                title = "派活给电脑 ${agentId.ifBlank { "AI" }}",
                detail = prompt,
                cwd = cwd,
                isMutating = permission != "readonly",
                isRisky = false
            )
            if (!ok) return JSONObject().put("ok", false).put("code", "user_denied").put("message", "已拒绝本次电脑 AI 派活")
        }

        return withContext(Dispatchers.IO) {
            val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
            val (pooled, stream) = openVerifiedStream(pc, "ai-task", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
            val taskId = UUID.randomUUID().toString().take(8)
            val logAccum = StringBuilder()
            _liveTask.value = LivePcTaskStatus(
                id = taskId,
                pcId = pc.id,
                pcName = pc.name,
                label = "${agentId.ifBlank { "AI" }.uppercase()} 正在执行…",
                cwd = cwd,
                startedAt = System.currentTimeMillis(),
                cancelAction = { runCatching { stream.close() } }
            )
            try {
                stream.use { st ->
                    writeLineUtf8(
                        st,
                        JSONObject()
                            .put("agent", agentId)
                            .put("prompt", prompt)
                            .put("cwd", cwd)
                            .put("permission", permission)
                            .put("timeoutSec", timeoutSec)
                    )
                    val reader = BufferedReader(InputStreamReader(st.inputStream, Charsets.UTF_8))
                    var finalObj: JSONObject? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        when (msg.optString("type")) {
                            "started" -> {
                                val label = "${msg.optString("agentName", agentId)} 运行中"
                                val activeCwd = msg.optString("cwd", cwd)
                                val sid = msg.optString("sessionId", msg.optString("taskId"))
                                _liveTask.value = _liveTask.value?.copy(label = label, cwd = activeCwd, liveSessionId = sid)
                            }
                            "chunk" -> {
                                val text = msg.optString("text")
                                if (text.isNotEmpty()) {
                                    if (logAccum.length > 4000) logAccum.delete(0, logAccum.length - 3000)
                                    logAccum.append(text)
                                    _liveTask.value = _liveTask.value?.copy(logTail = logAccum.toString().takeLast(600))
                                    onChunk(text)
                                }
                            }
                            "done" -> {
                                finalObj = msg
                                break
                            }
                        }
                    }
                    val result = finalObj ?: JSONObject()
                        .put("ok", false)
                        .put("message", "电脑 AI 任务已中断或被停止")
                        .put("output", logAccum.toString())
                    result.put("route", pooled.routeKind)
                    result.put("pcName", pc.name)
                    result
                }
            } finally {
                if (_liveTask.value?.id == taskId) _liveTask.value = null
            }
        }
    }

    suspend fun openMappedShell(
        context: Context,
        pc: Computer,
        agentId: String,
        cwd: String,
        permission: String = "full",
        cols: Int = 96,
        rows: Int = 30,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Pair<String, AndroidTunnelStream> = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (pooled, stream) = openVerifiedStream(
            pc, "shell-launch", cols = cols, rows = rows,
            proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay
        )
        writeLineUtf8(
            stream,
            JSONObject()
                .put("agent", agentId)
                .put("cwd", cwd)
                .put("permission", permission)
        )
        pooled.routeKind to stream
    }

    suspend fun getClipboard(
        context: Context,
        pc: Computer,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "clipboard", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "get"))
            val obj = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("message").ifBlank { "读取电脑剪贴板失败" })
            obj.optString("text")
        }
    }

    suspend fun setClipboard(
        context: Context,
        pc: Computer,
        text: String,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "clipboard", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "set").put("text", text))
            val obj = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("message").ifBlank { "写入电脑剪贴板失败" })
        }
    }

    suspend fun captureScreenshot(
        context: Context,
        pc: Computer,
        monitor: Int = 0,
        maxWidth: Int = 1280,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Pair<JSONObject, ByteArray> = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "screenshot", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("monitor", monitor).put("maxWidth", maxWidth))
            val obj = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("message").ifBlank { "截取电脑屏幕失败" })
            val bytes = Base64.decode(obj.optString("dataBase64"), Base64.DEFAULT)
            obj to bytes
        }
    }

    private fun parseLiveSummary(pc: Computer, o: JSONObject) = LiveAgentSessionSummary(
        id = o.optString("id"),
        pcId = pc.id,
        pcName = pc.name,
        agentId = o.optString("agentId"),
        agentName = o.optString("agentName").ifBlank { o.optString("agentId") },
        label = o.optString("label"),
        nativeSessionId = o.optString("nativeSessionId"),
        resumeCommand = o.optString("resumeCommand"),
        nativeHistoryNote = o.optString("nativeHistoryNote"),
        cwd = o.optString("cwd"),
        permission = o.optString("permission", "full"),
        source = o.optString("source"),
        prompt = o.optString("prompt"),
        state = o.optString("state", "running"),
        exitCode = o.optInt("exitCode", -1),
        elapsedSec = o.optLong("elapsedSec", 0L),
        canInput = o.optBoolean("canInput", false),
        tailPreview = o.optString("tailPreview")
    )

    private fun parseCommanderConfig(o: JSONObject?) = CommanderConfigDto(
        mode = o?.optString("mode", "api")?.ifBlank { "api" } ?: "api",
        apiModel = o?.optString("apiModel", "") ?: "",
        apiBaseUrl = o?.optString("apiBaseUrl", "") ?: "",
        apiKeyMasked = o?.optString("apiKeyMasked").orEmpty(),
        localCliTool = o?.optString("localCliTool", "claude")?.ifBlank { "claude" } ?: "claude",
        autoFeedback = o?.optBoolean("autoFeedback", true) ?: true,
        syncNativeCliHistory = o?.optBoolean("syncNativeCliHistory", true) ?: true,
        badge = o?.optString("badge").orEmpty().ifBlank { "API · GPT-6.3 Astra" }
    )

    private fun parseCommanderMessage(o: JSONObject): CommanderMessageDto {
        val cards = mutableListOf<CommanderFeedbackCardDto>()
        o.optJSONArray("feedbackCards")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                cards.add(
                    CommanderFeedbackCardDto(
                        id = c.optString("id"),
                        sessionId = c.optString("sessionId"),
                        label = c.optString("label"),
                        state = c.optString("state", "done"),
                        title = c.optString("title"),
                        detail = c.optString("detail"),
                        nativeResumeCmd = c.optString("nativeResumeCmd"),
                        time = c.optString("time")
                    )
                )
            }
        }
        return CommanderMessageDto(
            id = o.optString("id"),
            role = o.optString("role", "ai"),
            text = o.optString("text"),
            source = o.optString("source"),
            time = o.optString("time"),
            feedbackCards = cards
        )
    }

    suspend fun fetchCommanderState(
        context: Context,
        pc: Computer,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): CommanderStateDto = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        val obj = stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "commander_state"))
            JSONObject(readLineUtf8(st).ifBlank { "{}" })
        }
        val cfg = parseCommanderConfig(obj.optJSONObject("config"))
        val msgs = mutableListOf<CommanderMessageDto>()
        obj.optJSONArray("messages")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { msgs.add(parseCommanderMessage(it)) }
            }
        }
        val sessArr = obj.optJSONArray("sessions") ?: JSONArray()
        val sessions = List(sessArr.length()) { parseLiveSummary(pc, sessArr.getJSONObject(it)) }
        _liveAgentSessions.value = _liveAgentSessions.value.toMutableMap().apply { put(pc.id, sessions) }
        CommanderStateDto(cfg, msgs, sessions)
    }

    suspend fun updateCommanderConfig(
        context: Context,
        pc: Computer,
        mode: String,
        apiModel: String,
        apiBaseUrl: String,
        apiKey: String?,
        localCliTool: String,
        autoFeedback: Boolean,
        syncNativeCliHistory: Boolean,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): CommanderConfigDto = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            val req = JSONObject()
                .put("action", "commander_config_set")
                .put("mode", mode)
                .put("apiModel", apiModel)
                .put("apiBaseUrl", apiBaseUrl)
                .put("localCliTool", localCliTool)
                .put("autoFeedback", autoFeedback)
                .put("syncNativeCliHistory", syncNativeCliHistory)
            if (apiKey != null && apiKey.isNotBlank()) req.put("apiKey", apiKey)
            writeLineUtf8(st, req)
            val res = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            parseCommanderConfig(res.optJSONObject("config"))
        }
    }

    suspend fun dispatchCommander(
        context: Context,
        pc: Computer,
        text: String,
        cwd: String = "",
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "commander_dispatch").put("text", text).put("cwd", cwd))
            JSONObject(readLineUtf8(st).ifBlank { "{}" }).optBoolean("ok", false)
        }
    }

    suspend fun replyCommanderFeedback(
        context: Context,
        pc: Computer,
        sessionId: String,
        approve: Boolean,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "feedback_reply").put("id", sessionId).put("approve", approve))
            JSONObject(readLineUtf8(st).ifBlank { "{}" }).optBoolean("ok", false)
        }
    }

    suspend fun killAllLiveAgents(
        context: Context,
        pc: Computer,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Int = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "kill_all"))
            JSONObject(readLineUtf8(st).ifBlank { "{}" }).optInt("killed", 0)
        }
    }

    suspend fun listLiveAgents(
        context: Context,
        pc: Computer,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): List<LiveAgentSessionSummary> = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        val list = stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "list"))
            val obj = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            val arr = obj.optJSONArray("sessions") ?: JSONArray()
            List(arr.length()) { parseLiveSummary(pc, arr.getJSONObject(it)) }
        }
        _liveAgentSessions.value = _liveAgentSessions.value.toMutableMap().apply { put(pc.id, list) }
        list
    }

    suspend fun startLiveAgent(
        context: Context,
        pc: Computer,
        agentId: String,
        cwd: String = "",
        permission: String = "full",
        prompt: String = "",
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): LiveAgentSessionSummary = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        val summary = stream.use { st ->
            writeLineUtf8(
                st,
                JSONObject()
                    .put("action", "start")
                    .put("agent", agentId)
                    .put("cwd", cwd)
                    .put("permission", permission)
                    .put("prompt", prompt)
                    .put("stream", false)
            )
            val obj = JSONObject(readLineUtf8(st).ifBlank { "{}" })
            if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("message").ifBlank { "启动实时 Agent 终端失败" })
            parseLiveSummary(pc, obj.getJSONObject("session"))
        }
        runCatching { listLiveAgents(context, pc, proofOverride, allowLoopbackRelay) }
        summary
    }

    suspend fun openLiveAgentAttachStream(
        context: Context,
        pc: Computer,
        sessionId: String,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): AndroidTunnelStream = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        writeLineUtf8(stream, JSONObject().put("action", "attach").put("id", sessionId))
        stream
    }

    suspend fun sendLiveAgentInput(
        context: Context,
        pc: Computer,
        sessionId: String,
        text: String,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "input").put("id", sessionId).put("text", text))
            JSONObject(readLineUtf8(st).ifBlank { "{}" }).optBoolean("ok", false)
        }
    }

    suspend fun killLiveAgent(
        context: Context,
        pc: Computer,
        sessionId: String,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val proofProvider = { proofOverride ?: PairingKey.get(pc.id, enroll = false) }
        val (_, stream) = openVerifiedStream(pc, "agent-live", proofProvider = proofProvider, allowLoopbackRelay = allowLoopbackRelay)
        val ok = stream.use { st ->
            writeLineUtf8(st, JSONObject().put("action", "kill").put("id", sessionId))
            JSONObject(readLineUtf8(st).ifBlank { "{}" }).optBoolean("ok", false)
        }
        runCatching { listLiveAgents(context, pc, proofOverride, allowLoopbackRelay) }
        ok
    }

    /** Context prompt snippet injected into local chat so Pangdu AI knows ALL mounted PCs & paths upfront (1-2 steps!). */
    fun chatSystemContext(context: Context, conversationKey: String?): String {
        val paired = loadPairedComputers(context)
        if (paired.isEmpty()) return ""
        val binding = bindingFor(conversationKey, paired.first().id)
        val mountedIds = binding.mountedIds(paired)
        val mountedPcs = paired.filter { it.id in mountedIds }.ifEmpty { listOf(paired.first()) }
        val permDesc = when (binding.permissionMode) {
            "strict" -> "严格模式（每次写入或运行前会在对话条确认）"
            "smart" -> "智能模式（高危命令会在对话条确认）"
            else -> "自由全权模式（常规命令、读写文件和 AI 派活直接一步执行，无需重复查路径）"
        }
        return buildString {
            append("\n\n【已挂载电脑直连能力（免配置端到端加密通道）】\n")
            append("你已直接连接用户的 Windows 电脑，可直接执行命令、读写文件、截屏、同步剪贴板或给本机 AI Agent 派活。遇到明确指令（如「在桌面新建文件夹」）直接一步用 pc_run_command 完成，不要多余探测！\n")
            append("- 当前权限：").append(permDesc).append("；Agent 权限：").append(binding.agentPermission).append("\n")
            mountedPcs.forEachIndexed { idx, pc ->
                val ws = workspaceCache[pc.id]
                val tag = if (idx == 0) "默认电脑" else "并行电脑 ${idx + 1}"
                append("- $tag：").append(pc.name).append(" (id=").append(pc.id).append(")")
                if (ws != null) {
                    if (ws.desktopDir.isNotBlank()) append(" | 桌面=").append(ws.desktopDir)
                    else if (ws.homeDir.isNotBlank()) append(" | 主目录=").append(ws.homeDir)
                    val dirs = ws.workspaces.take(3).joinToString(", ")
                    if (dirs.isNotBlank()) append(" | 常用目录=").append(dirs)
                    val ags = ws.agents.filter { it.installed }.joinToString("、") { it.id }
                    if (ags.isNotBlank()) append(" | 工具=").append(ags)
                }
                append("\n")
            }
            if (binding.cwd.isNotBlank()) append("- 当前选定工作目录：").append(binding.cwd).append("\n")
            append("- 工具清单：pc_run_command（跑 PowerShell/CMD，多台电脑时可传 pc=\"电脑名\"）；pc_list_dir / pc_read_file / pc_write_file；pc_dispatch_ai（给电脑上 Claude/Codex/Gemini 派活）；pc_screenshot（截电脑屏看当前画面）；pc_clipboard（读写电脑剪贴板）；pc_status（查状态与目录）。严守支付/转账/密码私钥与磁盘格式化的硬拦截。")
        }
    }
}

/**
 * Direct E2EE Chat AI tools for controlling the paired Windows PC terminal, files, and local CLI AI agents.
 */
internal object PcDirectTools {
    val NAMES = setOf(
        "pc_status",
        "pc_run_command",
        "pc_list_dir",
        "pc_read_file",
        "pc_write_file",
        "pc_dispatch_ai",
        "pc_screenshot",
        "pc_clipboard"
    )

    fun handles(name: String): Boolean = name in NAMES

    fun specs(): List<ToolSpec> = listOf(
        ToolSpec(
            "pc_status",
            "连接并查看已配对 Windows 电脑的在线线路、盘符、常用项目目录、所有已安装的 AI Agent（Claude/Codex/Gemini/Qoder/OpenCode等）和当前权限档位。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject().put("pc", JSONObject().put("type", "string").put("description", "可选，电脑 ID，不填则用当前默认电脑")))
                .put("required", JSONArray())
        ),
        ToolSpec(
            "pc_run_command",
            "直接在已配对的 Windows 电脑上执行 PowerShell 或 CMD 终端命令，并实时返回退出码、stdout、stderr 和工作目录。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("command", JSONObject().put("type", "string").put("description", "要执行的 PowerShell 或 CMD 命令"))
                    .put("cwd", JSONObject().put("type", "string").put("description", "可选，Windows 绝对工作目录，不填则使用当前选定项目目录"))
                    .put("shell", JSONObject().put("type", "string").put("enum", JSONArray(listOf("powershell", "cmd"))).put("description", "默认 powershell"))
                    .put("timeout_sec", JSONObject().put("type", "integer").put("description", "超时秒数，默认 45，最大 300"))
                    .put("pc", JSONObject().put("type", "string").put("description", "可选，电脑 ID"))
                )
                .put("required", JSONArray(listOf("command")))
        ),
        ToolSpec(
            "pc_list_dir",
            "列出 Windows 电脑指定目录（或常用项目目录）下的子文件夹与文件。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("path", JSONObject().put("type", "string").put("description", "Windows 目录路径，留空则列出默认项目目录"))
                    .put("pc", JSONObject().put("type", "string"))
                )
                .put("required", JSONArray())
        ),
        ToolSpec(
            "pc_read_file",
            "读取 Windows 电脑上的文本/代码文件（支持按行号区间读取）。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("path", JSONObject().put("type", "string").put("description", "Windows 文件绝对路径"))
                    .put("start_line", JSONObject().put("type", "integer").put("description", "起始行号，默认 1"))
                    .put("end_line", JSONObject().put("type", "integer").put("description", "结束行号，默认读取 250 行"))
                    .put("pc", JSONObject().put("type", "string"))
                )
                .put("required", JSONArray(listOf("path")))
        ),
        ToolSpec(
            "pc_write_file",
            "在 Windows 电脑上写入或追加文本/代码文件（自动创建父目录）。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("path", JSONObject().put("type", "string").put("description", "Windows 文件绝对路径"))
                    .put("content", JSONObject().put("type", "string").put("description", "写入的 UTF-8 文本内容"))
                    .put("append", JSONObject().put("type", "boolean").put("description", "是否追加，默认 false 覆盖写入"))
                    .put("pc", JSONObject().put("type", "string"))
                )
                .put("required", JSONArray(listOf("path", "content")))
        ),
        ToolSpec(
            "pc_dispatch_ai",
            "直接给 Windows 电脑上已安装的本地 AI 编程助手（claude/codex/gemini/qoder/opencode/qwen/kimi/aider/antigravity/cursor）派活，流式监控执行并把完整结果反馈回来。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("agent", JSONObject().put("type", "string").put("description", "Agent ID，例如 claude、codex、gemini、qoder、opencode；留空自动选已装的第一个"))
                    .put("prompt", JSONObject().put("type", "string").put("description", "要派给电脑 AI 执行的清晰任务指令"))
                    .put("cwd", JSONObject().put("type", "string").put("description", "可选，项目绝对目录，留空使用当前绑定目录"))
                    .put("permission", JSONObject().put("type", "string").put("enum", JSONArray(listOf("full", "workspace", "readonly"))).put("description", "Agent 权限档位，默认沿用当前设置（通常 full）"))
                    .put("pc", JSONObject().put("type", "string"))
                )
                .put("required", JSONArray(listOf("prompt")))
        ),
        ToolSpec(
            "pc_screenshot",
            "截取已连接 Windows 电脑的实时桌面画面（含真实鼠标光标），保存到本地缓存并返回分辨率与文件信息。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("monitor", JSONObject().put("type", "integer").put("description", "显示器编号，默认 0（主屏）"))
                    .put("pc", JSONObject().put("type", "string").put("description", "可选，电脑名或 ID"))
                )
                .put("required", JSONArray())
        ),
        ToolSpec(
            "pc_clipboard",
            "读取或写入已连接 Windows 电脑的系统剪贴板文本。",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(listOf("get", "set"))).put("description", "get 读取剪贴板，set 写入剪贴板"))
                    .put("text", JSONObject().put("type", "string").put("description", "当 action=set 时要写入电脑剪贴板的文本"))
                    .put("pc", JSONObject().put("type", "string").put("description", "可选，电脑名或 ID"))
                )
                .put("required", JSONArray(listOf("action")))
        )
    )

    suspend fun executeSuspend(
        context: Context,
        call: ToolCall,
        conversationKey: String,
        local: Boolean,
        proofOverride: PhoneProof? = null,
        allowLoopbackRelay: Boolean = false
    ): String {
        if (!local || !PcChatTools.localConversation(conversationKey)) {
            return JSONObject().put("ok", false).put("message", "仅限本人手机上的本地对话直接操控电脑").toString()
        }
        val args = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val binding = PcDirectBridge.bindingFor(conversationKey)
        val requestedPcId = args.optString("pc").ifBlank { binding.pcId }
        val pc = PcDirectBridge.defaultPc(context, requestedPcId)
            ?: return JSONObject().put("ok", false).put("code", "no_paired_pc")
                .put("message", "当前没有已配对的免配置电脑。请先在底部「设备」扫电脑端二维码完成配对。").toString()

        val defaultCwd = args.optString("cwd").ifBlank { binding.cwd }
        return try {
            when (call.name) {
                "pc_status" -> {
                    val ws = PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc, proofOverride, allowLoopbackRelay)
                    val allPaired = PcDirectBridge.loadPairedComputers(context)
                    JSONObject()
                        .put("ok", true)
                        .put("activePc", JSONObject().put("id", pc.id).put("name", pc.name).put("host", ws.host).put("route", ws.routeKind))
                        .put("pairedComputers", JSONArray(allPaired.map { JSONObject().put("id", it.id).put("name", it.name) }))
                        .put("aiEnabled", ws.aiEnabled)
                        .put("remoteDesktopAutoAccept", ws.remoteDesktopAutoAccept)
                        .put("permissionMode", binding.permissionMode)
                        .put("agentPermission", binding.agentPermission)
                        .put("currentCwd", binding.cwd.ifBlank { ws.workspaces.firstOrNull().orEmpty() })
                        .put("workspaces", JSONArray(ws.workspaces))
                        .put("drives", JSONArray(ws.drives.map { JSONObject().put("name", it.name).put("label", it.label).put("freeGb", it.freeGb) }))
                        .put("agents", JSONArray(ws.agents.filter { it.installed }.map {
                            JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind).put("path", it.path)
                        }))
                        .put("message", "已连接 ${pc.name}（${ws.routeKind}），检测到 ${ws.agents.count { it.installed && it.kind == "agent" }} 款 AI Agent")
                        .toString()
                }
                "pc_run_command" -> {
                    val cmd = args.optString("command").trim()
                    if (cmd.isEmpty()) return JSONObject().put("ok", false).put("message", "command 不能为空").toString()
                    val shell = args.optString("shell", "powershell")
                    val timeout = args.optInt("timeout_sec", 45)
                    val res = PcDirectBridge.runCommand(
                        context, pc, cmd, defaultCwd, shell, timeout,
                        conversationKey = conversationKey,
                        proofOverride = proofOverride,
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    val ok = res.optBoolean("ok", false)
                    val summary = if (ok) "退出码 0（${res.optLong("durationMs")}ms）"
                    else res.optString("message").ifBlank { "退出码 ${res.optInt("exitCode", -1)}" }
                    res.put("message", summary).toString()
                }
                "pc_list_dir" -> {
                    val path = args.optString("path").ifBlank { defaultCwd }
                    val res = PcDirectBridge.fsRequest(
                        context, pc,
                        JSONObject().put("action", "list_dir").put("path", path).put("maxEntries", 120),
                        conversationKey = conversationKey,
                        isMutating = false,
                        proofOverride = proofOverride,
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    val count = res.optJSONArray("entries")?.length() ?: 0
                    res.put("message", if (res.optBoolean("ok")) "目录 ${res.optString("path")} 共 $count 项" else res.optString("message"))
                        .toString()
                }
                "pc_read_file" -> {
                    val path = args.optString("path").trim()
                    if (path.isEmpty()) return JSONObject().put("ok", false).put("message", "path 不能为空").toString()
                    val payload = JSONObject().put("action", "read_file").put("path", path)
                    if (args.has("start_line")) payload.put("startLine", args.optInt("start_line", 1))
                    if (args.has("end_line")) payload.put("endLine", args.optInt("end_line", 250))
                    val res = PcDirectBridge.fsRequest(
                        context, pc, payload,
                        conversationKey = conversationKey,
                        isMutating = false,
                        proofOverride = proofOverride,
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    res.put("message", if (res.optBoolean("ok")) "已读取 ${res.optString("path")}" else res.optString("message"))
                        .toString()
                }
                "pc_write_file" -> {
                    val path = args.optString("path").trim()
                    val content = args.optString("content")
                    if (path.isEmpty()) return JSONObject().put("ok", false).put("message", "path 不能为空").toString()
                    val res = PcDirectBridge.fsRequest(
                        context, pc,
                        JSONObject()
                            .put("action", "write_file")
                            .put("path", path)
                            .put("content", content)
                            .put("append", args.optBoolean("append", false)),
                        conversationKey = conversationKey,
                        isMutating = true,
                        proofOverride = proofOverride,
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    res.put("message", if (res.optBoolean("ok")) "已写入 ${res.optString("path")}（${res.optInt("bytes")} B）" else res.optString("message"))
                        .toString()
                }
                "pc_dispatch_ai" -> {
                    val agent = args.optString("agent").ifBlank { if (binding.agentId == "auto") "" else binding.agentId }
                    val prompt = args.optString("prompt").trim()
                    if (prompt.isEmpty()) return JSONObject().put("ok", false).put("message", "prompt 不能为空").toString()
                    val perm = args.optString("permission").ifBlank { binding.agentPermission }
                    val res = PcDirectBridge.dispatchAgentTask(
                        context, pc, agent, prompt, defaultCwd, perm,
                        conversationKey = conversationKey,
                        proofOverride = proofOverride,
                        allowLoopbackRelay = allowLoopbackRelay
                    )
                    val ok = res.optBoolean("ok", false)
                    val agentName = res.optString("agentName", agent.ifBlank { "AI" })
                    res.put(
                        "message",
                        if (ok) "$agentName 已完成任务（${res.optLong("durationMs") / 1000}s）"
                        else res.optString("message").ifBlank { "$agentName 未完成（退出码 ${res.optInt("exitCode", -1)}）" }
                    ).toString()
                }
                "pc_screenshot" -> {
                    val mon = args.optInt("monitor", 0)
                    val (meta, jpeg) = PcDirectBridge.captureScreenshot(
                        context, pc, monitor = mon, maxWidth = 1280,
                        proofOverride = proofOverride, allowLoopbackRelay = allowLoopbackRelay
                    )
                    val outDir = java.io.File(context.cacheDir, "pc_shots").apply { mkdirs() }
                    val shotFile = java.io.File(outDir, "shot_${System.currentTimeMillis()}.jpg")
                    shotFile.writeBytes(jpeg)
                    JSONObject()
                        .put("ok", true)
                        .put("pcName", pc.name)
                        .put("monitor", meta.optInt("monitor", mon))
                        .put("width", meta.optInt("width"))
                        .put("height", meta.optInt("height"))
                        .put("bytes", jpeg.size)
                        .put("localPath", shotFile.absolutePath)
                        .put("message", "已截取 ${pc.name} 显示器 ${meta.optInt("monitor", mon) + 1}（${meta.optInt("width")}x${meta.optInt("height")}，${jpeg.size / 1024}KB）")
                        .toString()
                }
                "pc_clipboard" -> {
                    val action = args.optString("action", "get").lowercase()
                    if (action == "set") {
                        val txt = args.optString("text")
                        PcDirectBridge.setClipboard(context, pc, txt, proofOverride = proofOverride, allowLoopbackRelay = allowLoopbackRelay)
                        JSONObject().put("ok", true).put("pcName", pc.name).put("action", "set")
                            .put("message", "已写入 ${pc.name} 剪贴板（${txt.length} 字）").toString()
                    } else {
                        val txt = PcDirectBridge.getClipboard(context, pc, proofOverride = proofOverride, allowLoopbackRelay = allowLoopbackRelay)
                        JSONObject().put("ok", true).put("pcName", pc.name).put("action", "get").put("text", txt)
                            .put("message", if (txt.isEmpty()) "${pc.name} 剪贴板当前为空" else "已读取 ${pc.name} 剪贴板（${txt.length} 字）").toString()
                    }
                }
                else -> JSONObject().put("ok", false).put("message", "未知电脑工具：${call.name}").toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("message", e.message ?: "连接电脑失败").toString()
        }
    }
}
