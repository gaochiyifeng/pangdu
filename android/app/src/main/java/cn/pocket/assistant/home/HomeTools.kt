package cn.pocket.assistant.home

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.BackgroundWorkRegistry
import androidx.work.WorkManager
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class HomeUiState(
    val url: String = "",
    val hasToken: Boolean = false,
    val ready: Boolean = false,
    val entities: List<HomeEntity> = emptyList(),
    val allowedEntities: Set<String> = emptySet(),
    val services: Set<String> = emptySet(),
    val irProfile: IrProfile? = null,
    val allowedIr: Set<String> = emptySet(),
    val irCommittedCommand: String? = null,
    val storageError: Boolean = false,
    val pairedIrDevices: List<IrPairedDevice> = emptyList(),
    val remoteDevices: List<IrRemoteDevice> = emptyList(),
    val manualResult: String = "",
    val manualRunning: Int = 0,
    val scenes: List<HomeScene> = emptyList(),
    val sceneRuns: List<HomeSceneRun> = emptyList()
)

class HomeTools(context: Context) {
    companion object {
        @Volatile private var sharedInstance: HomeTools? = null
        fun shared(context: Context): HomeTools = sharedInstance ?: synchronized(this) {
            sharedInstance ?: HomeTools(context.applicationContext).also { sharedInstance = it }
        }
    }
    private val app = context.applicationContext
    private val store = HomeStore(app)
    private var stored = HomeStored()
    private var revision = 0L
    private var irRevision = 0L
    private val lock = Any()
    private val mutations = Mutex()
    private val irPort = Mutex()
    private val deviceLocks = ConcurrentHashMap<String, Mutex>()
    private val remoteStore = IrRemoteStore(app)
    private val remoteProfiles = ConcurrentHashMap<String, IrRemoteProfile>()
    private val manualScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = mutableMapOf<HomeAssistantClient, String?>()
    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    init {
        try {
            stored = store.load()
            _state.value = HomeUiState(url = stored.connection?.url.orEmpty(), hasToken = stored.connection != null,
                allowedEntities = stored.allowedEntities, irProfile = stored.irProfile, allowedIr = stored.allowedIr,
                pairedIrDevices = stored.pairedIrDevices, remoteDevices = stored.remoteDevices,
                scenes = stored.scenes, sceneRuns = stored.sceneRuns)
        } catch (_: Exception) { _state.value = HomeUiState(storageError = true) }
    }

