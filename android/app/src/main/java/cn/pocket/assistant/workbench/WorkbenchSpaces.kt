package cn.pocket.assistant.workbench

import android.content.Context
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import cn.pocket.assistant.AssistantViewModel
import cn.pocket.assistant.pc.PcDirectBridge
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Muse / Manus-inspired persistent AI Workbench Space & interactive Artifacts engine.
 * Turns linear chat replies into reusable scenario workspaces + previewable Artifacts (HTML / Mermaid / Code / Tables).
 */
data class WorkbenchSpace(
    val id: String,
    val name: String,
    val emoji: String,
    val description: String,
    val systemPrompt: String,
    val boundPcId: String = "",
    val boundCwd: String = "",
    val pinnedSkills: List<String> = emptyList(),
    val builtIn: Boolean = false
)

enum class ArtifactKind(val label: String) {
    HTML("交互网页"),
    MERMAID("流程图"),
    TABLE("数据表格"),
    CODE("代码块"),
    JSON("结构化 JSON")
}

data class WorkbenchArtifact(
    val id: String,
    val title: String,
    val kind: ArtifactKind,
    val language: String,
    val content: String
)

object WorkbenchStore {
    private const val PREFS = "pangdu_workbench_spaces_v1"
    private const val KEY = "spaces_json"

    private val fencedBlockRegex = Regex("```([A-Za-z0-9_+.-]*)\\s*\\n([\\s\\S]*?)```")

    fun defaultSpaces(): List<WorkbenchSpace> = listOf(
        WorkbenchSpace(
            id = "space-dev",
            name = "代码研发工作台",
            emoji = "💻",
            description = "绑定电脑项目目录，联动 Claude Code / Codex 与 60FPS 桌面调试",
            systemPrompt = "你处于「代码研发工作台」。优先给出可执行代码、差异补丁与验证命令；需要电脑执行时生成清晰计划并回报结果。",
            builtIn = true
        ),
        WorkbenchSpace(
            id = "space-research",
            name = "研报与可视化工作台",
            emoji = "📊",
            description = "自动将调研结论沉淀为 HTML 交互看板、Mermaid 架构图与对比表",
            systemPrompt = "你处于「研报与可视化工作台」。结构化输出对比表格、Mermaid 流程图或自包含 HTML 可视化报告，便于在 Artifacts 面板直接预览。",
            builtIn = true
        ),
        WorkbenchSpace(
            id = "space-auto",
            name = "跨设备自动化工作台",
            emoji = "🤖",
            description = "协同手机 Mika 后台执行与多台电脑定时任务，关键步骤明确确认",
            systemPrompt = "你处于「跨设备自动化工作台」。将复杂目标拆解为分步任务清单，明确标注哪些在手机执行、哪些派发给电脑终端。",
            builtIn = true
        )
    )

