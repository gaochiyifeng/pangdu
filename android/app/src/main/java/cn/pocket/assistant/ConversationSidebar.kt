package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ConversationSidebar(
    state: StoredState, busy: Boolean, newChat: () -> Unit, openConversation: (String) -> Unit,
    archiveConversation: (String) -> Unit, restoreConversation: (String) -> Unit,
    deleteConversation: (String) -> Unit, openPage: (String) -> Unit,
    projectActions: ProjectActions = ProjectActions(), modifier: Modifier = Modifier
) {
    fun running(key: String) = state.taskRuns[key].orEmpty().any { it.state in setOf("running", "queued", "waiting_resource", "pausing", "paused") }
    var tab by rememberSaveable { mutableStateOf("最近") }
    val archived = tab == "已归档"
    var expanded by rememberSaveable { mutableStateOf(listOf<String>()) }
    var search by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf<String?>(null) }
    val keys = ConversationState.list(state, archived).filter { key ->
        search.isBlank() || (ConversationState.title(state.sessions[key].orEmpty()) + " " +
            (ProjectState.projectFor(state, key)?.name ?: "未分类")).contains(search, true)
    }
    @Composable fun entry(key: String) {
        val locked = busy || running(key)
        val title = ConversationState.title(state.sessions[key].orEmpty())
        var more by remember(key) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().testTag("conversation-row-$key"), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { openConversation(key) }, enabled = !busy && !archived, modifier = Modifier.weight(1f), contentPadding = PaddingValues(3.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    Text((if (state.activeConversationKey == key) "• " else "") + title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                    Text(listOfNotNull(ProjectState.projectFor(state, key)?.name ?: "未分类", "运行中".takeIf { running(key) },
                        "只读".takeIf { key in state.readOnlyConversationKeys }).joinToString(" · "),
                        fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = { if (archived) restoreConversation(key) else archiveConversation(key) }, enabled = !locked, modifier = Modifier.size(30.dp)) {
                Icon(if (archived) Icons.Outlined.Unarchive else Icons.Outlined.Archive, if (archived) "恢复对话：$title" else "归档对话：$title", Modifier.size(16.dp))
            }
            IconButton(onClick = { deleting = key }, enabled = !locked, modifier = Modifier.size(30.dp)) { Icon(Icons.Outlined.DeleteOutline, "删除对话：$title", Modifier.size(16.dp)) }
            Box {
                IconButton(onClick = { more = true }, enabled = !locked, modifier = Modifier.size(28.dp)) { Icon(Icons.Outlined.MoreVert, "更多对话操作：$title", Modifier.size(16.dp)) }
                DropdownMenu(more, { more = false }) {
                    DropdownMenuItem(text = { Text("移动到项目") }, onClick = { moving = key; more = false })
                }
            }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = newChat,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(vertical = 10.dp)
        ) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("开启新对话", fontSize = 14.sp)
        }
        OutlinedTextField(search, { search = it }, placeholder = { Text("搜索对话或项目") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("最近", "项目", "已归档").forEach { label ->
                FilterChip(tab == label, { tab = label; search = "" }, label = { Text(label, fontSize = 12.sp, maxLines = 1) },
                    modifier = Modifier.weight(1f).testTag("sidebar-$label"))
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (tab != "项目" || search.isNotBlank()) {
                if (keys.isEmpty()) item {
                    Text(if (search.isNotBlank()) "暂无匹配对话" else if (archived) "还没有归档对话" else "还没有对话",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(keys, key = { "list:$it" }) { key -> entry(key) }
            } else {
                item { ProjectControls(state, busy, projectActions, showFilter = false) }
                (state.projects + LocalProject(ProjectState.UNCLASSIFIED, "未分类")).forEach { project ->
                    val children = keys.filter { ProjectState.matches(state, it, project.id) }
                    val isOpen = project.id in expanded
                    item(key = "project:${project.id}") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { expanded = if (isOpen) expanded - project.id else expanded + project.id }, modifier = Modifier.weight(1f).testTag("project-expand-${project.id}")) {
                                Icon(if (isOpen) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                Text("${project.name} · ${children.size}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { projectActions.select(project.id); newChat() }, enabled = !busy, modifier = Modifier.size(30.dp)) { Icon(Icons.Outlined.Add, "在${project.name}新建对话", Modifier.size(17.dp)) }
                        }
                    }
                    if (isOpen) {
                        if (children.isEmpty()) item(key = "empty:${project.id}") { Text("还没有对话", Modifier.padding(start = 24.dp), style = MaterialTheme.typography.labelSmall) }
                        items(children, key = { "project:${project.id}:$it" }) { key -> Box(Modifier.padding(start = 12.dp)) { entry(key) } }
                    }
                }
            }
        }
    }
    moving?.let { key -> MoveConversationDialog(state, key, busy, { moving = null }, projectActions.move) }
    deleting?.let { key -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除这条对话？") }, text = {
        Text("${ConversationState.title(state.sessions[key].orEmpty())}\n\n仅删除这一条本机对话，无法恢复。")
    }, confirmButton = { TextButton(onClick = { deleteConversation(key); deleting = null }, enabled = !busy && !running(key) && key in state.sessions) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
}
