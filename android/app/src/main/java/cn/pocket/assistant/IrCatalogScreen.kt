package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.home.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

/** Injectable boundary: UI tests never send IR or write production storage. */
internal interface IrPairingPort {
    val fullRemote: Boolean get() = false
    suspend fun localIndex(kind: SmartIrKind): List<SmartIrEntry> = emptyList()
    suspend fun index(kind: SmartIrKind): List<SmartIrEntry>
    suspend fun preset(entry: SmartIrEntry): SmartIrPreset
    suspend fun preview(command: IrCommand): Boolean
    suspend fun save(profile: IrProfile, record: IrPairedDevice, allowAi: Boolean)
    suspend fun saveComplete(preset: SmartIrPreset, confirmed: Set<String>, name: String, allowAi: Boolean): Boolean = false
}

@Composable
internal fun IrCatalogScreen(home: HomeTools, onSaved: (Boolean) -> Unit = {}) {
    val state by home.state.collectAsState()
    val context = LocalContext.current.applicationContext
    val capability by produceState("正在检测本机红外接口…", home) {
        value = withContext(Dispatchers.IO) {
            runCatching { home.irCapabilities().optString("message") }
                .getOrElse { "红外检测未完成：${it.message ?: "系统接口暂不可用"}" }
        }
    }
    val port = remember(home) {
        object : IrPairingPort {
            override val fullRemote = true
            private val catalog = SmartIrRepository(context)
            override suspend fun localIndex(kind: SmartIrKind) = catalog.localIndex(kind)
            override suspend fun index(kind: SmartIrKind) = catalog.refreshIndex(kind)
            override suspend fun preset(entry: SmartIrEntry) = catalog.preset(entry)
            override suspend fun preview(command: IrCommand): Boolean {
                val result = home.previewIr(command)
                check(!result.optBoolean("outcome_unknown", false)) {
                    result.optString("message", "红外发送结果未知，请观察设备后再决定下一步。")
                }
                return result.optBoolean("signal_sent", false)
            }
            override suspend fun save(profile: IrProfile, record: IrPairedDevice, allowAi: Boolean) = withContext(Dispatchers.IO) {
                home.savePairedIr(profile, record, allowAi)
            }
            override suspend fun saveComplete(preset: SmartIrPreset, confirmed: Set<String>, name: String, allowAi: Boolean): Boolean {
                home.saveRemote(preset, confirmed, name, allowAi)
                return true
            }
        }
    }
    IrPairingWizard(port, state.storageError, (state.pairedIrDevices.map { it.name } + state.remoteDevices.map { it.name }).toSet(), onSaved, capability)
}