    fun loadSpaces(context: Context): List<WorkbenchSpace> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        if (raw.isNullOrBlank()) return defaultSpaces()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val skills = buildList {
                        o.optJSONArray("pinnedSkills")?.let { sa ->
                            for (j in 0 until sa.length()) add(sa.optString(j))
                        }
                    }
                    add(
                        WorkbenchSpace(
                            id = o.optString("id").ifBlank { "space-$i" },
                            name = o.optString("name").ifBlank { "未命名工作台" },
                            emoji = o.optString("emoji").ifBlank { "✨" },
                            description = o.optString("description"),
                            systemPrompt = o.optString("systemPrompt"),
                            boundPcId = o.optString("boundPcId"),
                            boundCwd = o.optString("boundCwd"),
                            pinnedSkills = skills,
                            builtIn = o.optBoolean("builtIn", false)
                        )
                    )
                }
            }.ifEmpty { defaultSpaces() }
        }.getOrDefault(defaultSpaces())
    }

    fun saveSpaces(context: Context, spaces: List<WorkbenchSpace>) {
        val arr = JSONArray()
        spaces.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("emoji", s.emoji)
                    .put("description", s.description)
                    .put("systemPrompt", s.systemPrompt)
                    .put("boundPcId", s.boundPcId)
                    .put("boundCwd", s.boundCwd)
                    .put("pinnedSkills", JSONArray(s.pinnedSkills))
                    .put("builtIn", s.builtIn)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    /** Pure Kotlin extractor: pulls HTML, Mermaid, JSON, Code, and Markdown tables into Artifacts. */
    fun extractArtifacts(markdown: String): List<WorkbenchArtifact> {
        if (markdown.isBlank()) return emptyList()
        val out = mutableListOf<WorkbenchArtifact>()
        var idx = 0
        fencedBlockRegex.findAll(markdown).forEach { m ->
            val lang = m.groupValues[1].trim().lowercase()
            val body = m.groupValues[2].trim()
            if (body.length < 8) return@forEach
            idx++
            val kind = when (lang) {
                "html", "htm", "svg" -> ArtifactKind.HTML
                "mermaid" -> ArtifactKind.MERMAID
                "json", "jsonc" -> ArtifactKind.JSON
                "csv", "tsv" -> ArtifactKind.TABLE
                else -> ArtifactKind.CODE
            }
            val title = when (kind) {
                ArtifactKind.HTML -> "交互网页产物 #$idx"
                ArtifactKind.MERMAID -> "架构流程图 #$idx"
                ArtifactKind.JSON -> "结构化配置 #$idx"
                ArtifactKind.TABLE -> "数据表 #$idx"
                ArtifactKind.CODE -> (if (lang.isNotBlank()) "${lang.uppercase()} 代码" else "代码片段") + " #$idx"
            }
            out.add(WorkbenchArtifact("art-$idx", title, kind, lang, body))
        }
        // Detect standalone Markdown pipe table when not inside a fenced block
        val stripped = fencedBlockRegex.replace(markdown, "")
        val lines = stripped.lines()
        var i = 0
        while (i + 1 < lines.size) {
            if (lines[i].contains('|') && Regex("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*$").matches(lines[i + 1])) {
                val tableLines = mutableListOf(lines[i], lines[i + 1])
                var j = i + 2
                while (j < lines.size && lines[j].contains('|')) {
                    tableLines.add(lines[j])
                    j++
                }
                idx++
                out.add(WorkbenchArtifact("art-tbl-$idx", "Markdown 对比表 #$idx", ArtifactKind.TABLE, "markdown", tableLines.joinToString("\n")))
                i = j
            } else {
                i++
            }
        }
        return out
    }
}

