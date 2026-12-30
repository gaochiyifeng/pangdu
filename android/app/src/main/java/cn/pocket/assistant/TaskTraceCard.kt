package cn.pocket.assistant

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import cn.pocket.assistant.tasks.TaskStep
import cn.pocket.assistant.tasks.TaskStepGroup
import cn.pocket.assistant.tasks.TaskTrace
import cn.pocket.assistant.tasks.formatTraceDuration
import cn.pocket.assistant.tasks.receiptState
import cn.pocket.assistant.tasks.traceStepGroups
import cn.pocket.assistant.tasks.traceSummary
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun TaskTraceCard(
    trace: TaskTrace,
    onApprove: ((stepId: String, always: Boolean) -> Unit)? = null,
    onDeny: ((stepId: String) -> Unit)? = null,
    onRetry: ((stepId: String) -> Unit)? = null,
) {
    var expanded by rememberSaveable(trace.id) { mutableStateOf(false) }
    var technical by rememberSaveable(trace.id) { mutableStateOf(false) }
    var count by rememberSaveable(trace.id) { mutableIntStateOf(12) }
    var selected by rememberSaveable(trace.id) { mutableStateOf<Int?>(null) }
    var preview by rememberSaveable(trace.id) { mutableStateOf<String?>(null) }
    var now by remember(trace.id) { mutableLongStateOf(System.currentTimeMillis()) }
    val groups = remember(trace.steps) { traceStepGroups(trace.steps) }

    LaunchedEffect(trace.state, trace.finishedAt) {
        if (trace.finishedAt == null && trace.state !in setOf("complete", "failed", "stopped", "interrupted")) {
            while (isActive) { delay(1_000); now = System.currentTimeMillis() }
        } else now = trace.finishedAt ?: System.currentTimeMillis()
    }

    Column(Modifier.fillMaxWidth()) {
        TextButton(
            onClick = { expanded = !expanded },
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
            modifier = Modifier.heightIn(min = 30.dp)
        ) {
            TraceHeaderState(trace.receiptState)
            Spacer(Modifier.width(5.dp))
            Text(traceSummary(trace, now), Modifier.weight(1f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                if (expanded) "收起工作流" else "展开工作流", Modifier.size(16.dp))
        }
        if (trace.steps.any { it.computerRequest && it.state in setOf("waiting_user", "pc_running", "unknown") }) {
            val context = LocalContext.current
            TextButton(onClick = { openComputer(context) }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Text("到电脑页核对任务", fontSize = 12.sp)
            }
        }
        if (expanded) {
            Column(
                Modifier.padding(start = 2.dp, end = 2.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val visibleGroups = groups.take(count)
                visibleGroups.forEachIndexed { index, group ->
                    TraceGroupRow(group, now, index == visibleGroups.lastIndex, selected == index) {
                        selected = if (selected == index) null else index
                    }
                    if (selected == index) {
                        Column(Modifier.padding(start = 32.dp, end = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            group.steps.forEachIndexed { stepIndex, step ->
                                TraceStepDetails(
                                    step,
                                    if (group.steps.size > 1) stepIndex + 1 else null,
                                    onPreview = { preview = it },
                                    onApprove = onApprove,
                                    onDeny = onDeny,
                                    onRetry = onRetry,
                                )
                            }
                        }
                    }
                }
                if (groups.size > count) {
                    TextButton(onClick = { count += 12 }, contentPadding = PaddingValues(horizontal = 30.dp, vertical = 0.dp)) {
                        Text("更多步骤（${groups.size - count}）", fontSize = 11.sp)
                    }
                }
                if (trace.notes.isNotEmpty()) {
                    TextButton(onClick = { technical = !technical }, contentPadding = PaddingValues(horizontal = 30.dp, vertical = 0.dp)) {
                        Text(if (technical) "收起技术详情" else "技术详情", fontSize = 10.sp)
                    }
                    if (technical) trace.notes.forEach {
                        Text(it, Modifier.padding(horizontal = 30.dp), fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    preview?.let { path ->
        Dialog(onDismissRequest = { preview = null }) {
            Surface(shape = RoundedCornerShape(8.dp), color = Color.Black) {
                Box(Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 620.dp)) {
                    TraceImage(path, Modifier.fillMaxSize().padding(8.dp))
                    IconButton(onClick = { preview = null }, modifier = Modifier.align(Alignment.TopEnd)) {
                        Icon(Icons.Outlined.Close, "关闭图片", tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun TraceHeaderState(state: String) {
    when (state) {
        "complete" -> Icon(Icons.Outlined.CheckCircle, "已完成", Modifier.size(15.dp), tint = Color(0xFF2E7D32))
        "failed" -> Icon(Icons.Outlined.ErrorOutline, "未完成", Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
        "stopped", "interrupted" -> Icon(Icons.Outlined.StopCircle, "已停止", Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        "paused", "pausing" -> Icon(Icons.Outlined.PauseCircle, "已暂停", Modifier.size(15.dp), tint = Color(0xFF7A5A00))
        "waiting_user" -> Icon(Icons.Outlined.HourglassTop, "等待处理", Modifier.size(15.dp), tint = Color(0xFF9A6700))
        "pc_running" -> Icon(Icons.Outlined.HourglassTop, "电脑任务执行中", Modifier.size(15.dp), tint = Color(0xFF9A6700))
        "unknown" -> Icon(Icons.Outlined.HelpOutline, "待核实", Modifier.size(15.dp), tint = Color(0xFF9A6700))
        else -> CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 1.5.dp)
    }
}

@Composable
private fun TraceGroupRow(group: TaskStepGroup, now: Long, last: Boolean, open: Boolean, onClick: () -> Unit) {
    val state = group.state
    val muted = state == "skipped"
    Row(Modifier.fillMaxWidth()) {
        Column(Modifier.width(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(kindIcon(group.kind), group.kind, Modifier.size(16.dp), tint = stateColor(state))
            if (!last) Box(Modifier.padding(top = 2.dp).width(1.dp).height(15.dp).background(MaterialTheme.colorScheme.outlineVariant))
        }
        Row(
            Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                group.title,
                Modifier.weight(1f),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                textDecoration = if (muted) TextDecoration.LineThrough else TextDecoration.None
            )
            if (group.steps.size > 1) Text(" ×${group.steps.size}", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Text(formatTraceDuration(group.durationMillis(now)), fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(5.dp))
            TraceStepState(state)
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TraceStepState(state: String) {
    val (icon, label) = when (state) {
        "done" -> Icons.Outlined.CheckCircle to "完成"
        "failed" -> Icons.Outlined.ErrorOutline to "失败"
        "unknown" -> Icons.Outlined.HelpOutline to "待确认"
        "skipped" -> Icons.Outlined.RemoveCircleOutline to "已跳过"
        "waiting_user" -> Icons.Outlined.HourglassTop to "去处理"
        else -> Icons.Outlined.PlayCircleOutline to "进行中"
    }
    Icon(icon, label, Modifier.size(14.dp), tint = stateColor(state))
}

@Composable
private fun stateColor(state: String): Color = when (state) {
    "done" -> Color(0xFF2E7D32)
    "failed" -> MaterialTheme.colorScheme.error
    "unknown", "waiting_user" -> Color(0xFF9A6700)
    "skipped" -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.primary
}

private fun kindIcon(kind: String): ImageVector = when (kind) {
    "phone" -> Icons.Outlined.TouchApp
    "terminal" -> Icons.Outlined.Terminal
    "file" -> Icons.Outlined.Description
    "web" -> Icons.Outlined.TravelExplore
    "home" -> Icons.Outlined.Home
    "message" -> Icons.Outlined.Send
    "mcp" -> Icons.Outlined.Extension
    "skill" -> Icons.Outlined.AutoStories
    "agent" -> Icons.Outlined.Groups
    "memory" -> Icons.Outlined.Psychology
    else -> Icons.Outlined.Build
}

@Composable
private fun TraceStepDetails(
    step: TaskStep,
    number: Int?,
    onPreview: (String) -> Unit,
    onApprove: ((stepId: String, always: Boolean) -> Unit)? = null,
    onDeny: ((stepId: String) -> Unit)? = null,
    onRetry: ((stepId: String) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (number != null) Text("第 $number 次", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
        if (step.detail.isNotBlank()) Text(step.detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!step.computerRequest && step.approval.isNotBlank()) {
            val approval = when (step.approval) { "waiting" -> "等待授权"; "allowed" -> "已允许"; "denied" -> "已拒绝"; else -> step.approval }
            Text(approval, fontSize = 10.sp, color = if (step.approval == "denied") MaterialTheme.colorScheme.error else Color(0xFF9A6700))
            if (step.approval == "waiting") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 2.dp)) {
                    Button(
                        onClick = { onApprove?.invoke(step.id, false) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("允许本次", fontSize = 10.sp)
                    }
                    OutlinedButton(
                        onClick = { onApprove?.invoke(step.id, true) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("始终允许", fontSize = 10.sp)
                    }
                    TextButton(
                        onClick = { onDeny?.invoke(step.id) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("拒绝", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        if (step.state == "failed" && !step.computerRequest) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 2.dp)) {
                OutlinedButton(
                    onClick = { onRetry?.invoke(step.id) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp)
                ) {
                    Text("重试", fontSize = 10.sp)
                }
            }
        }
        if (step.args.isNotBlank() && step.args != "{}") TraceCode("参数", step.args)
        if (step.output.isNotBlank()) TraceCode("结果", step.output)
        step.thumb?.let { name ->
            Box(Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 160.dp).clickable { onPreview(name) }) {
                TraceImage(name, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun TraceCode(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(4.dp)) {
            SelectionContainer {
                Text(value, Modifier.fillMaxWidth().padding(6.dp), fontSize = 10.sp, lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TraceImage(name: String, modifier: Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, context.filesDir, name) {
        value = withContext(Dispatchers.IO) {
            val file = File(File(context.filesDir, "trace-thumbs"), File(name).name)
            runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), "执行步骤截图", modifier, contentScale = ContentScale.Fit)
    }
}
