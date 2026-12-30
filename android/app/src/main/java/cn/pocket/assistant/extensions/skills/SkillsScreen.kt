package cn.pocket.assistant.extensions.skills

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SkillsScreen() {
    val registry = SkillRegistry.get(LocalContext.current)
    val catalogue by registry.catalogue.collectAsState()
    val loading by registry.loading.collectAsState()
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf(registry.error.orEmpty()) }
    var importing by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<SkillPackage?>(null) }
    var deleting by remember { mutableStateOf<SkillPackage?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            try {
                val skill = registry.import(uri, autoEnable = true)
                message = "已导入「${skill.name}」${if (skill.enabled) "并自动启用。" else "。"}"
            } catch (e: Exception) { message = e.message ?: "导入失败" }
            finally { importing = false }
        }
    }
    fun update(action: () -> Unit) { scope.launch {
        try { withContext(Dispatchers.IO) { action() }; message = "已保存" }
        catch (e: Exception) { message = e.message ?: "保存失败" }
    } }
    fun installUrl() {
        val raw = urlInput.trim()
        if (raw.isEmpty() || importing) return
        scope.launch {
            importing = true
            try {
                val skill = registry.importFromUrl(raw, autoEnable = true)
                urlInput = ""
                message = "已从链接自动下载并启用「${skill.name}」（${skill.files.size} 个文件）。"
            } catch (e: Exception) { message = e.message ?: "下载失败" }
            finally { importing = false }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("技能包中心", style = MaterialTheme.typography.titleLarge)
        Text("支持从链接自动下载 SKILL.md / ZIP（自动识别 GitHub 链接），或一键安装精选技能；也可以直接在聊天里把链接发给胖嘟让它自动装。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("从链接一键下载并启用", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it.take(2048) },
                    label = { Text("粘贴 SKILL.md / ZIP / GitHub 链接") },
                    placeholder = { Text("https://github.com/.../SKILL.md 或 .zip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = ::installUrl,
                        enabled = !importing && !loading && registry.error == null && urlInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.CloudDownload, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (importing) "下载中…" else "下载并启用")
                    }
                    OutlinedButton(
                        onClick = { picker.launch(arrayOf("text/*", "application/zip", "application/octet-stream")) },
                        enabled = !importing && !loading && registry.error == null
                    ) {
                        Icon(Icons.Outlined.FileUpload, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("本地导入")
                    }
                }
            }
        }

        if (message.isNotBlank()) Text(message, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        if (loading || importing) LinearProgressIndicator(Modifier.fillMaxWidth())
        registry.error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }

        Text("已安装的技能（${catalogue.size}）", style = MaterialTheme.typography.titleMedium)
        if (!loading && catalogue.isEmpty()) Text("尚未安装技能，可在下方精选目录一键安装或粘贴链接下载。", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        catalogue.forEach { skill ->
            OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(skill.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(skill.enabled, { enabled -> update { registry.enable(skill.name, enabled) } })
                }
                Text(skill.description, fontSize = 12.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${skill.files.size} 个文本文件", Modifier.weight(1f), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { detail = skill }) { Text("查看内容") }
                    IconButton(onClick = { deleting = skill }) { Icon(Icons.Outlined.DeleteOutline, "删除技能 ${skill.name}") }
                }
            } }
        }

        HorizontalDivider()
        Text("精选技能 · 一键安装", style = MaterialTheme.typography.titleMedium)
        val installedNames = remember(catalogue) { catalogue.map { it.name }.toSet() }
        SkillRegistry.BUILT_IN_SKILLS.forEach { item ->
            val installed = item.name in installedNames
            OutlinedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall)
                        Text(item.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                importing = true
                                try {
                                    val skill = registry.importBuiltIn(item, autoEnable = true)
                                    message = "已安装并启用「${item.title}」（${skill.name}）。"
                                } catch (e: Exception) { message = e.message ?: "安装失败" }
                                finally { importing = false }
                            }
                        },
                        enabled = !importing && !loading && registry.error == null
                    ) { Text(if (installed) "重装" else "一键装") }
                }
            }
        }
        Text("兼容标准 SKILL.md 与多文件 ZIP 技能包，总量上限 8 MB，最多同时启用 12 个技能。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    detail?.let { skill -> AlertDialog(onDismissRequest = { detail = null }, title = { Text(skill.name) }, text = {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            Text(skill.instructions.take(24_000), fontSize = 12.sp)
            if (skill.instructions.length > 24_000) Text("预览仅显示前 24,000 字符；模型可以分段读取完整内容。", fontSize = 11.sp)
            Spacer(Modifier.height(12.dp)); Text("包内文件：\n${skill.files.keys.joinToString("\n")}", fontSize = 11.sp)
        }
    }, confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } }) }
    deleting?.let { skill -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除 ${skill.name}？") },
        text = { Text("删除本机导入副本。运行中的任务将不能继续读取此技能。") },
        confirmButton = { TextButton(onClick = { update { registry.remove(skill.name) }; deleting = null }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
}