@Composable
internal fun IrPairingWizard(port: IrPairingPort, busy: Boolean = false, existingNames: Set<String> = emptySet(), onSaved: (Boolean) -> Unit = {}, capabilityMessage: String = "") {
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(SmartIrKind.CLIMATE) }
    var entries by remember { mutableStateOf<List<SmartIrEntry>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var brand by remember { mutableStateOf<IrBrand?>(null) }
    var candidate by remember { mutableIntStateOf(0) }
    var preset by remember { mutableStateOf<SmartIrPreset?>(null) }
    var confirmed by remember { mutableStateOf(setOf<String>()) }
    var pending by remember { mutableStateOf<IrPairingAction?>(null) }
    var naming by remember { mutableStateOf(false) }
    var alias by remember { mutableStateOf("客厅空调") }
    var allowAi by remember { mutableStateOf(true) }
    var working by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var saved by remember { mutableStateOf(false) }
    var loadingCatalog by remember { mutableStateOf(false) }
    var catalogNotice by remember { mutableStateOf("") }
    var catalogJob by remember { mutableStateOf<Job?>(null) }
    var refreshNumber by remember { mutableIntStateOf(0) }
    var catalogRequest by remember { mutableIntStateOf(0) }
    val disabled = busy || working || saved

    fun run(saveCommit: Boolean = false, action: suspend () -> Unit) {
        if (busy || working || saved) return
        working = true; saving = saveCommit; output = if (saveCommit) "正在保存遥控器…" else ""
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // A committed AtomicFile/Keystore write must report its real outcome even if the
                // page closes. Cancellation must not disguise a durable save as safe to retry.
                if (saveCommit) withContext(NonCancellable) { action() }
                else withTimeout(20_000) { action() }
            }
            catch (e: TimeoutCancellationException) { pending = null; output = "操作等待超时。在线方案稍后可重试；若已试发，请先观察家电，勿重复按键。" }
            catch (e: CancellationException) { pending = null; output = "已停止。若刚刚按过测试键，请查看家电是否有反应。"; throw e }
            catch (e: Exception) { pending = null; output = e.message?.take(220) ?: "操作未完成，请重试。" }
            finally { working = false; saving = false }
        }
    }
    fun loadCandidate(selected: IrBrand, index: Int) {
        if (busy || working || saved) return
        brand = selected; candidate = index; preset = null; confirmed = emptySet(); pending = null; naming = false; details = false
        run {
            val loaded = port.preset(selected.entries[index])
            kotlin.coroutines.coroutineContext.ensureActive()
            check(loaded.entry == selected.entries[index]) { "读取的遥控方案不匹配，请重试。" }
            check(brand?.id == selected.id && candidate == index && kind == loaded.entry.kind) { "选择已变化，请重新选择品牌。" }
            preset = loaded
        }
    }
    LaunchedEffect(port, kind, refreshNumber) {
        val request = ++catalogRequest
        val selectedKind = kind
        catalogJob = kotlin.coroutines.coroutineContext[Job]
        loadingCatalog = true
        try {
            val retained = entries.filter { it.kind == selectedKind }
            entries = retained
            val local = (port.localIndex(selectedKind) + retained).distinctBy { it.code }
            kotlin.coroutines.coroutineContext.ensureActive()
            entries = local
            catalogNotice = if (local.isEmpty()) "正在读取品牌目录…" else "已加载本地品牌和缓存，在线刷新期间可先搜索、试用。"
            val online = withTimeout(15_000) { port.index(selectedKind) }
            kotlin.coroutines.coroutineContext.ensureActive()
            entries = (local + online).distinctBy { it.code }
            catalogNotice = "品牌目录已更新。内置及已缓存方案可离线试用。"
        } catch (e: TimeoutCancellationException) {
            catalogNotice = if (entries.isEmpty()) "在线目录读取超时，请稍后刷新。" else "在线刷新超时，仍可搜索和使用本地方案。"
        } catch (e: CancellationException) {
            if (request == catalogRequest) catalogNotice = "已停止在线刷新，本地方案继续可用。"
            throw e
        } catch (e: Exception) {
            catalogNotice = if (entries.isEmpty()) "品牌目录未读取：${e.message ?: "请稍后重试"}" else "在线刷新未完成，已保留本地品牌和缓存。"
        } finally {
            if (request == catalogRequest) loadingCatalog = false
        }
    }
    DisposableEffect(port) { onDispose { job?.cancel() } }
    LaunchedEffect(busy) { if (busy) { job?.cancel(); pending = null } }
    val actions = preset?.let(IrPairingPlanner::actions).orEmpty()
    val completeReady = preset?.let { IrRemoteProfile.from(it).matchingReady(confirmed) } ?: false

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("添加遥控器", style = MaterialTheme.typography.titleLarge)
        if (capabilityMessage.isNotBlank()) Text(capabilityMessage, style = MaterialTheme.typography.bodySmall)
        if (busy) Text("本地家电配置暂不可用，请返回家电页检查。", color = MaterialTheme.colorScheme.error)
        Text(if (brand == null) "① 选家电和品牌" else if (!naming) "② 对准家电，试一下" else "③ 保存遥控器", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (brand == null) {
            Text("不必知道型号。试试按键有没有反应就行。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmartIrKind.entries.forEach { item ->
                    FilterChip(kind == item, {
                        if (!busy && !working && !saved) {
                            kind = item; query = ""; output = ""; alias = if (item == SmartIrKind.CLIMATE) "客厅空调" else "客厅电视"
                        }
                    }, enabled = !disabled, label = { Text(if (item == SmartIrKind.CLIMATE) "空调" else "电视") }, modifier = Modifier.testTag("type-${item.directory}"))
                }
            }
            OutlinedTextField(query, { query = it }, label = { Text("搜索品牌") }, placeholder = { Text("例如美的、格力") }, singleLine = true, enabled = !disabled, modifier = Modifier.fillMaxWidth().testTag("brand-search"))
            val brands = IrPairingPlanner.brands(entries, query)
            if (entries.isNotEmpty() && brands.isEmpty()) Text("暂时没有这个品牌的遥控方案，可以换个品牌名称搜索。", style = MaterialTheme.typography.bodySmall)
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                brands.forEach { item ->
                    OutlinedCard(onClick = { loadCandidate(item, 0) }, enabled = !disabled, modifier = Modifier.fillMaxWidth().testTag("brand-${item.id}")) {
                        Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(item.label, style = MaterialTheme.typography.bodyMedium)
                            Text("›", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (catalogNotice.isNotBlank()) Text(catalogNotice, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("catalog-status"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { refreshNumber++ }, enabled = !loadingCatalog && !busy && !saved) { Text("刷新更多品牌") }
                if (loadingCatalog) TextButton(onClick = { catalogJob?.cancel() }) { Text("停止在线刷新") }
            }
            if (loadingCatalog) LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Text("${brand!!.label} · ${if (kind == SmartIrKind.CLIMATE) "空调" else "电视"}", style = MaterialTheme.typography.titleMedium)
            if (!naming) {
                Text("第 ${candidate + 1} 组 / 共 ${brand!!.entries.size} 组", style = MaterialTheme.typography.bodySmall)
                Text("把手机顶部对准家电，按下面的按钮。每按一次只试一个信号。", style = MaterialTheme.typography.bodySmall)
                if (preset != null && actions.isEmpty()) Text("这一组没有适合直接测试的开关按键，请换下一组。", style = MaterialTheme.typography.bodyMedium)
                actions.forEach { action ->
                    OutlinedButton(onClick = {
                        pending = null
                        run {
                            val command = IrPairingPlanner.command(requireNotNull(preset), action, "配对测试")
                            check(port.preview(command)) { "没有成功发出信号，请检查手机红外后重试。" }
                            kotlin.coroutines.coroutineContext.ensureActive()
                            pending = action
                        }
                    }, enabled = !disabled && pending == null, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("test-${action.path}")) {
                        Text("${action.label}${if (action.path in confirmed) "  ✓ 已试好" else ""}")
                    }
                }
                pending?.let { action ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("设备有反应吗？", style = MaterialTheme.typography.titleMedium)
                            Text(action.hint, style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { confirmed = confirmed + action.path; pending = null; output = "已记住「${action.label}」。可以继续试其他按键，或保存。" }, enabled = !disabled, modifier = Modifier.fillMaxWidth().testTag("response-yes")) { Text("有反应，记住这个按键") }
                            OutlinedButton(onClick = {
                                confirmed = emptySet(); pending = null
                                if (candidate + 1 < brand!!.entries.size) loadCandidate(brand!!, candidate + 1)
                                else output = "这个品牌的方案已试到最后，暂时没有匹配。请换品牌或以后重试。"
                            }, enabled = !disabled, modifier = Modifier.fillMaxWidth().testTag("response-no")) { Text("没反应，换一组") }
                        }
                    }
                }
                if (confirmed.isNotEmpty() && pending == null) Button(onClick = { naming = true; output = "" }, enabled = !disabled && (!port.fullRemote || completeReady), modifier = Modifier.fillMaxWidth().testTag("continue-save")) { Text(if (port.fullRemote) "保存整套遥控器" else "保存已试好的 ${confirmed.size} 个按键") }
                if (port.fullRemote && confirmed.isNotEmpty() && !completeReady) Text("还需要确认一个温度设定和关机键，才能匹配整套空调方案。", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { loadCandidate(brand!!, candidate - 1) }, enabled = !disabled && candidate > 0) { Text("上一组") }
                    TextButton(onClick = { loadCandidate(brand!!, candidate + 1) }, enabled = !disabled && candidate + 1 < brand!!.entries.size, modifier = Modifier.testTag("next-candidate")) { Text("换下一组") }
                    if (preset == null && !working) TextButton(onClick = { loadCandidate(brand!!, candidate) }, enabled = !disabled) { Text("重试") }
                }
                if (candidate + 1 == brand!!.entries.size && pending == null) Text("已经是最后一组；都没有反应的话，请返回更换品牌。", style = MaterialTheme.typography.bodySmall)
                if (confirmed.isNotEmpty()) Text("换组会清除本组的试用记录。", style = MaterialTheme.typography.bodySmall)
            } else {
                OutlinedTextField(alias, { alias = it.take(40) }, label = { Text("给家电起个名字") }, supportingText = { Text("以后可以叫这个名字，让胖嘟使用已试好的按键") }, singleLine = true, enabled = !disabled, modifier = Modifier.fillMaxWidth().testTag("remote-name"))
                Text("已试好：${actions.filter { it.path in confirmed }.joinToString("、") { it.label }}", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (port.fullRemote) "允许胖嘟控制整套遥控器" else "允许胖嘟使用已试好的按键", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(allowAi, { allowAi = it }, enabled = !disabled, modifier = Modifier.testTag("allow-ai"))
                }
                Text(if (port.fullRemote) "保存完整方案的${preset?.commands?.size ?: 0}条可解码指令，自动生成温度、模式、风速和按键面板。抽样匹配不代表每个功能均已实测；手机仍需对准家电。" else "保存后，遥控器会出现在家电列表。手机仍需对准家电。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { run(saveCommit = true) {
                    val name = alias.trim()
                    require(existingNames.none { it.equals(name, true) }) { "已有同名家电，请换个名字，例如卧室空调。" }
                    val loaded = requireNotNull(preset)
                    if (port.fullRemote) {
                        check(port.saveComplete(loaded, confirmed, name, allowAi)) { "完整遥控器没有保存。" }
                        saved = true; output = "整套遥控器已保存。"
                        if (scope.isActive) onSaved(allowAi)
                        return@run
                    }
                    val deviceId = UUID.randomUUID().toString()
                    val draft = IrPairingPlanner.profile(loaded, confirmed, name)
                    val matched = loaded.commands.filter { it.path in confirmed }
                    val profile = IrProfileParser.parse(draft.copy(commands = draft.commands.mapIndexed { i, command ->
                        command.copy(id = "ir_${deviceId.replace("-", "")}_$i", name = "$name · ${actions.first { it.path == matched[i].path }.label}")
                    }).json().toString())
                    port.save(profile, IrPairedDevice(deviceId, name, kind.directory, brand!!.label, loaded.entry.code, profile.commands.map { it.id }.toSet(), System.currentTimeMillis()), allowAi)
                    saved = true; output = "遥控器已保存。"
                    if (scope.isActive) onSaved(allowAi)
                } }, enabled = !disabled && alias.isNotBlank() && confirmed.isNotEmpty(), modifier = Modifier.fillMaxWidth().testTag("save-remote")) { Text(if (allowAi) "保存并允许胖嘟使用" else "仅保存遥控器") }
                TextButton(onClick = { naming = false }, enabled = !disabled) { Text("返回继续试按键") }
            }
            TextButton(onClick = { brand = null; preset = null; confirmed = emptySet(); pending = null; naming = false; output = "" }, enabled = !disabled, modifier = Modifier.testTag("change-brand")) { Text("重新选择品牌") }
            TextButton(onClick = { details = !details }) { Text(if (details) "收起方案说明" else "方案说明") }
            if (details) Text("来源：SmartIR 社区码库（MIT）。当前方案 ${preset?.entry?.code ?: "读取中"}。试用载波为 38000 Hz；码包不提供实际频率，因此仍可能不匹配。保存后固定此方案快照，码库刷新不会自动替换。红外无法读取家电状态。", style = MaterialTheme.typography.bodySmall)
        }
        if (working) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!saving) TextButton(onClick = { job?.cancel() }) { Text("停止") }
        }
        if (output.isNotBlank()) Text(output, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("pairing-status"))
        Spacer(Modifier.height(12.dp))
    }
}
