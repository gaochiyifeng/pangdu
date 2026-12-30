package cn.pocket.assistant

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.usage.*
import cn.pocket.assistant.storage.readNBytesCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal interface PricingImportPort {
    suspend fun upstream(connection: Connection, models: Set<String>): PricingCatalog
    suspend fun reference(connection: Connection, models: Set<String>): PricingCatalog
    suspend fun apply(connectionId: String, rules: List<PriceRule>, replaceManual: Boolean): Boolean
}

internal fun List<SavedConnection>.pricingNames(): Map<String, String> {
    val labels = usageRelayLabels(associate { it.connection.usageRelay() to it.connection.name })
    return labels.mapKeys { it.key.connectionId }
}

@Composable
internal fun PricingSettingsScreen(connections: List<SavedConnection>, ledger: UsageLedger, onBack: () -> Unit) {
    val state by ledger.state.collectAsState()
    val context = LocalContext.current
    val defaults = remember(context) { DefaultPricingCatalog.get(context) }
    val defaultState by defaults.state.collectAsState()
    val scope = rememberCoroutineScope()
    var defaultCatalogs by remember { mutableStateOf<Map<String, PricingCatalog>>(emptyMap()) }
    suspend fun refreshDefaults(force: Boolean) {
        var forceNext = force
        for (record in connections.filter { it.ready && it.models.isNotEmpty() }) {
            ledger.prepareDefaultPrices(record.connection, record.models.map { it.id }.toSet(), forceNext)?.let {
                defaultCatalogs = defaultCatalogs + (record.connection.id to it)
            }
            forceNext = false
        }
    }
    LaunchedEffect(connections) {
        connections.filter { it.ready }.forEach { record -> defaults.cachedCatalog(record.connection, record.models.map { it.id }.toSet())?.let {
            defaultCatalogs = defaultCatalogs + (record.connection.id to it)
        } }
        refreshDefaults(false)
    }
    val port = remember(ledger) {
        object : PricingImportPort {
            private val client = PricingCatalogClient()
            override suspend fun upstream(connection: Connection, models: Set<String>) = client.fetchUpstreamOrReference(connection, models) { defaults.cachedCatalog(connection, models) }
            override suspend fun reference(connection: Connection, models: Set<String>) = client.fetchReference(connection, models)
            override suspend fun apply(connectionId: String, rules: List<PriceRule>, replaceManual: Boolean) = ledger.importPrices(connectionId, rules, replaceManual)
        }
    }
    PricingImportView(connections, state.prices, state.storageBlocked, port, onBack, defaultCatalogs, defaultState,
        onRefreshDefaults = { scope.launch { refreshDefaults(true) } })
}

