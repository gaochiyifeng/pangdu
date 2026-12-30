package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Projects organize local conversations; selecting a filter never switches the active chat. */
@Composable
internal fun ProjectControls(state: StoredState, busy: Boolean, actions: ProjectActions, showFilter: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    var managing by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<LocalProject?>(null) }
    var deleting by remember { mutableStateOf<LocalProject?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showFilter) Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { expanded = true }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("project-filter"), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                Icon(Icons.Outlined.FolderOpen, null, Modifier.size(17.dp)); Spacer(Modifier.width(6.dp))
                Text(ProjectState.filterLabel(state), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                Icon(Icons.Outlined.ArrowDropDown, null, Modifier.size(17.dp))
            }
            DropdownMenu(expanded && !busy, { expanded = false }, modifier = Modifier.heightIn(max = 320.dp)) {
                (listOf(LocalProject(ProjectState.ALL, "所有对话"), LocalProject(ProjectState.UNCLASSIFIED, "未分类")) + state.projects).forEach { item ->
                    DropdownMenuItem(text = { Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                        onClick = { actions.select(item.id); expanded = false }, modifier = Modifier.testTag("project-filter-${item.id}"),
                        trailingIcon = { if (state.selectedProjectFilter == item.id) Icon(Icons.Outlined.Check, null, Modifier.size(16.dp)) })
                }
            }
        }
        if (!showFilter) Text("项目", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        IconButton(onClick = { managing = true }, enabled = !busy, modifier = Modifier.size(36.dp).testTag("project-manage")) {
            Icon(Icons.Outlined.FolderSpecial, "管理项目", Modifier.size(19.dp))
        }
    }
    if (managing && editor == null && deleting == null) {
        AlertDialog(onDismissRequest = { managing = false }, title = { Text("管理项目") }, text = {
            Column(Modifier.heightIn(max = 350.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("项目用于整理对话；删除项目会保留其中的对话。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { editor = LocalProject("", "") }, enabled = !busy && state.projects.size < ProjectState.MAX_PROJECTS, modifier = Modifier.testTag("project-create")) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(17.dp)); Text("新建项目")
                }
                if (state.projects.isEmpty()) Text("还没有项目。", fontSize = 12.sp)
                state.projects.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val count = state.conversationProjects.count { (key, id) -> id == item.id && state.sessions[key].orEmpty().isNotEmpty() }
                        Text("${item.name} · $count", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                        IconButton(onClick = { editor = item }, enabled = !busy, modifier = Modifier.size(34.dp)) { Icon(Icons.Outlined.Edit, "重命名项目：${item.name}", Modifier.size(17.dp)) }
                        IconButton(onClick = { deleting = item }, enabled = !busy, modifier = Modifier.size(34.dp)) { Icon(Icons.Outlined.DeleteOutline, "删除项目：${item.name}", Modifier.size(17.dp)) }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { managing = false }) { Text("完成") } })
    }
    editor?.let { item ->
        ProjectNameDialog(item, busy, { editor = null }) { name ->
            if (item.id.isBlank()) actions.create(name) else actions.rename(item.id, name)
        }
    }
    deleting?.let { item ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除项目？") },
            text = { Text("删除“${item.name}”后，其中的对话会移到未分类。聊天内容、当前对话和归档状态都会保留。") },
            confirmButton = { TextButton(onClick = { actions.delete(item.id); deleting = null }, enabled = !busy) { Text("仅删除项目") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } })
    }
}

@Composable
private fun ProjectNameDialog(item: LocalProject, busy: Boolean, dismiss: () -> Unit, save: (String) -> String?) {
    var name by remember(item.id) { mutableStateOf(item.name) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (item.id.isBlank()) "新建项目" else "重命名项目") }, text = {
        OutlinedTextField(name, { name = it; error = null }, label = { Text("项目名称") }, singleLine = true, enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("project-name"), isError = error != null,
            supportingText = { Text(error ?: "1–${ProjectState.MAX_NAME} 字，同名项目不能重复。", fontSize = 11.sp) })
    }, confirmButton = { TextButton(onClick = { error = save(name); if (error == null) dismiss() }, enabled = !busy && name.isNotBlank()) { Text("保存项目") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
internal fun MoveConversationDialog(state: StoredState, conversationKey: String, busy: Boolean, dismiss: () -> Unit, move: (String, String?) -> Unit) {
    val current = ProjectState.projectFor(state, conversationKey)?.id
    AlertDialog(onDismissRequest = dismiss, title = { Text("移动对话到项目") }, text = {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(ConversationState.title(state.sessions[conversationKey].orEmpty()), maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
            (listOf(LocalProject(ProjectState.UNCLASSIFIED, "未分类")) + state.projects).forEach { item ->
                val id = item.id.takeUnless { it == ProjectState.UNCLASSIFIED }
                TextButton(onClick = { move(conversationKey, id); dismiss() }, enabled = !busy && conversationKey in state.sessions,
                    modifier = Modifier.fillMaxWidth().testTag("project-move-${item.id}"), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                    Text(item.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                    if (current == id) Icon(Icons.Outlined.Check, null, Modifier.size(17.dp))
                }
            }
            if (state.projects.isEmpty()) Text("先在“管理项目”中新建项目。", fontSize = 11.sp)
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("取消") } })
}
