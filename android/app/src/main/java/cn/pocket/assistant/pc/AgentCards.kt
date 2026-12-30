package cn.pocket.assistant.pc

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** No placeholder before the first tool call. New updates never force open a collapsed card. */
@Composable
internal fun AgentTimeline(events: List<AgentEvent>) {
    if (events.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    val newest = events.last()
    OutlinedCard(Modifier.fillMaxWidth().testTag("agent-timeline")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("agent-timeline-toggle")
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("工具记录 · ${events.size}", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f))
            Text(newest.statusLabel, style = MaterialTheme.typography.labelMedium,
                color = eventColor(newest))
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                if (expanded) "收起工具记录" else "展开工具记录")
        }
        if (expanded) {
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp).testTag("agent-events")) {
                itemsIndexed(events.asReversed()) { index, event ->
                    val isOpen = selected == event.id
                    key(event.id) {
                        Row(
                            Modifier.fillMaxWidth().testTag("agent-tool-$index")
                                .semantics { stateDescription = if (isOpen) "已展开" else "已收起" }
                                .clickable(role = Role.Button) { selected = if (isOpen) null else event.id }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(agentDisplayText(event.title.take(400)).ifBlank { "工具调用" },
                                    maxLines = if (isOpen) Int.MAX_VALUE else 2,
                                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(if (event.hasDiff) "文件差异" else "执行详情",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall)
                            }
                            Text(event.statusLabel, style = MaterialTheme.typography.labelMedium,
                                color = eventColor(event))
                            Icon(if (isOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                if (isOpen) "收起详情" else "展开详情", Modifier.size(18.dp))
                        }
                        if (isOpen) {
                            Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                if (event.path.isNotBlank()) SelectionContainer {
                                    Text(agentDisplayText(event.path.take(1000)), fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                if (event.hasDiff) {
                                    AgentCodePane("修改前", event.before, "before")
                                    AgentCodePane("修改后", event.after, "after")
                                    Text("仅供核对，最终内容以电脑上的文件为准。",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else if (event.path.isBlank()) {
                                    Text("未附带文件改动。", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (index + 1 < events.size) HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun eventColor(event: AgentEvent) = when (event.statusLabel) {
    "失败" -> MaterialTheme.colorScheme.error
    "执行中", "已完成" -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun AgentCodePane(label: String, raw: String, tag: String) {
    val preview = remember(raw) { codePreview(raw) }
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().testTag("agent-code-$tag")) {
        Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium,
                color = if (tag == "before") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            if (raw.isEmpty()) {
                Text("无内容", style = MaterialTheme.typography.bodySmall)
            } else {
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(preview.content, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            lineHeight = 18.sp, softWrap = false)
                    }
                }
                if (preview.truncated) Text("预览已截断，请在电脑上核对完整内容。",
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** A decision is scoped to the displayed request. Unknown/persistent options cannot be selected. */
@Composable
internal fun AgentApproval(request: AgentPermission, decide: (String?) -> Unit) {
    key(request) {
        var answered by remember { mutableStateOf(false) }
        val allow = request.uniqueChoiceId("allow_once")
        val reject = request.uniqueChoiceId("reject_once")
        fun choose(id: String?) {
            if (answered) return
            answered = true
            decide(id)
        }
        Card(Modifier.fillMaxWidth().testTag("agent-approval"), colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("电脑操作需要确认", style = MaterialTheme.typography.titleSmall)
                SelectionContainer {
                    Text(agentDisplayText(request.title).ifBlank { "未提供操作说明" },
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (allow == null || request.title.isBlank()) {
                    Text("缺少明确的单次授权选项或操作说明，请拒绝或取消。",
                        style = MaterialTheme.typography.bodySmall)
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val narrow = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.25f
                    val allowEnabled = allow != null && request.title.isNotBlank() && !answered
                    if (narrow) {
                        Column(Modifier.fillMaxWidth()) {
                            AllowChoice(Modifier.fillMaxWidth(), allowEnabled) { choose(allow) }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                OtherChoices(reject, answered) { choose(it) }
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AllowChoice(Modifier.weight(1f), allowEnabled) { choose(allow) }
                            OtherChoices(reject, answered) { choose(it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AllowChoice(modifier: Modifier, enabled: Boolean, click: () -> Unit) {
    Button(onClick = click, enabled = enabled, modifier = modifier.testTag("agent-allow"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text("只允许一次") }
}

@Composable
private fun OtherChoices(id: String?, answered: Boolean, decide: (String?) -> Unit) {
    OutlinedButton(onClick = { decide(id) }, enabled = id != null && !answered,
        modifier = Modifier.testTag("agent-reject"), contentPadding = PaddingValues(horizontal = 12.dp)) { Text("拒绝") }
    TextButton(onClick = { decide(null) }, enabled = !answered,
        modifier = Modifier.testTag("agent-cancel")) { Text("取消") }
}