@Composable
internal fun WorkbenchSpacesScreen(
    vm: AssistantViewModel,
    onLaunchInChat: (promptPrefix: String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var tab by remember { mutableIntStateOf(0) } // 0 = Spaces, 1 = Artifacts
    var spaces by remember { mutableStateOf(WorkbenchStore.loadSpaces(context)) }
    var showCreate by remember { mutableStateOf(false) }
    var previewArtifact by remember { mutableStateOf<WorkbenchArtifact?>(null) }
    val savedPcs by PcDirectBridge.savedComputers.collectAsState()

    val activeTurns = vm.data.sessions[vm.data.activeConversationKey].orEmpty()
    val recentArtifacts = remember(activeTurns.size, vm.data.activeConversationKey) {
        activeTurns
            .asReversed()
            .filter { it.role != "user" }
            .flatMap { WorkbenchStore.extractArtifacts(it.text) }
            .take(24)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = tab == 0,
                onClick = { tab = 0 },
                label = { Text("Spaces 工作台 (${spaces.size})") },
                leadingIcon = { Icon(Icons.Outlined.Dashboard, null, Modifier.size(16.dp)) }
            )
            FilterChip(
                selected = tab == 1,
                onClick = { tab = 1 },
                label = { Text("Artifacts 产物 (${recentArtifacts.size})") },
                leadingIcon = { Icon(Icons.Outlined.WebAsset, null, Modifier.size(16.dp)) }
            )
            Spacer(Modifier.weight(1f))
            if (tab == 0) {
                FilledTonalButton(
                    onClick = { showCreate = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(34.dp)
                ) { Text("+ 新建", fontSize = 12.sp) }
            }
        }

        if (tab == 0) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                items(spaces, key = { it.id }) { space ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.9.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(space.emoji, fontSize = 20.sp)
                                Column(Modifier.weight(1f)) {
                                    Text(space.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(space.description, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (space.boundCwd.isNotBlank()) {
                                Text("绑定目录：${space.boundCwd}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        onLaunchInChat("【${space.name}】${space.systemPrompt}\n\n请开始：")
                                    },
                                    modifier = Modifier.height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    shape = RoundedCornerShape(9.dp)
                                ) { Text("进入工作台对话", fontSize = 12.sp) }
                                if (!space.builtIn) {
                                    TextButton(
                                        onClick = {
                                            spaces = spaces.filterNot { it.id == space.id }
                                            WorkbenchStore.saveSpaces(context, spaces)
                                        },
                                        modifier = Modifier.height(32.dp),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) { Text("删除", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (recentArtifacts.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("当前对话暂无可预览产物", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(
                            "在聊天中让 AI 输出 HTML 交互页、Mermaid 流程图、JSON 配置、代码块或对比表格时，产物会自动汇集到这里，支持沙箱预览与一键复制。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                    items(recentArtifacts, key = { it.id }) { art ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Surface(color = Color(0xFF6846EF).copy(alpha = 0.12f), shape = RoundedCornerShape(6.dp)) {
                                        Text(art.kind.label, fontSize = 10.5.sp, color = Color(0xFF6846EF), modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(art.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                }
                                Text(
                                    art.content.lines().take(3).joinToString("\n"),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        onClick = { previewArtifact = art },
                                        modifier = Modifier.height(30.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) { Text("预览产物", fontSize = 11.5.sp) }
                                    OutlinedButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(art.content))
                                            Toast.makeText(context, "已复制产物内容", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.height(30.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                    ) { Text("复制源码", fontSize = 11.5.sp) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        var name by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        var prompt by remember { mutableStateOf("") }
        var cwd by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建持久化 AI 工作台 (Space)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("工作台名称（如 产品原型工坊）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(desc, { desc = it }, label = { Text("用途简介") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(prompt, { prompt = it }, label = { Text("固定工作指令 / 角色设定") }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth())
                    if (savedPcs.isNotEmpty()) {
                        OutlinedTextField(cwd, { cwd = it }, label = { Text("绑定电脑工作目录（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val clean = name.trim()
                    if (clean.isEmpty()) return@Button
                    val created = WorkbenchSpace(
                        id = "space-${UUID.randomUUID().toString().take(6)}",
                        name = clean,
                        emoji = "✨",
                        description = desc.trim().ifBlank { "自定义场景工作台" },
                        systemPrompt = prompt.trim().ifBlank { "你是「$clean」的专属 AI 助手，请输出结构化结果与可执行产物。" },
                        boundCwd = cwd.trim(),
                        builtIn = false
                    )
                    spaces = listOf(created) + spaces
                    WorkbenchStore.saveSpaces(context, spaces)
                    showCreate = false
                }) { Text("创建工作台") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } }
        )
    }

    previewArtifact?.let { art ->
        AlertDialog(
            onDismissRequest = { previewArtifact = null },
            title = { Text("${art.kind.label} · ${art.title}", fontSize = 15.sp) },
            text = {
                if (art.kind == ArtifactKind.HTML) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(340.dp),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = false // Safe sandboxed preview by default
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                loadDataWithBaseURL(null, art.content, "text/html", "UTF-8", null)
                            }
                        }
                    )
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp)
                    ) {
                        LazyColumn(Modifier.padding(10.dp)) {
                            item {
                                Text(art.content, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(art.content))
                    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                }) { Text("复制") }
            },
            dismissButton = { TextButton(onClick = { previewArtifact = null }) { Text("关闭") } }
        )
    }
}
