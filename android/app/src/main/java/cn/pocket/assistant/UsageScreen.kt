package cn.pocket.assistant

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.usage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun UsageScreen(currentConversationId: String? = null) {
    val context = LocalContext.current
    val ledger = remember { UsageLedger.get(context) }
    val state by ledger.state.collectAsState()
    val scope = rememberCoroutineScope()
    var connections by remember { mutableStateOf<List<SavedConnection>>(emptyList()) }
    var editPrice by remember { mutableStateOf(false) }
    var connectionId by remember { mutableStateOf("") }
    var modelId by remember { mutableStateOf("") }
    var currency by remember { mutableStateOf("CNY") }
    var input by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var read by remember { mutableStateOf("") }
    var write by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<UsageEntry?>(null) }
    var importPrices by remember { mutableStateOf(false) }
    var pricingExpanded by remember { mutableStateOf(false) }
    var explanationExpanded by remember { mutableStateOf(false) }
    var recordsExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        ledger.refresh()
        connections = withContext(Dispatchers.IO) {
            runCatching {
                val saved = SecureStore(context).load()
                saved.connections.sortedByDescending { it.connection.id == saved.selectedConnection }
            }.getOrDefault(emptyList())
        }
        connectionId = connections.firstOrNull()?.connection?.id.orEmpty()
    }
    val savedScopes = remember(connections) { connections.associate { it.connection.id to PriceScope.forConnection(it.connection) } }
    fun setForm(connection: String, model: String?) {
        connectionId = connection; modelId = model.orEmpty()
        val price = state.prices.firstOrNull { it.connectionId == connection && it.modelId == model &&
            (it.connectionScope == savedScopes[connection] || (it.connectionScope == null && it.sourceKind == "manual")) }
        currency = price?.currency ?: "CNY"; input = price?.inputPerMillion?.toPlainString().orEmpty(); output = price?.outputPerMillion?.toPlainString().orEmpty()
        read = price?.cacheReadPerMillion?.toPlainString().orEmpty(); write = price?.cacheWritePerMillion?.toPlainString().orEmpty(); editPrice = true
    }
    fun decimal(value: String): BigDecimal = value.trim().let {
        require(it.matches(Regex("(?:0|[1-9][0-9]*)(?:\\.[0-9]{1,12})?"))) { "价格填写非负十进制数，最多 12 位小数。" }
        BigDecimal(it)
    }
    val savedNames = remember(connections) { connections.pricingNames() }
    BackHandler(enabled = editPrice && !importPrices) { editPrice = false }
    if (importPrices) {
        BackHandler { importPrices = false }
        PricingSettingsScreen(connections, ledger) { importPrices = false }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("用量与费用",style=MaterialTheme.typography.titleLarge)
            TextButton(onClick = { explanationExpanded = !explanationExpanded }) { Text(if (explanationExpanded) "收起说明" else "统计说明") }
        }
        Text("人民币参考 · 自动匹配价格 · 不等同商家实扣", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.warning?.let { Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall) }
        state.reassessmentWarning?.let { Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall) }
        if (!state.loaded) Text("正在读取本机账本…")
        else if (state.entries.isEmpty()&&state.archives.isEmpty()) Text(if(state.storageBlocked) "账本暂不可用。" else "暂无请求记录",style=MaterialTheme.typography.bodyMedium)
        val dashboard = UsageFilterPanel(state, savedNames, currentConversationId)
        UsageDashboardCards(dashboard)
        if (state.loaded && !state.storageBlocked && (state.entries.isNotEmpty() || state.archives.isNotEmpty())) UsageCostBreakdown(dashboard)
        if (explanationExpanded) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅记录胖嘟发出的请求，包含 API 测试和工具循环每轮调用。无法推算其他客户端用量、商家到账余额或完整账单；超时、取消也可能已计费。",style=MaterialTheme.typography.bodySmall)
                    Text("支持型号自动采用 sub2api 参考价；人民币使用 ${ReferenceExchangeRate.BUNDLED.date} ECB 参考汇率，原币保留。未知费用不计零，不用字符数推算 Token。部分参考金额含明确假设，详情可查看。", style=MaterialTheme.typography.bodySmall)
                    Text("历史未知记录可按当前目录新增补估记录；原始 usage、请求时价格和原费用保持不变。只对已有真实用量补估，无法还原已丢失的分项。", style=MaterialTheme.typography.bodySmall)
                    Text("每日趋势统计真实明细与按日归档。缺少日期或因时区变化跨日的汇总不分摊到历史日期；无法完整匹配日期范围的归档不计入该次筛选。", style=MaterialTheme.typography.bodySmall)
                    if (dashboard.includedArchiveRequests > 0) Text("本次统计包含 ${dashboard.includedArchiveRequests} 次归档请求，有日期和归属的记录继续计入对应趋势与会话。", style=MaterialTheme.typography.bodySmall)
                    Text("当前聊天只统计明确归属的请求。切换中转站或模型后，按发送时的连接和请求模型分别记账。上游返回的模型可在明细中核对。API 测试和无聊天归属的旧记录计入全部请求。", style=MaterialTheme.typography.bodySmall)
                }
            }
        }
        UsageDashboardCharts(dashboard)
        HorizontalDivider()
        TextButton(onClick = { pricingExpanded = !pricingExpanded; if (!pricingExpanded) editPrice = false }) { Text(if (pricingExpanded) "收起价格管理" else "价格管理") }
        if (pricingExpanded) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick={importPrices=true}) { Text("自动价格 / 来源") }
            TextButton(onClick={editPrice=!editPrice}) { Text(if(editPrice) "收起高级设置" else "高级手动覆盖") }
        }
        if (pricingExpanded) TextButton(onClick = { scope.launch { notice = "新增 ${ledger.reestimateHistory()} 条历史补估；原始账本未改写。" } }) { Text("补估历史未知费用") }
        if (pricingExpanded && notice.isNotBlank()) Text(notice,style=MaterialTheme.typography.bodySmall)
        if(pricingExpanded && editPrice) {
            Text("按连接设置默认价，或为精确模型 ID 设置覆盖价格。单价单位为每百万 Token。新规则绑定当前连接的地址和 Key，变更后需重新设置。",style=MaterialTheme.typography.bodySmall)
            Box {
                OutlinedButton(onClick={menu=true},enabled=savedNames.isNotEmpty()) { Text(savedNames[connectionId] ?: "选择 API 连接") }
                DropdownMenu(menu,{menu=false},modifier=Modifier.heightIn(max=260.dp)) {
                    savedNames.forEach { (id,name) -> DropdownMenuItem(text={Text(name)},onClick={setForm(id,null);menu=false}) }
                }
            }
            OutlinedTextField(modelId,{modelId=it},label={Text("精确模型 ID（留空为此连接默认）")},singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(currency,{currency=it.uppercase(Locale.ROOT)},label={Text("币种，例如 CNY 或 USD")},singleLine=true,modifier=Modifier.fillMaxWidth())
            PriceField("普通输入 / 百万",input,{input=it})
            PriceField("输出（含推理）/ 百万",output,{output=it})
            PriceField("缓存读取 / 百万（留空按普通输入价）",read,{read=it})
            PriceField("缓存写入 / 百万（留空按普通输入价）",write,{write=it})
            Text("不填默认价格。缓存价留空代表按统一输入价估算；若你填了不同缓存价，而上游缺少对应分项，费用显示未知。单一缓存写入价不区分 TTL；储存时间、阶梯、工具费等需核对商家账单。",style=MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(onClick={
                    scope.launch {
                        saving=true
                        try {
                            val price=PriceRule(connectionId,modelId.trim().takeIf{it.isNotEmpty()},currency.trim(),decimal(input),decimal(output),
                                read.takeIf{it.isNotBlank()}?.let(::decimal),write.takeIf{it.isNotBlank()}?.let(::decimal), importedAt=System.currentTimeMillis(),
                                connectionScope = requireNotNull(savedScopes[connectionId]) { "请选择已保存的连接。" })
                            notice=if(ledger.setPrice(price)) "已保存，只影响之后开始的请求。" else "单价未保存，请查看账本警告。"
                        } catch(e:Exception) { notice=e.message ?: "单价格式不正确。" }
                        finally { saving=false }
                    }
                },enabled=!saving&&!state.storageBlocked&&connectionId in savedScopes) { Text("保存单价") }
                TextButton(onClick={scope.launch{notice=if(ledger.removePrice(connectionId,modelId.trim().takeIf{it.isNotEmpty()}))"已移除此条价格，不改历史记录。" else "移除失败。"}},enabled=!saving&&!state.storageBlocked) { Text("移除此规则") }
            }
            state.prices.forEach { p ->
                val status = when {
                    p.connectionId !in savedScopes -> " · 连接已移除"
                    p.sourceKind == "manual" && p.connectionScope == null -> " · 旧规则未绑定地址和 Key"
                    p.connectionScope != savedScopes[p.connectionId] -> " · 已失效"
                    else -> ""
                }
                TextButton(onClick={setForm(p.connectionId,p.modelId)}) { Text("${savedNames[p.connectionId] ?: p.connectionId} · ${p.modelId ?: "默认模型价格"} · ${p.currency}$status") }
            }
        }
        TextButton(onClick = { recordsExpanded = !recordsExpanded }) { Text("${if (recordsExpanded) "收起" else "展开"}请求明细 · ${dashboard.entries.size} 条") }
        if (recordsExpanded) dashboard.entries.asReversed().take(50).forEach { entry ->
            OutlinedCard(onClick = { details = entry }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("${dashboard.relayLabels[entry.ticket.relay] ?: entry.ticket.connectionName} · ${entry.ticket.modelId}", style = MaterialTheme.typography.labelLarge)
                    entry.usage.reportedModel?.takeIf { it != entry.ticket.modelId }?.let { Text("上游返回模型 · $it", style = MaterialTheme.typography.bodySmall) }
                    Text("${time(entry.ticket.startedAt)} · ${usagePurposeLabel(entry.ticket.purpose)}", style = MaterialTheme.typography.bodySmall)
                    Text("${entry.usage.totalTokens?.let { "$it token" } ?: "Token 未知"} · ${costLabel(entry.cost.kind)} ${CnyDisplay.assessment(entry.cost)}", style = MaterialTheme.typography.bodySmall)
                    if (state.reassessments.any { it.entryId == entry.ticket.id }) Text("含历史补估 · 原记录保留",style=MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (recordsExpanded && dashboard.entries.size > 50) Text("显示最近 50 条，图表汇总当前筛选范围的明细与归档。", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(20.dp))
    }
    details?.let { e ->
        AlertDialog(onDismissRequest={details=null},confirmButton={TextButton(onClick={details=null}){Text("关闭")}},title={Text("请求来源与计费依据")},text={
            SelectionContainer {
                Column(Modifier.heightIn(max=450.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("${e.ticket.connectionName}\n${e.ticket.endpointOrigin}\n${e.ticket.modelId}\n${time(e.ticket.startedAt)}\n请求 ID：${e.ticket.id}\n用途：${usagePurposeLabel(e.ticket.purpose)}\n结果：${e.outcome}",style=MaterialTheme.typography.bodySmall)
                    Text("用量来源：${e.usage.source}\n上游响应 ID：${e.usage.responseId ?: "未提供"}\n上游模型：${e.usage.reportedModel ?: "未提供"}",style=MaterialTheme.typography.bodySmall)
                    Text("耗时：${e.elapsedMillis?.let { "${it / 1000.0} 秒" } ?: "历史记录未提供"}\n会话：${e.ticket.conversationId ?: "历史记录未归属"}\n任务：${e.ticket.taskId ?: "未提供"}", style=MaterialTheme.typography.bodySmall)
                    Text("${costLabel(e.cost.kind)}：${CnyDisplay.assessment(e.cost)}\n${e.cost.note}",style=MaterialTheme.typography.bodySmall)
                    e.cost.money?.let { Text(CnyDisplay.exchangeDetails(it),style=MaterialTheme.typography.bodySmall) }
                    state.reassessments.filter { it.entryId == e.ticket.id }.maxByOrNull { it.calculatedAt }?.let { revision ->
                        Text("补估时间：${time(revision.calculatedAt)} · ${revision.calculatorVersion}\n原始记录：${revision.originalCost.note}\n用量校验：${revision.usageFingerprint}\n补估价格：${priceProvenance(revision.price)}",style=MaterialTheme.typography.bodySmall)
                    }
                    e.ticket.priceSnapshot?.let { p -> Text("请求时价格 / 百万：输入 ${p.inputPerMillion.toPlainString()}，输出 ${p.outputPerMillion.toPlainString()}，缓存读 ${p.cacheReadPerMillion?.toPlainString() ?: if(p.sourceKind == "manual") "同输入" else "未知"}，缓存写 ${p.cacheWritePerMillion?.toPlainString() ?: if(p.sourceKind == "manual") "同输入" else "未知"} ${p.currency}",style=MaterialTheme.typography.bodySmall) }
                    e.ticket.priceSnapshot?.let { Text(priceProvenance(it), style=MaterialTheme.typography.bodySmall) }
                    e.ticket.referencePriceSnapshot?.let { Text("备用参考价（原规则不能估价时使用）：\n${priceProvenance(it)}", style=MaterialTheme.typography.bodySmall) }
                    Text(e.usage.evidence.entries.joinToString("\n"){"${it.key} = ${it.value}"}.ifEmpty{"未获得用量字段。"},style=MaterialTheme.typography.bodySmall)
                    Text(e.usage.notes.joinToString("\n"),style=MaterialTheme.typography.bodySmall)
                }
            }
        })
    }
}

@Composable private fun PriceField(label:String,value:String,onChange:(String)->Unit) {
    OutlinedTextField(value,onChange,label={Text(label)},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
}
private fun time(ms:Long):String=SimpleDateFormat("MM-dd HH:mm:ss",Locale.CHINA).format(Date(ms))
private fun costLabel(kind:String)=when(kind){"upstream"->"上游报告";"estimated"->"本地估算";else->"费用"}
private fun usagePurposeLabel(purpose:String)=when(purpose){"api_test"->"API 测试";"context_summary"->"上下文摘要";"agent_analysis"->"任务分析";"chat"->"聊天/工具轮次";else->purpose.ifBlank{"其他模型请求"}}