    suspend fun connect(url: String, token: String) = mutations.withLock {
        val canonical = HomePolicy.endpoint(url).toString()
        val conn = synchronized(lock) {
            requireHealthy()
            HomePolicy.connection(canonical, token.trim().ifEmpty {
                stored.connection?.takeIf { it.url == canonical }?.token.orEmpty()
            })
        }
        val epoch = synchronized(lock) { invalidate(); _state.value = _state.value.copy(ready = false); revision }
        withClient(conn) { client ->
            client.test()
            val entities = client.entities()
            val services = client.services()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                checkEpoch(epoch)
                val allowed = if (conn == stored.connection) stored.allowedEntities.intersect(entities.map { it.id }.toSet()) else emptySet()
                persist(stored.copy(connection = conn, allowedEntities = allowed))
                _state.value = _state.value.copy(url = conn.url, hasToken = true, ready = true, entities = entities,
                    allowedEntities = allowed, services = services)
            }
        }
    }

    suspend fun refresh() {
        val conn = synchronized(lock) { requireHealthy(); stored.connection ?: error("请先设置 Home Assistant。") }
        connect(conn.url, conn.token)
    }

    fun authorizeEntity(id: String, allowed: Boolean) = synchronized(lock) {
        requireHealthy()
        require(_state.value.ready && _state.value.entities.any { it.id == id }) { "请先测试连接并获取设备。" }
        val ids = if (allowed) stored.allowedEntities + id else stored.allowedEntities - id
        persist(stored.copy(allowedEntities = ids))
        if (!allowed) clients.filterValues { it == id }.keys.toList().forEach { it.cancel() }
        _state.value = _state.value.copy(allowedEntities = ids)
    }

    fun importIr(text: String, append: Boolean = false) {
        val incoming = IrProfileParser.parse(text)
        synchronized(lock) {
            requireHealthy()
            persistIr(IrPairingRecords.mergeImport(stored, incoming, append))
        }
    }

    /** Local pairing UI only. This operation is deliberately absent from handles/specs/execute. */
    suspend fun previewIr(command: IrCommand): JSONObject {
        val epoch = synchronized(lock) { requireHealthy(); irRevision }
        val checked = withContext(Dispatchers.Default) {
            IrProfileParser.parse(IrProfile("本地配对试发", listOf(command)).json().toString()).commands.single()
        }
        return HomeToolResults.background(emitIr(checked, epoch, requireAiAuthorization = false))
            .put("manual_preview", true).put("route", "local_pairing_preview")
    }

    /** Saves only the commands that the local UI reports the user has explicitly confirmed. */
    fun savePairedIr(profile: IrProfile, record: IrPairedDevice, allowAi: Boolean) = synchronized(lock) {
        requireHealthy()
        persistIr(IrPairingRecords.save(stored, profile, record, allowAi))
    }

    fun authorizePairedIr(id: String, allow: Boolean) = synchronized(lock) {
        requireHealthy()
        persistIr(IrPairingRecords.authorize(stored, id, allow))
    }

    fun removePairedIr(id: String) = synchronized(lock) {
        requireHealthy()
        persistIr(IrPairingRecords.remove(stored, id))
    }

    fun authorizeIr(id: String, allowed: Boolean) = synchronized(lock) {
        requireHealthy()
        require(stored.irProfile?.commands?.any { it.id == id } == true) { "码表中没有该命令。" }
        val ids = if (allowed) stored.allowedIr + id else stored.allowedIr - id
        persist(stored.copy(allowedIr = ids)); irRevision++
        _state.value = _state.value.copy(allowedIr = ids)
    }

    fun removeConnection() = synchronized(lock) {
        requireHealthy()
        persist(stored.copy(connection = null, allowedEntities = emptySet())); invalidate()
        _state.value = _state.value.copy(url = "", hasToken = false, ready = false, entities = emptyList(), allowedEntities = emptySet(), services = emptySet())
    }

    fun removeIr() = synchronized(lock) {
        requireHealthy()
        persistIr(stored.copy(irProfile = null, allowedIr = emptySet(), pairedIrDevices = emptyList()))
    }
    fun removeIrCommand(id: String) = synchronized(lock) {
        requireHealthy()
        persistIr(IrPairingRecords.removeCommand(stored, id))
    }

    fun resetCorruptStorage() = synchronized(lock) {
        require(_state.value.storageError) { "仅损坏配置需要重置。" }
        invalidate(); store.clear(); stored = HomeStored(); _state.value = HomeUiState()
    }

    fun cancel() = synchronized(lock) { irRevision++; invalidate() }

    /** Submitted local actions outlive the settings page; cancellation remains scoped to this job. */
    fun submitManual(action: suspend () -> String): Job = manualScope.launch {
        val taskId = "home-manual-${UUID.randomUUID()}"
        val taskJob = currentCoroutineContext()[Job]!!
        if (!BackgroundWorkRegistry.start(app, taskId, "家电控制") { taskJob.cancel() }) {
            synchronized(lock) { _state.value = _state.value.copy(manualResult = "后台服务未能启动，请返回胖嘟后重试。") }
            return@launch
        }
        synchronized(lock) { _state.value = _state.value.copy(manualRunning = _state.value.manualRunning + 1, manualResult = "正在执行…") }
        try { val result = action(); synchronized(lock) { _state.value = _state.value.copy(manualResult = result) } }
        catch (e: CancellationException) { synchronized(lock) { _state.value = _state.value.copy(manualResult = "已停止后续操作；已发送的信号无法撤回。") }; throw e }
        catch (e: Exception) { synchronized(lock) { _state.value = _state.value.copy(manualResult = e.message ?: "操作未完成。") } }
        finally { synchronized(lock) { _state.value = _state.value.copy(manualRunning = (_state.value.manualRunning - 1).coerceAtLeast(0)) }; BackgroundWorkRegistry.finish(taskId) }
    }

    suspend fun saveRemote(preset: SmartIrPreset, confirmed: Set<String>, name: String, allowAi: Boolean,
        replaceId: String? = null): IrRemoteDevice = withContext(Dispatchers.IO) {
        val profile = IrRemoteProfile.from(preset)
        require(profile.matchingReady(confirmed)) { "请至少确认一个温度设定和关机键，再保存完整空调遥控器。" }
        require(name.trim().length in 1..80 && name.none(Char::isISOControl)) { "请填写有效设备名称。" }
        val hash = remoteStore.save(profile)
        synchronized(lock) {
            requireHealthy()
            val id = replaceId ?: UUID.randomUUID().toString()
            if (replaceId != null) require(stored.pairedIrDevices.any { it.id == replaceId } || stored.remoteDevices.any { it.id == replaceId }) { "原设备已移除。" }
            require(stored.remoteDevices.none { it.id != id && it.name.equals(name.trim(), true) }) { "已有同名设备，请换一个名称。" }
            val device = IrRemoteDevice(id, name.trim(), "", emptyList(), preset.entry.kind.directory, preset.manufacturer,
                preset.entry.code, hash, 38000, confirmed, allowAi, profile.defaultState(confirmed))
            val devices = stored.remoteDevices.filterNot { it.id == id } + device
            require(devices.size <= 100)
            // Legacy commands are retained as a recovery copy but their AI grant is replaced explicitly.
            val oldIds = stored.pairedIrDevices.singleOrNull { it.id == id }?.commandIds.orEmpty()
            persist(stored.copy(remoteDevices = devices, allowedIr = stored.allowedIr - oldIds))
            irRevision++
            remoteProfiles[hash] = profile
            _state.value = _state.value.copy(remoteDevices = devices, allowedIr = stored.allowedIr)
            device
        }
    }

    suspend fun remoteProfile(id: String): IrRemoteProfile = withContext(Dispatchers.IO) {
        val hash = synchronized(lock) { requireHealthy(); stored.remoteDevices.singleOrNull { it.id == id }?.profileHash ?: error("遥控器不存在。") }
        remoteProfiles[hash] ?: remoteStore.load(hash).also { remoteProfiles[hash] = it }
    }

    fun authorizeRemote(id: String, allow: Boolean) = synchronized(lock) {
        updateRemote(id) { it.copy(allowed = allow) }
        irRevision += 1
    }
    fun configureRemote(id: String, room: String, aliases: List<String>, temperatureTurnsOn: Boolean) = synchronized(lock) {
        updateRemote(id) { IrRemoteDevice.parse(it.copy(room = room.trim(), aliases = aliases, temperatureTurnsOn = temperatureTurnsOn).json()) }
    }
    fun forgetRemoteState(id: String) = synchronized(lock) { updateRemote(id) { it.copy(lastSentState = null, stateSource = "unknown", lastSentAt = 0) } }
    suspend fun synchronizeRemoteState(id: String, state: IrRemoteState) {
        val profile = remoteProfile(id)
        require(state.power == false || profile.states.any { it.state == state }) { "请选择有效的遥控设定。" }
        synchronized(lock) { updateRemote(id) { it.copy(lastSentState = state, stateSource = "user_synced", lastSentAt = 0) } }
    }
    fun removeRemote(id: String) = synchronized(lock) {
        requireHealthy()
        val value = stored.copy(remoteDevices = stored.remoteDevices.filterNot { it.id == id })
        persist(value); _state.value = _state.value.copy(remoteDevices = value.remoteDevices)
        irRevision++
        remoteStore.prune(value.remoteDevices.map { it.profileHash }.toSet())
    }
    private fun updateRemote(id: String, transform: (IrRemoteDevice) -> IrRemoteDevice) {
        requireHealthy(); require(stored.remoteDevices.any { it.id == id }) { "遥控器不存在。" }
        val value = stored.copy(remoteDevices = stored.remoteDevices.map { if (it.id == id) transform(it) else it })
        persist(value); _state.value = _state.value.copy(remoteDevices = value.remoteDevices)
    }

    suspend fun controlRemote(id: String, changes: JSONObject, requireAi: Boolean = true): JSONObject {
        // Bind permission before queuing, but read the most recent setting only after the preceding command.
        val epoch = synchronized(lock) { requireHealthy(); irRevision }
        return deviceLocks.getOrPut("ir:$id") { Mutex() }.withLock {
            val device = synchronized(lock) { checkIrEpoch(epoch); stored.remoteDevices.singleOrNull { it.id == id } ?: error("遥控器不存在。") }
            fun guard() = synchronized(lock) {
                checkIrEpoch(epoch)
                val current = stored.remoteDevices.singleOrNull { it.id == id } ?: error("遥控器已移除。")
                if (requireAi && !current.allowed) throw HomeToolException("HOME_DEVICE_NOT_AUTHORIZED", "这台遥控器尚未允许胖嘟控制。")
                require(current === device) { "遥控方案或设定已变化，请重新读取能力。" }
            }
            guard()
            val profile = remoteProfile(id)
            val plan = profile.plan(device, changes)
            currentCoroutineContext().ensureActive()
            if (plan.savedOnly) {
                synchronized(lock) { guard(); updateRemote(id) { it.saveForNextStart(plan.state) } }
                return@withLock HomeToolResults.savedOnly(id, plan.state)
            }
            val selected = requireNotNull(plan.command)
            val command = IrCommand("remote_${id.replace("-", "")}", "${device.name} · ${selected.label}".take(80), device.carrierHz, selected.pattern)
            var persisted = false
            val result = emitIr(command, epoch, false, ::guard) { outcome ->
                synchronized(lock) {
                    // Persist even when cancellation arrives after native transmit: don't replay committed actions.
                    val current = stored.remoteDevices.singleOrNull { it.id == id }
                    if (current === device) {
                        try {
                            updateRemote(id) { it.afterEmission(plan.state, outcome.optBoolean("signal_sent"), System.currentTimeMillis()) }
                            persisted = true
                        } catch (_: Exception) {
                            // Storage failure cannot undo the physical emission or make it safe to retry.
                            persisted = false
                        }
                    }
                }
            }
            HomeToolResults.remoteEmission(result, device, plan, persisted)
        }
    }

    suspend fun saveScene(name: String, steps: List<HomeSceneStep>, allowAi: Boolean): HomeScene {
        val scene = HomeScene.parse(HomeScene(UUID.randomUUID().toString(), name.trim(), steps, allowAi).json())
        scene.steps.forEach { validateSceneStep(it) }
        return synchronized(lock) {
            requireHealthy(); require(stored.scenes.size < 30) { "场景数量已达到30个。" }
            require(stored.scenes.none { it.name == scene.name }) { "已有同名场景。" }
            persist(stored.copy(scenes = stored.scenes + scene)); publishScenes(); scene
        }
    }
    fun authorizeScene(id: String, allow: Boolean) = synchronized(lock) {
        requireHealthy(); require(stored.scenes.any { it.id == id })
        persist(stored.copy(scenes = stored.scenes.map { if (it.id == id) it.copy(allowed = allow) else it })); publishScenes()
    }
    fun removeScene(id: String) {
        val pending = synchronized(lock) { stored.sceneRuns.filter { it.scene.id == id && it.status == "scheduled" }.map { it.id } }
        pending.forEach(::cancelSceneRun)
        synchronized(lock) { persist(stored.copy(scenes = stored.scenes.filterNot { it.id == id })); publishScenes() }
    }
    private suspend fun validateSceneStep(step: HomeSceneStep) {
        if (step.route == "native_ir") {
            val device = synchronized(lock) { stored.remoteDevices.singleOrNull { it.id == step.deviceId && it.allowed } ?: error("场景需要先授权这台遥控器。") }
            remoteProfile(device.id).plan(device, JSONObject(step.data))
        } else {
            ensureReady(); val access = access(step.deviceId)
            val entity = synchronized(lock) { _state.value.entities.singleOrNull { it.id == step.deviceId } ?: error("联网设备未发现。") }
            HomePolicy.action(entity, step.service, JSONObject(step.data), access.services)
        }
    }
    suspend fun scheduleScene(sceneId: String, delayMinutes: Int): String {
        require(delayMinutes in 1..10080) { "手机延时范围为1分钟到7天。" }
        val scene = synchronized(lock) { stored.scenes.singleOrNull { it.id == sceneId && it.allowed } ?: error("场景不存在或未授权。") }
        scene.steps.forEach { validateSceneStep(it) }
        val at = System.currentTimeMillis() + delayMinutes * 60_000L
        val run = HomeSceneRun(UUID.randomUUID().toString(), scene, at, at + 15 * 60_000L)
        synchronized(lock) {
            require(stored.sceneRuns.count { it.status in setOf("scheduled", "running") } < 15) { "待执行计划过多。" }
            persist(stored.copy(sceneRuns = (stored.sceneRuns + run).takeLast(40))); publishScenes()
        }
        try {
            val work = OneTimeWorkRequestBuilder<HomeSceneWorker>().setInitialDelay(delayMinutes.toLong(), TimeUnit.MINUTES)
                .setInputData(workDataOf("run_id" to run.id)).addTag("home-scenes").build()
            withContext(Dispatchers.IO) { WorkManager.getInstance(app).enqueueUniqueWork("home-scene-${run.id}", ExistingWorkPolicy.KEEP, work).result.get() }
        } catch (e: Exception) {
            synchronized(lock) { updateRun(run.id) { it.copy(status = "failed", message = "系统计划未登记，未执行。") } }
            throw e
        }
        return "已安排约${delayMinutes}分钟后执行；系统可能延迟，超过15分钟自动作废。红外需要手机保持对准家电。"
    }
    fun cancelSceneRun(id: String) {
        synchronized(lock) { updateRun(id) { if (it.status in setOf("scheduled", "running")) it.copy(status = "cancelled", message = "已停止后续步骤，已执行动作不能撤回。") else it } }
        WorkManager.getInstance(app).cancelUniqueWork("home-scene-$id")
    }
    suspend fun runScene(sceneId: String, requireAi: Boolean = true): JSONObject {
        val scene = synchronized(lock) { requireHealthy(); stored.scenes.singleOrNull { it.id == sceneId } ?: error("场景不存在。") }
        require(!requireAi || scene.allowed) { "场景未授权。" }
        val now = System.currentTimeMillis()
        val run = HomeSceneRun(UUID.randomUUID().toString(), scene, now, now + 15 * 60_000)
        synchronized(lock) { persist(stored.copy(sceneRuns = (stored.sceneRuns + run).takeLast(40))); publishScenes() }
        return executeSceneRun(run.id, requireAi)
    }
    suspend fun executeScheduledScene(id: String): JSONObject = executeSceneRun(id, true)
    private suspend fun executeSceneRun(id: String, requireAi: Boolean): JSONObject {
        val snapshot = synchronized(lock) {
            val run = stored.sceneRuns.singleOrNull { it.id == id } ?: error("计划不存在。")
            if (run.status == "running") {
                updateRun(id) { it.copy(status = "unknown", message = "上次进程中断，结果未知，不自动重放。") }
                return JSONObject().put("ok", false).put("outcome_unknown", true).put("message", "上次执行中断，未自动重放。")
            }
            require(run.status == "scheduled") { "该计划已经执行、停止或失效，不重复执行。" }
            if (System.currentTimeMillis() > run.expiresAt) {
                updateRun(id) { it.copy(status = "expired", message = "超过有效时间，未执行。") }
                return JSONObject().put("ok", false).put("message", "计划过期，未执行。")
            }
            if (stored.scenes.none { it.id == run.scene.id && (!requireAi || it.allowed) }) {
                updateRun(id) { it.copy(status = "cancelled", message = "场景已移除或撤权，未执行。") }
                return JSONObject().put("ok", false).put("message", "场景已移除或撤权，未执行。")
            }
            updateRun(id) { it.copy(status = "running", message = "正在执行") }; run
        }
        val results = mutableListOf<String>()
        try {
            for ((index, step) in snapshot.scene.steps.withIndex()) {
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    require(stored.sceneRuns.any { it.id == id && it.status == "running" }) { "场景已停止。" }
                    require(stored.scenes.any { it.id == snapshot.scene.id && (!requireAi || it.allowed) }) { "场景授权已撤销。" }
                    updateRun(id) { it.copy(message = "第${index + 1}步执行中；中断时不自动重放") }
                }
                val result = try {
                    if (step.route == "native_ir") controlRemote(step.deviceId, JSONObject(step.data), requireAi = true)
                    else control(step.deviceId, step.service, JSONObject(step.data))
                } catch (e: CancellationException) { throw e } catch (e: Exception) { HomeToolResults.failure(e) }
                val receipt = JSONObject().put("step", index + 1).put("device_id", step.deviceId).put("ok", result.optBoolean("ok", true))
                    .put("signal_sent", result.opt("signal_sent") ?: JSONObject.NULL).put("outcome_unknown", result.optBoolean("outcome_unknown"))
                    .put("saved_only", result.optBoolean("saved_only")).put("physical_confirmation", false)
                    .put("message", result.optString("message", result.optString("status", "已提交；查看设备状态")).take(500))
                results += receipt.toString()
                synchronized(lock) { updateRun(id) { it.copy(results = results.toList()) } }
                // Stop at the first failed/unknown action; never replay the entire scene.
                if (!receipt.optBoolean("ok") || receipt.optBoolean("outcome_unknown")) break
            }
            val all = results.size == snapshot.scene.steps.size && results.all { JSONObject(it).optBoolean("ok") && !JSONObject(it).optBoolean("outcome_unknown") }
            val savedCount = results.count { JSONObject(it).optBoolean("saved_only") }
            val summary = if (savedCount > 0) "其中 ${savedCount} 步只保存设定，未发码。" else ""
            synchronized(lock) { updateRun(id) { if (it.status == "cancelled") it else it.copy(status = if (all) "completed" else "partial", message = if (all) "场景步骤已处理。$summary 红外无法确认家电响应。" else "部分完成，后续未执行；不会重发已执行步骤。$summary") } }
            return JSONObject().put("ok", all).put("run_id", id).put("results", JSONArray(results.map(::JSONObject))).put("physical_confirmation", false)
                .put("message", if (all) "场景步骤已提交。" else "场景部分完成，请查看步骤结果。")
        } catch (e: CancellationException) {
            synchronized(lock) { updateRun(id) { it.copy(status = "cancelled", message = "已停止后续步骤；正在提交的一步结果可能未知。") } }; throw e
        } catch (e: Exception) {
            synchronized(lock) { updateRun(id) { it.copy(status = if (results.isEmpty()) "failed" else "partial", message = e.message?.take(500).orEmpty()) } }; throw e
        }
    }
    private fun updateRun(id: String, transform: (HomeSceneRun) -> HomeSceneRun) {
        requireHealthy(); require(stored.sceneRuns.any { it.id == id })
        persist(stored.copy(sceneRuns = stored.sceneRuns.map { if (it.id == id) transform(it) else it })); publishScenes()
    }
    private fun publishScenes() { _state.value = _state.value.copy(scenes = stored.scenes, sceneRuns = stored.sceneRuns) }

    fun handles(name: String) = name in setOf("home_list_devices", "home_get_state", "home_control", "home_remote_capabilities", "home_control_remote", "home_list_scenes", "home_run_scene", "home_schedule_scene", "ir_get_capabilities", "ir_list_commands", "ir_transmit")

    fun specs(): List<ToolSpec> = listOf(
        ToolSpec("home_list_devices", "列出已连接且用户明确授权的家电，以及每台设备的实际可用操作；后台执行。", schema()),
        ToolSpec("home_list_scenes", "列出用户保存并授权的家居场景。场景内每台设备仍需授权。", schema()),
        ToolSpec("home_run_scene", "按顺序执行已授权场景，失败停止后续步骤，不重复整个场景。", schema("scene_id" to stringType())),
        ToolSpec("home_schedule_scene", "按用户明确要求安排已授权场景延时执行；手机系统可能延迟，超时15分钟不补发，红外需手机在场且对准家电。", schema("scene_id" to stringType(), "delay_minutes" to JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 10080))),
        ToolSpec("home_remote_capabilities", "分页读取已授权手机红外遥控器的有效状态组合及按键。每页128项，按next_offset继续。last_sent_state仅为上次设定。", schema("device_id" to stringType(), "offset" to JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 6000)).put("required", JSONArray(listOf("device_id")))),
        ToolSpec("home_control_remote", "在后台用手机原生红外控制已授权遥控器；state可含power/temperature/mode/fan/swing，或单独command。精确匹配已公布组合，不猜码；仅报告发码，结果未知不重试。", schema("device_id" to stringType(), "state" to JSONObject().put("type", "object").put("additionalProperties", false).put("properties", JSONObject()
            .put("power", JSONObject().put("type", "boolean")).put("temperature", JSONObject().put("type", "number"))
            .put("mode", stringType()).put("fan", stringType()).put("swing", stringType()).put("command", stringType())))),
        ToolSpec("home_get_state", "从 Home Assistant 实时读取单个已授权设备状态。返回值是集成报告状态，不保证物理回执。", schema("entity_id" to stringType())),
        ToolSpec("home_control", "后台控制已授权家电。只能使用列表公布的 service；参数按设备能力填写。temperature 使用设备公布的单位，volume_level 为 0..1。verified 仅指 Home Assistant 状态匹配，不是物理确认。ACCEPTED_UNVERIFIED 或 OUTCOME_UNKNOWN 应先用 home_get_state 读取，不得自动重发控制指令。", schema(
            "entity_id" to stringType(), "service" to stringType().put("enum", JSONArray(listOf("turn_on", "turn_off", "set_temperature", "set_hvac_mode", "set_fan_mode", "set_swing_mode", "set_preset_mode", "set_humidity", "volume_set", "volume_mute", "set_percentage"))),
            "data" to JSONObject().put("type", "object").put("additionalProperties", false).put("properties", JSONObject()
                .put("temperature", JSONObject().put("type", "number"))
                .put("target_temp_low", JSONObject().put("type", "number")).put("target_temp_high", JSONObject().put("type", "number"))
                .put("fan_mode", stringType()).put("swing_mode", stringType()).put("preset_mode", stringType()).put("humidity", JSONObject().put("type", "integer"))
                .put("hvac_mode", stringType()).put("volume_level", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 1))
                .put("is_volume_muted", JSONObject().put("type", "boolean"))
                .put("percentage", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 100))))),
        ToolSpec("ir_get_capabilities", "查询手机原生红外发射器及支持的频率，不会发送红外信号。", schema()),
        ToolSpec("ir_list_commands", "列出用户导入且逐条授权的红外命令。没有码表时不得猜测或扫描。", schema()),
        ToolSpec("ir_transmit", "发送一条已授权的原始红外命令；仅报告信号发送，不能确认家电响应。使用 ir_list_commands 返回的 command_id。", schema("command_id" to stringType()))
    )

    suspend fun execute(call: ToolCall): String = try {
        require(call.arguments.length <= 12000) { "家电工具参数过长。" }
        val args = JSONObject(call.arguments.ifBlank { "{}" })
        val value = when (call.name) {
            "home_list_devices" -> { exactKeys(args, emptySet()); listDevices() }
            "home_list_scenes" -> { exactKeys(args, emptySet()); synchronized(lock) { requireHealthy(); JSONObject().put("scenes", JSONArray(stored.scenes.filter { it.allowed }.map { it.json() })) } }
            "home_run_scene" -> { exactKeys(args, setOf("scene_id")); runScene(args.getString("scene_id")) }
            "home_schedule_scene" -> { exactKeys(args, setOf("scene_id", "delay_minutes")); val minutes = args.get("delay_minutes"); require(minutes is Int); JSONObject().put("ok", true).put("message", scheduleScene(args.getString("scene_id"), minutes as Int)) }
            "home_remote_capabilities" -> { require(args.keys().asSequence().toSet() in setOf(setOf("device_id"), setOf("device_id", "offset"))); val offset = args.opt("offset") ?: 0; require(offset is Int); remoteCapabilities(args.getString("device_id"), offset as Int) }
            "home_control_remote" -> { exactKeys(args, setOf("device_id", "state")); controlRemote(args.getString("device_id"), args.getJSONObject("state")) }
            "home_get_state" -> { exactKeys(args, setOf("entity_id")); getState(args.getString("entity_id")) }
            "home_control" -> { exactKeys(args, setOf("entity_id", "service", "data")); control(args.getString("entity_id"), args.getString("service"), args.getJSONObject("data")) }
            "ir_get_capabilities" -> { exactKeys(args, emptySet()); withContext(Dispatchers.IO) { irCapabilities() } }
            "ir_list_commands" -> { exactKeys(args, emptySet()); listIr() }
            "ir_transmit" -> { exactKeys(args, setOf("command_id")); transmit(args.getString("command_id")) }
            else -> error("未知家电工具。")
        }
        HomeToolResults.background(value).toString()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        HomeToolResults.failure(e).toString()
    }

    private suspend fun ensureReady() {
        val needed = synchronized(lock) { requireHealthy(); !_state.value.ready && stored.connection != null }
        if (needed) refresh()
    }

    private suspend fun listDevices(): JSONObject {
        val connectionError = try { ensureReady(); null } catch (e: CancellationException) { throw e } catch (e: Exception) { e.message }
        return synchronized(lock) {
        requireHealthy()
        val value = _state.value
        val devices = value.entities.filter { value.ready && it.id in value.allowedEntities }.map {
            it.publicJson().put("route", "home_assistant").put("available_actions", JSONArray(HomePolicy.availableActions(it, value.services)))
        } + value.remoteDevices.filter { it.allowed }.map { device ->
            device.describeState(JSONObject().put("device_id", device.id).put("name", device.name).put("room", device.room).put("aliases", JSONArray(device.aliases))
                .put("kind", device.kind).put("route", "native_ir").put("available_actions", JSONArray(listOf("home_remote_capabilities", "home_control_remote"))))
        }
        JSONObject().put("connected", value.ready).put("devices", JSONArray(devices)).put("ha_error", connectionError ?: JSONObject.NULL)
            .put("legacy_ir_commands", stored.allowedIr.size).put("message", if (devices.isEmpty()) "没有已授权的完整设备；旧版红外可用ir_list_commands，或在家电设置添加/补全遥控器。" else "已找到${devices.size}台已授权家电。")
            .put("state_source", "per_device_route_and_state_source")
        }
    }

    private suspend fun remoteCapabilities(id: String, offset: Int = 0): JSONObject {
        val device = synchronized(lock) { requireHealthy(); stored.remoteDevices.singleOrNull { it.id == id && it.allowed } ?: error("遥控器不存在或未授权。") }
        val profile = remoteProfile(id)
        val current = synchronized(lock) { stored.remoteDevices.singleOrNull { it.id == id && it.allowed && it.profileHash == device.profileHash } ?: error("授权或码库已变化。") }
        return current.describeState(profile.capabilities(offset).put("device_id", id).put("name", current.name).put("default_state", current.defaultState.json()))
    }

    private data class Access(val connection: HomeConnection, val epoch: Long, val services: Set<String>)
    private fun access(id: String): Access = synchronized(lock) {
        requireHealthy()
        require(HomePolicy.validEntityId(id)) { "设备 ID 不受支持。" }
        if (!_state.value.ready) throw HomeToolException("HOME_NOT_CONNECTED", "尚未连接 Home Assistant，请在家电设置中测试连接。")
        if (id !in stored.allowedEntities) throw HomeToolException("HOME_DEVICE_NOT_AUTHORIZED", "该家电尚未允许胖嘟控制，请在家电设置中授权这台设备。")
        Access(stored.connection ?: error("请先连接 Home Assistant。"), revision, _state.value.services)
    }
    private fun guard(access: Access, id: String) = synchronized(lock) {
        checkEpoch(access.epoch)
        if (!_state.value.ready || id !in stored.allowedEntities || access.connection != stored.connection)
            throw HomeToolException("permission_revoked", "家电授权已撤销。")
    }

    private suspend fun getState(id: String): JSONObject {
        ensureReady()
        val access = access(id)
        return withClient(access.connection, id) { client ->
            val entity = client.entity(id)
            recordState(access, entity)
            JSONObject().put("device", entity.publicJson()).put("available_actions", JSONArray(HomePolicy.availableActions(entity, access.services)))
                .put("verification_source", "home_assistant_state").put("physical_confirmation", false)
        }
    }

    private suspend fun control(id: String, service: String, data: JSONObject): JSONObject {
        ensureReady()
        return deviceLocks.getOrPut("ha:$id") { Mutex() }.withLock {
        val access = access(id)
        withClient(access.connection, id) { client ->
            val before = client.entity(id)
            val action = HomePolicy.action(before, service, data, access.services)
            guard(access, id); currentCoroutineContext().ensureActive()
            try { client.control(action) { enqueue -> synchronized(lock) { guard(access, id); enqueue() } } }
            catch (e: HomeRequestException) {
                if (!e.outcomeUnknown) throw e
                return@withClient HomeToolResults.unknown(action, e.message)
            }
            var after: HomeEntity? = null
            var matches = false
            var readError = false
            var readErrorCode: String? = null
            repeat(3) { attempt ->
                if (!matches && !readError) {
                    if (attempt > 0) delay(650)
                    guard(access, id); currentCoroutineContext().ensureActive()
                    try { after = client.entity(id); matches = action.matches(after!!); recordState(access, after!!) }
                    catch (e: CancellationException) { throw e }
                    catch (e: HomeToolException) { throw e }
                    catch (e: HomeRequestException) { readError = true; readErrorCode = e.resultCode }
                    catch (_: Exception) { readError = true }
                }
            }
            guard(access, id)
            HomeToolResults.accepted(action, after, readError, readErrorCode)
        }
        }
    }

    fun irCapabilities(): JSONObject {
        val manager = app.getSystemService(ConsumerIrManager::class.java)
        val present = app.packageManager.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR) && manager?.hasIrEmitter() == true
        val ranges = if (present) runCatching { manager?.carrierFrequencies }.getOrNull() else null
        val permitted = app.checkSelfPermission(Manifest.permission.TRANSMIT_IR) == PackageManager.PERMISSION_GRANTED
        return JSONObject().put("has_ir_emitter", present).put("permission_granted", permitted).put("frequency_ranges", JSONArray(ranges?.map {
            JSONObject().put("min_hz", it.minFrequency).put("max_hz", it.maxFrequency)
        }.orEmpty())).put("can_transmit", present && permitted && !ranges.isNullOrEmpty())
            .put("message", when {
                !present -> "当前设备没有可供第三方应用使用的原生红外发射器。"
                !permitted -> "手机有红外发射器，但系统未授予红外发射权限。"
                ranges.isNullOrEmpty() -> "系统识别到红外发射器，但未报告支持的载波范围，暂不能发码。"
                else -> "手机可使用红外；只有已导入并授权、且频率受硬件支持的命令才能发送。"
            })
    }

    private fun listIr(): JSONObject = synchronized(lock) {
        requireHealthy()
        JSONObject().put("profile", stored.irProfile?.name ?: JSONObject.NULL).put("commands", JSONArray(stored.irProfile?.commands
            ?.filter { it.id in stored.allowedIr }?.map { JSONObject().put("command_id", it.id).put("name", it.name).put("carrier_hz", it.carrierHz) }.orEmpty()))
    }

    private suspend fun transmit(id: String): JSONObject {
        val (epoch, command) = synchronized(lock) {
            requireHealthy()
            if (id !in stored.allowedIr) throw HomeToolException("HOME_COMMAND_NOT_AUTHORIZED", "该红外命令尚未允许胖嘟控制，请在家电设置中授权。")
            irRevision to (stored.irProfile?.commands?.singleOrNull { it.id == id } ?: error("码表中没有该命令。"))
        }
        return emitIr(command, epoch, requireAiAuthorization = true)
    }

    /** One synchronous native transmission. Neither a manual preview nor an AI call is retried. */
    private suspend fun emitIr(command: IrCommand, epoch: Long?, requireAiAuthorization: Boolean,
        guard: () -> Unit = {}, afterEmission: (JSONObject) -> Unit = {}): JSONObject = irPort.withLock {
        withContext(Dispatchers.IO) {
            synchronized(lock) { if (epoch != null) checkIrEpoch(epoch); guard() }
            if (app.checkSelfPermission(Manifest.permission.TRANSMIT_IR) != PackageManager.PERMISSION_GRANTED)
                throw HomeToolException("HOME_PERMISSION_DENIED", "系统未授予红外发射权限。")
            val manager = app.getSystemService(ConsumerIrManager::class.java)
            if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR) || manager?.hasIrEmitter() != true)
                throw HomeToolException("IR_UNAVAILABLE", "当前设备没有可用的原生红外发射器。")
            val ranges = manager!!.carrierFrequencies
            if (ranges.isNullOrEmpty() || ranges.none { command.carrierHz in it.minFrequency..it.maxFrequency })
                throw HomeToolException("IR_FREQUENCY_UNSUPPORTED", "硬件未报告支持该红外频率，已停止发送。")
            currentCoroutineContext().ensureActive()
            // Commit under the policy lock. Native transmit is synchronous and cannot be cancelled;
            // publish the committed action before releasing the lock instead of blocking UI revocation.
            synchronized(lock) {
                if (epoch != null) checkIrEpoch(epoch)
                guard()
                if (requireAiAuthorization) {
                    if (command.id !in stored.allowedIr || stored.irProfile?.commands?.singleOrNull { it.id == command.id } != command)
                        throw HomeToolException("permission_revoked", "红外命令或授权已变化。")
                }
                _state.value = _state.value.copy(irCommittedCommand = command.name)
            }
            val result = try {
                manager.transmit(command.carrierHz, command.pattern.toIntArray())
                HomeToolResults.signalSent(command.id)
            } catch (e: SecurityException) { throw HomeToolException("HOME_PERMISSION_DENIED", "系统拒绝红外发射权限，未完成发送。") }
            catch (e: CancellationException) { throw e }
            catch (_: RuntimeException) { HomeToolResults.signalUnknown(command.id) }
            finally { synchronized(lock) { _state.value = _state.value.copy(irCommittedCommand = null) } }
            afterEmission(result)
            result
        }
    }

    private fun recordState(access: Access, entity: HomeEntity) = synchronized(lock) {
        guard(access, entity.id)
        _state.value = _state.value.copy(entities = _state.value.entities.map { if (it.id == entity.id) entity else it })
    }

    private suspend fun <T> withClient(connection: HomeConnection, deviceId: String? = null, block: suspend (HomeAssistantClient) -> T): T {
        val client = HomeAssistantClient(connection)
        synchronized(lock) { clients[client] = deviceId }
        return try { block(client) } finally { synchronized(lock) { clients.remove(client) } }
    }
    private fun persist(value: HomeStored) { store.save(value); stored = value }
    /** Call under lock; one AtomicFile commit contains commands, permissions and pairing metadata. */
    private fun persistIr(value: HomeStored) {
        persist(value); irRevision++
        _state.value = _state.value.copy(irProfile = value.irProfile, allowedIr = value.allowedIr, pairedIrDevices = value.pairedIrDevices)
    }
    private fun requireHealthy() { if (_state.value.storageError) throw HomeToolException("HOME_STORAGE_ERROR", "家电加密配置无法读取，请在设置中重置后重新连接。") }
    private fun checkEpoch(epoch: Long) { requireHealthy(); if (epoch != revision) throw HomeToolException("permission_revoked", "家电操作已取消或授权发生变化。") }
    private fun checkIrEpoch(epoch: Long) { requireHealthy(); if (epoch != irRevision) throw HomeToolException("permission_revoked", "红外操作已取消或码表变化。") }
    private fun invalidate() { revision++; clients.keys.toList().forEach { it.cancel() } }
    private fun stringType() = JSONObject().put("type", "string")
    private fun schema(vararg fields: Pair<String, JSONObject>): JSONObject = JSONObject().put("type", "object")
        .put("properties", JSONObject().apply { fields.forEach { put(it.first, it.second) } })
        .put("required", JSONArray(fields.map { it.first })).put("additionalProperties", false)
    private fun exactKeys(value: JSONObject, keys: Set<String>) { require(value.keys().asSequence().toSet() == keys) { "工具参数字段不正确。" } }
}
