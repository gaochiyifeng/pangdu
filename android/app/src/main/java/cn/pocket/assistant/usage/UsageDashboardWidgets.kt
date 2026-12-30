package cn.pocket.assistant.usage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@Composable
internal fun UsageFilterPanel(state: UsageLedgerState, names: Map<String, String>, currentConversationId: String? = null): UsageDashboard {
    val chat = currentConversationId?.takeIf { it.isNotBlank() }
    var currentOnly by rememberSaveable(chat) { mutableStateOf(chat != null) }
    val conversationId = chat.takeIf { currentOnly }
    var connection by rememberSaveable(conversationId) { mutableStateOf<UsageRelay?>(null) }
    var model by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    var period by rememberSaveable { mutableStateOf("全部") }
    var from by rememberSaveable { mutableStateOf("") }
    var through by rememberSaveable { mutableStateOf("") }
    var connectionsOpen by remember { mutableStateOf(false) }
    var modelsOpen by remember { mutableStateOf(false) }
    val choices = remember(state, conversationId, names) { state.choices(conversationId, names) }
    val selected = connection?.takeIf { it in choices.labels }
    val models = remember(choices, selected) {
        choices.models.filterKeys { selected == null || it == selected }.values.flatten().distinct().sorted()
    }
    val selectedModel = model?.takeIf { it in models }
    if (chat != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(currentOnly, { currentOnly = true }, label = { Text("当前聊天") }, modifier = Modifier.testTag("usage-current-chat"))
        FilterChip(!currentOnly, { currentOnly = false }, label = { Text("全部请求") }, modifier = Modifier.testTag("usage-all-chats"))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { connectionsOpen = true }, modifier = Modifier.fillMaxWidth().testTag("usage-relay")) { Text(selected?.let { choices.labels[it] } ?: "全部中转站", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            DropdownMenu(connectionsOpen, { connectionsOpen = false }, modifier = Modifier.heightIn(max = 300.dp)) {
                DropdownMenuItem(text = { Text("全部中转站") }, onClick = { connection = null; model = null; connectionsOpen = false })
                choices.labels.forEach { (id, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { connection = id; model = null; connectionsOpen = false }) }
            }
        }
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { modelsOpen = true }, modifier = Modifier.fillMaxWidth().testTag("usage-model")) { Text(selectedModel ?: "全部模型", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            DropdownMenu(modelsOpen, { modelsOpen = false }, modifier = Modifier.heightIn(max = 300.dp)) {
                DropdownMenuItem(text = { Text("全部模型") }, onClick = { model = null; modelsOpen = false })
                models.forEach { id -> DropdownMenuItem(text = { Text(id) }, onClick = { model = id; modelsOpen = false }) }
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("全部", "今天", "7天", "30天", "自定").forEach { value -> FilterChip(period == value, { period = value }, label = { Text(value) }) }
    }
    val zone = ZoneId.systemDefault(); val today = LocalDate.now(zone)
    val start = when (period) { "今天" -> today; "7天" -> today.minusDays(6); "30天" -> today.minusDays(29); "自定" -> runCatching { LocalDate.parse(from) }.getOrNull(); else -> null }
    val end = if (period == "自定") runCatching { LocalDate.parse(through) }.getOrNull() else today
    val invalid = period == "自定" && (start == null || end == null || end < start)
    if (period == "自定") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(from, { from = it.take(10) }, label = { Text("开始日期") }, placeholder = { Text("YYYY-MM-DD") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(through, { through = it.take(10) }, label = { Text("结束日期") }, placeholder = { Text("YYYY-MM-DD") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        if (invalid) Text("请填写有效起止日期，例如 2026-11-01。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    val filter = UsageFilter(modelId = selectedModel, relay = selected, conversationId = conversationId,
        startInclusive = if (invalid) Long.MAX_VALUE else start?.atStartOfDay(zone)?.toInstant()?.toEpochMilli(),
        endExclusive = if (period == "全部" || invalid) null else end?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli())
    return remember(state, filter, zone, choices) { UsageAnalytics.dashboard(state, filter, zone).copy(relayLabels = choices.labels) }
}

@Composable
internal fun UsageDashboardCards(data: UsageDashboard) {
    val summary = data.summary
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SummaryCard("请求次数", summary.requests.toString(), if (data.currentConversationOnly) "本聊天 · 含工具轮次" else "含模型测试与工具轮次", Modifier.weight(1f))
            SummaryCard("Token", if (summary.requests == 0 || summary.total.unknownRequests == summary.requests) "—" else compact(summary.total.known),
                if (summary.total.unknownRequests > 0) "${summary.total.unknownRequests} 次用量未知" else "输入与输出合计", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SummaryCard("人民币参考费用", CnyDisplay.summary(summary), if (summary.unknownCostRequests > 0) "${summary.unknownCostRequests} 次待核对" else if (summary.partialCostRequests > 0) "${summary.partialCostRequests} 次含明确估算假设" else "参考换算 · 非商家实扣", Modifier.weight(1f))
            SummaryCard("平均请求耗时", data.averageElapsedMillis?.let { String.format(Locale.ROOT, "%.1f 秒", it / 1000.0) } ?: "—",
                "${data.measuredRequests} 次有耗时记录", Modifier.weight(1f))
        }
    }
    if (data.undatedTrendRequests > 0) Text("${data.undatedTrendRequests} 次归档无法定位日期", style = MaterialTheme.typography.bodySmall)
    if (data.excludedArchiveRequests > 0) Text("${data.excludedArchiveRequests} 次归档无法匹配筛选", style = MaterialTheme.typography.bodySmall)
    if (data.unassignedConversationRequests > 0) Text("${data.unassignedConversationRequests} 次无聊天归属的请求未计入，可在全部请求中查看。", style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun UsageCostBreakdown(data: UsageDashboard) {
    if (data.summary.requests == 0) {
        Text("当前筛选范围内暂无请求。", style = MaterialTheme.typography.bodySmall)
        return
    }
    val groups = data.relayModels
    var limit by remember(groups) { mutableIntStateOf(4) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("usage-cost-sources")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("费用来源", style = MaterialTheme.typography.titleSmall)
            CnyDisplay.sources(data.summary).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            Text("上游报告为接口返回金额，实际扣款请核对商家账单。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (data.summary.incompleteRequests > 0) Text("${data.summary.incompleteRequests} 次未完成 · 可能已计费", style = MaterialTheme.typography.bodySmall)
            if (data.includedArchiveRequests > 0) Text("含 ${data.includedArchiveRequests} 次归档请求", style = MaterialTheme.typography.bodySmall)
            groups.take(limit).forEach { row ->
                HorizontalDivider()
                val label = data.relayLabels[row.relay] ?: row.connectionName
                Text("$label · ${row.modelId}", style = MaterialTheme.typography.labelLarge)
                val tokens = row.summary.total
                val tokenText = when (tokens.unknownRequests) {
                    row.summary.requests -> "Token 未知"
                    0 -> "${tokens.known} Token"
                    else -> "已知 ${tokens.known} Token"
                }
                Text("${row.summary.requests} 次 · $tokenText · ${CnyDisplay.summary(row.summary)}", style = MaterialTheme.typography.bodySmall)
                if (groups.size > 1) Text(CnyDisplay.sources(row.summary).joinToString("\n"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (groups.size > limit) TextButton(onClick = { limit += 8 }) { Text("更多中转站与模型 · 剩余 ${groups.size - limit} 组") }
        }
    }
}

@Composable
private fun SummaryCard(title: String, value: String, caption: String, modifier: Modifier) {
    OutlinedCard(modifier) {
        Column(Modifier.padding(12.dp).heightIn(min = 100.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium)
            Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun UsageDashboardCharts(data: UsageDashboard) {
    val primary = MaterialTheme.colorScheme.primary
    val muted = MaterialTheme.colorScheme.outlineVariant
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("每日请求趋势", style = MaterialTheme.typography.titleSmall)
            val days = data.days.takeLast(14)
            if (days.isEmpty()) Text("还没有可绘制的日期记录。", style = MaterialTheme.typography.bodySmall)
            else {
                val max = days.maxOf { it.summary.requests }.coerceAtLeast(1)
                Canvas(Modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = days.joinToString("；") { "${it.date}：${it.summary.requests} 次请求" } }) {
                    drawLine(muted, Offset(0f, size.height - 2.dp.toPx()), Offset(size.width, size.height - 2.dp.toPx()), 1.dp.toPx())
                    val step = size.width / days.size
                    days.forEachIndexed { i, day ->
                        val height = (size.height - 12.dp.toPx()) * day.summary.requests / max
                        drawRoundRect(primary, Offset(i * step + step * .2f, size.height - height - 2.dp.toPx()), Size(step * .6f, height), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(days.first().date.toString(), style = MaterialTheme.typography.labelSmall)
                    Text("峰值 $max 次", style = MaterialTheme.typography.labelSmall)
                    Text(days.last().date.toString(), style = MaterialTheme.typography.labelSmall)
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    days.forEach { Text("${it.date.monthValue}/${it.date.dayOfMonth} · ${it.summary.requests}次", style = MaterialTheme.typography.labelSmall) }
                }
                if (data.days.size > 14) Text("图表显示最近 14 个有记录的日期。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val colors = listOf(primary, MaterialTheme.colorScheme.secondary, Color(0xFF2D8C9A), Color(0xFFC27845), Color(0xFF7D8A43), muted)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("模型请求分布", style = MaterialTheme.typography.titleSmall)
            if (data.models.isEmpty()) Text("暂无模型调用记录。", style = MaterialTheme.typography.bodySmall)
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(112.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize().semantics { contentDescription = data.models.joinToString("；") { "${it.label}：${it.requests} 次" } }) {
                        val stroke = 16.dp.toPx(); var startAngle = -90f
                        val total = data.models.sumOf { it.requests }.coerceAtLeast(1)
                        data.models.forEachIndexed { i, slice ->
                            val sweep = slice.requests * 360f / total
                            drawArc(colors[i % colors.size], startAngle, sweep, false, Offset(stroke / 2, stroke / 2), Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = StrokeCap.Butt))
                            startAngle += sweep
                        }
                    }
                    Text("${data.summary.requests} 次", style = MaterialTheme.typography.labelLarge)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data.models.forEachIndexed { i, item ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(7.dp).background(colors[i % colors.size]))
                            Text("${item.label} · ${item.requests}", style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** Compact input-area status. Only attributed requests are included; older unassigned rows are not guessed. */
@Composable
fun ConversationUsageSummary(conversationId: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val ledger = remember(context) { UsageLedger.get(context) }
    val state by ledger.state.collectAsState()
    LaunchedEffect(ledger) { ledger.refresh() }
    val summary = remember(state, conversationId) { UsageAnalytics.dashboard(state, UsageFilter(conversationId = conversationId)) }
    val cost = CnyDisplay.summary(summary.summary)
    val tokens = if (summary.summary.requests == 0 || summary.summary.total.unknownRequests == summary.summary.requests) "Token 未知"
        else "${if (summary.summary.total.unknownRequests > 0) "已知 " else ""}${compact(summary.summary.total.known)} Token"
    val knownCost = cost
    Text("$tokens · $knownCost", modifier = modifier, style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private fun compact(value: Long): String = when { value >= 1_000_000 -> String.format(Locale.ROOT, "%.2fM", value / 1_000_000.0); value >= 10_000 -> String.format(Locale.ROOT, "%.1fk", value / 1000.0); else -> value.toString() }