@Composable
internal fun PricingImportView(connections: List<SavedConnection>, prices: List<PriceRule>, storageBlocked: Boolean = false, port: PricingImportPort, onBack: () -> Unit = {},
    defaultCatalogs: Map<String, PricingCatalog> = emptyMap(), defaultState: DefaultPricingState? = null, onRefreshDefaults: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val available = connections.filter { it.ready }
    val names = remember(available) { available.pricingNames() }
    var selectedId by remember { mutableStateOf(available.firstOrNull()?.connection?.id.orEmpty()) }
    var menu by remember { mutableStateOf(false) }
    var catalog by remember { mutableStateOf<PricingCatalog?>(null) }
    var selectedGroup by remember { mutableStateOf("") }
    var replaceManual by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var notice by remember { mutableStateOf("") }
    var fileTarget by remember { mutableStateOf<SavedConnection?>(null) }
    val selected = available.firstOrNull { it.connection.id == selectedId }
    val disabled = working || storageBlocked
    fun run(mutation: Boolean = false, action: suspend () -> Unit) {
        if (working || storageBlocked) return
        working = true; applying = mutation; notice = ""
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { notice = if (mutation) "已停止等待。保存可能已完成，请查看当前已保存价格。" else "已取消，旧价格保留。"; throw e }
            catch (e: Exception) { notice = e.message?.take(260) ?: "读取价格失败，旧价格保留。" }
            finally { working = false; applying = false }
        }
    }
    fun accept(value: PricingCatalog) {
        catalog = value; selectedGroup = value.groups.firstOrNull()?.id.orEmpty(); replaceManual = false; query = ""
        notice = if (value.groups.all { it.rules.isEmpty() }) "没有找到当前连接模型的可用价格。请先获取模型，或核对价格表中的模型 ID。" else "价格已读取。核对分组与单价后再应用。"
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = fileTarget
        fileTarget = null
        if (uri != null && target != null) run {
            check(selectedId == target.connection.id) { "连接已变化，请为当前连接重新选择价格文件。" }
            catalog = null
            val parsed = withContext(Dispatchers.IO) {
                val text = context.contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = input.readNBytesCompat(PricingCatalogParser.MAX_BYTES + 1)
                    require(bytes.size <= PricingCatalogParser.MAX_BYTES) { "价格文件超过 8 MB，请使用仅含模型价格的 JSON。" }
                    String(bytes, Charsets.UTF_8)
                } ?: error("无法读取价格文件。")
                PricingCatalogParser.parse(text, target.connection, target.models.map { it.id }.toSet(), "本地导入价格表")
            }
            accept(parsed)
        }
    }
    DisposableEffect(port) { onDispose { job?.cancel() } }
    LaunchedEffect(available.map { it.connection.id }) {
        if (available.none { it.connection.id == selectedId }) {
            job?.cancel(); selectedId = available.firstOrNull()?.connection?.id.orEmpty(); catalog = null
        }
    }
    val group = catalog?.groups?.firstOrNull { it.id == selectedGroup }
    fun back() {
        if (working && !applying) job?.cancel()
        if (catalog != null) { catalog = null; notice = "" } else onBack()
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = ::back) { Text(if (catalog != null) "‹ 返回价格设置" else "‹ 返回用量与费用") }
        Text("模型价格", style = MaterialTheme.typography.titleLarge)
        Text("支持型号自动使用参考价，默认以人民币展示，无需手填。原币、汇率、来源和缺项假设均可核对。", style = MaterialTheme.typography.bodySmall)
        if (storageBlocked) Text("本机账本暂不可写，旧数据已保留。", color = MaterialTheme.colorScheme.error)
        if (available.isEmpty()) Text("先在 API 设置中连接并测试模型，再来导入对应价格。", style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = !disabled && available.isNotEmpty(), modifier = Modifier.testTag("pricing-connection")) { Text(names[selectedId] ?: "选择已连接的中转站") }
            DropdownMenu(menu, { menu = false }, modifier = Modifier.heightIn(max = 260.dp)) {
                available.forEach { item -> DropdownMenuItem(text = { Text(names[item.connection.id] ?: item.connection.name) }, onClick = {
                    if (!working) { selectedId = item.connection.id; catalog = null; selectedGroup = ""; notice = ""; query = "" }
                    menu = false
                }) }
            }
        }
        if (defaultState != null) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("sub2api 默认目录 · 已启用", style = MaterialTheme.typography.titleSmall)
                    Text("参考价 × 1；商家规则可用时优先。旧规则无法估价时另用内置参考，保留原规则原因。", style = MaterialTheme.typography.bodySmall)
                    Text("人民币参考汇率：${ReferenceExchangeRate.BUNDLED.date} · 1 USD ≈ ${ReferenceExchangeRate.BUNDLED.usdToCny.stripTrailingZeros().toPlainString()} CNY", style = MaterialTheme.typography.labelSmall)
                    Text(if (defaultState.bundled) "内置快照 · 2026-11-07 · 联网后自动刷新" else defaultState.fetchedAt?.let { "更新：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(it))}" } ?: "正在载入内置参考价", style = MaterialTheme.typography.bodySmall)
                    defaultState.warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    if (defaultState.fetching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (onRefreshDefaults != null) TextButton(onClick = onRefreshDefaults, enabled = !defaultState.fetching && available.isNotEmpty()) { Text("立即更新默认目录") }
                    val automaticRules = defaultCatalogs[selectedId]?.groups?.flatMap { it.rules }.orEmpty()
                    Text("当前连接精确匹配 ${automaticRules.size} 个目录型号。", style = MaterialTheme.typography.bodySmall)
                    if (automaticRules.isNotEmpty() && catalog == null) PricingRulesList(automaticRules, query, { query = it }, selected?.connection)
                }
            }
            Text("高级 · 商家价格覆盖与文件导入", style = MaterialTheme.typography.titleMedium)
        }
        Button(onClick = { selected?.let { target -> run {
            catalog = null; accept(port.upstream(target.connection, target.models.map { it.id }.toSet()))
        } } }, enabled = !disabled && selected != null, modifier = Modifier.fillMaxWidth().testTag("fetch-upstream-pricing")) { Text("获取中转站价格") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { selected?.let { target -> run {
                catalog = null; accept(port.reference(target.connection, target.models.map { it.id }.toSet()))
            } } }, enabled = !disabled && selected != null, modifier = Modifier.weight(1f).testTag("fetch-reference-pricing")) { Text("获取参考价") }
            OutlinedButton(onClick = { fileTarget = selected; importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, enabled = !disabled && selected != null, modifier = Modifier.weight(1f).testTag("import-price-json")) { Text("导入价格 JSON") }
        }
        Text("商家关闭公开模型广场或要求登录时，自动沿用内置参考价。分组和个人倍率未验证时，不把公开价当作实际扣款。", style = MaterialTheme.typography.bodySmall)
        if (working) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (applying) Text("正在保存价格…", style = MaterialTheme.typography.bodySmall)
            else TextButton(onClick = { job?.cancel() }) { Text("取消读取") }
        }
        catalog?.let { source ->
            HorizontalDivider()
            Text(source.sourceLabel, style = MaterialTheme.typography.titleSmall)
            if (source.groups.size > 1) {
                Text("选择当前 API 使用的分组", style = MaterialTheme.typography.bodySmall)
                Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                    source.groups.forEach { candidate -> FilterChip(selectedGroup == candidate.id, {
                        if (!working) { selectedGroup = candidate.id; query = "" }
                    }, enabled = !disabled, label = { Text("${candidate.label} · ${candidate.rules.size} 个模型") }, modifier = Modifier.testTag("pricing-group-${candidate.id}")) }
                }
            }
            source.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (source.skipped > 0) Text("${source.skipped} 个条目未匹配或缺少可用价格，未导入。", style = MaterialTheme.typography.bodySmall)
            group?.let { chosen ->
                Text("${chosen.label} · 匹配 ${chosen.rules.size} 个模型", style = MaterialTheme.typography.titleSmall)
                chosen.multiplier?.let { Text("此组倍率 ${it.stripTrailingZeros().toPlainString()}，下方单价已包含，不会重复相乘。", style = MaterialTheme.typography.bodySmall) }
                chosen.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                PricingRulesList(chosen.rules, query, { query = it })
                if (chosen.rules.isNotEmpty() && chosen.rules.all { it.sourceKind == "sub2api_default" }) Text("此参考目录已自动生效，不需要再次应用；无法匹配的型号不会猜价。", style = MaterialTheme.typography.bodySmall)
                if (chosen.rules.isNotEmpty() && chosen.rules.any { it.sourceKind != "sub2api_default" }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("覆盖同模型的手动价格", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(replaceManual, { replaceManual = it }, enabled = !disabled, modifier = Modifier.testTag("pricing-replace-manual"))
                    }
                    Text("只更新当前连接匹配模型的价格；默认保留手动价。应用后影响新请求，上游明确报告费用时仍优先显示上游金额。", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { selected?.let { target -> run(mutation = true) {
                        check(chosen.rules.all { it.connectionScope == PriceScope.forConnection(target.connection) }) { "连接已变化，请重新读取价格。" }
                        notice = if (port.apply(target.connection.id, chosen.rules, replaceManual)) "价格已应用。之后的新请求使用新价格，历史费用未改动。" else "未应用新价格。请检查账本状态，或是否全部被手动价格保护。"
                    } } }, enabled = !disabled && selected != null, modifier = Modifier.fillMaxWidth().testTag("apply-prices")) { Text("应用这组价格") }
                }
            }
        }
        if (notice.isNotBlank()) Text(notice, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("pricing-notice"))
        val stored = prices.filter { it.connectionId == selectedId }
        if (stored.isNotEmpty() && catalog == null) {
            HorizontalDivider(); Text("当前已保存价格", style = MaterialTheme.typography.titleMedium)
            PricingRulesList(stored, query, { query = it }, selected?.connection)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PricingRulesList(rules: List<PriceRule>, query: String, onQuery: (String) -> Unit, connection: Connection? = null) {
    OutlinedTextField(query, onQuery, label = { Text("搜索模型价格") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("price-model-search"))
    Text("单位：每百万 Token；输入 / 输出 / 缓存读 / 缓存写", style = MaterialTheme.typography.bodySmall)
    val shown = rules.filter { query.isBlank() || it.modelId.orEmpty().contains(query, true) }
    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.take(50).forEach { price ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(price.modelId ?: "连接默认价", style = MaterialTheme.typography.titleSmall)
                    Text(listOf(price.inputPerMillion,price.outputPerMillion,price.cacheReadPerMillion,price.cacheWritePerMillion).joinToString(" / ") { value -> value?.let { CnyDisplay.money(Money(it,price.currency)) } ?: "未提供" }, style = MaterialTheme.typography.bodyMedium)
                    Text("原币：${price.inputPerMillion.stripTrailingZeros().toPlainString()} / ${price.outputPerMillion.stripTrailingZeros().toPlainString()} / ${price.cacheReadPerMillion?.stripTrailingZeros()?.toPlainString() ?: "未提供"} / ${price.cacheWritePerMillion?.stripTrailingZeros()?.toPlainString() ?: "未提供"} ${price.currency}", style = MaterialTheme.typography.labelSmall)
                    Text(priceProvenance(price), style = MaterialTheme.typography.bodySmall)
                    if (price.conditionalPricing != null && price.estimationUnavailableReason == null) Text("按请求条件计算缓存、上下文与档位", style = MaterialTheme.typography.labelSmall)
                    price.estimationUnavailableReason?.let { Text("仅展示参考：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    if (price.connectionScope != null && connection != null && price.connectionScope != PriceScope.forConnection(connection)) Text("连接地址或 Key 已改变，请重新同步；此价不参与新请求估算。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    if (price.sourceKind == "manual" && price.connectionScope == null) Text("旧版手动价格仍按连接 ID 生效。核对后重新保存，可绑定当前地址和 Key。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (shown.size > 50) Text("匹配 ${shown.size} 个，先展示 50 个；输入模型名称继续查找。", style = MaterialTheme.typography.bodySmall)
}

internal fun priceProvenance(price: PriceRule): String {
    fun stamp(value: Long?) = value?.takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(it)) } ?: "未提供"
    return "来源：${price.sourceLabel}\n获取时间：${stamp(price.importedAt)} · 源更新时间：${stamp(price.sourceUpdatedAt)}" +
        (price.multiplierBasis?.let { "\n倍率：${price.appliedMultiplier?.stripTrailingZeros()?.toPlainString() ?: "未知"} · $it" } ?: "") +
        (price.billingModelId?.let { "\n计费型号：$it · ${price.modelMappingSource.orEmpty()}" } ?: "") +
        (if (price.cacheWriteSemantics == "not_separately_billed") "\n缓存语义：DeepSeek 未命中按普通输入计费，不另收缓存创建费。" else "") +
        (price.sourceUrl?.let { "\n目录：$it" } ?: "")
}
