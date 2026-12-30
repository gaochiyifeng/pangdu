package cn.pocket.assistant.extensions

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.extensions.skills.SkillRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

internal data class GithubPluginEntry(
    val id: String,
    val repo: String,
    val kind: String, // "Skill" | "MCP"
    val category: String,
    val stars: String,
    val description: String,
    val installUrl: String,
    val htmlUrl: String
)

/**
 * GitHub Skill & MCP Explorer:
 * - Real live GitHub repository search (`api.github.com/search/repositories`) + curated catalog
 * - Direct paste of any `github.com/owner/repo` or raw `SKILL.md` / `.zip` URL for 1-click install!
 */
@Composable
internal fun GithubPluginExplorerScreen(
    onOpenMcp: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val skillRegistry = remember(context) { SkillRegistry.get(context) }
    val installedSkills by skillRegistry.catalogue.collectAsState()

    val curated = remember {
        listOf(
            GithubPluginEntry(
                id = "anthropic-skills",
                repo = "anthropics/skills",
                kind = "Skill",
                category = "办公文档",
                stars = "14.2k",
                description = "Anthropic 官方 Agent 技能包集合（PDF、Word、PPT、表格、前端设计等）",
                installUrl = "https://github.com/anthropics/skills",
                htmlUrl = "https://github.com/anthropics/skills"
            ),
            GithubPluginEntry(
                id = "playwright-mcp",
                repo = "microsoft/playwright-mcp",
                kind = "MCP",
                category = "浏览器自动化",
                stars = "19.8k",
                description = "微软官方 Playwright MCP 服务，让 AI 自动操控真实浏览器抓取网页与填表",
                installUrl = "https://github.com/microsoft/playwright-mcp",
                htmlUrl = "https://github.com/microsoft/playwright-mcp"
            ),
            GithubPluginEntry(
                id = "mcp-servers",
                repo = "modelcontextprotocol/servers",
                kind = "MCP",
                category = "开发编程",
                stars = "38.5k",
                description = "MCP 官方参考服务库（GitHub、Fetch、Filesystem、Memory、Postgres 等）",
                installUrl = "https://github.com/modelcontextprotocol/servers",
                htmlUrl = "https://github.com/modelcontextprotocol/servers"
            ),
            GithubPluginEntry(
                id = "openclaw-skills",
                repo = "openclaw/openclaw",
                kind = "Skill",
                category = "效率",
                stars = "12.4k",
                description = "OpenClaw 智能体技能、消息通道与本地工作流生态",
                installUrl = "https://github.com/openclaw/openclaw",
                htmlUrl = "https://github.com/openclaw/openclaw"
            ),
            GithubPluginEntry(
                id = "awesome-mcp",
                repo = "punkpeye/awesome-mcp-servers",
                kind = "MCP",
                category = "开发编程",
                stars = "26.1k",
                description = "全网最全 MCP 插件索引，按领域收录可直接接入的远程与本地 MCP",
                installUrl = "https://github.com/punkpeye/awesome-mcp-servers",
                htmlUrl = "https://github.com/punkpeye/awesome-mcp-servers"
            )
        )
    }

    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("全部") }
    var searching by remember { mutableStateOf(false) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var liveResults by remember { mutableStateOf<List<GithubPluginEntry>>(emptyList()) }
    var notice by remember { mutableStateOf("") }

    val http = remember {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun runSearchOrInstall() {
        val raw = query.trim()
        if (raw.isEmpty()) return
        // Direct URL pasted -> install Skill immediately!
        if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
            scope.launch {
                installingId = "direct-url"
                notice = ""
                runCatching { skillRegistry.importFromUrl(raw, autoEnable = true) }
                    .onSuccess { skill ->
                        query = ""
                        notice = "✓ 已自动从链接下载并启用技能「${skill.name}」（${skill.files.size} 个文件）"
                    }
                    .onFailure {
                        notice = "直接安装未识别到 SKILL.md（${it.message}），如果是 MCP 服务请前往 MCP 页添加。"
                    }
                installingId = null
            }
            return
        }
        scope.launch {
            searching = true
            notice = ""
            runCatching {
                withContext(Dispatchers.IO) {
                    val q = URLEncoder.encode("$raw skill OR mcp", "UTF-8")
                    val req = Request.Builder()
                        .url("https://api.github.com/search/repositories?q=$q&sort=stars&per_page=12")
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "Pangdu-Android")
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("GitHub 搜索返回 HTTP ${resp.code}")
                        val body = resp.body?.string().orEmpty()
                        val items = JSONObject(body).optJSONArray("items") ?: return@withContext emptyList()
                        buildList {
                            for (i in 0 until items.length()) {
                                val r = items.getJSONObject(i)
                                val fullName = r.optString("full_name")
                                val desc = r.optString("description").ifBlank { "GitHub 开源插件仓库" }
                                val starsNum = r.optInt("stargazers_count", 0)
                                val starsStr = if (starsNum >= 1000) String.format("%.1fk", starsNum / 1000f) else starsNum.toString()
                                val isMcp = fullName.contains("mcp", true) || desc.contains("mcp", true)
                                val html = r.optString("html_url")
                                val branch = r.optString("default_branch", "main")
                                add(
                                    GithubPluginEntry(
                                        id = "gh-$fullName",
                                        repo = fullName,
                                        kind = if (isMcp) "MCP" else "Skill",
                                        category = if (isMcp) "MCP" else "Skill",
                                        stars = starsStr,
                                        description = desc,
                                        installUrl = if (isMcp) html else "https://raw.githubusercontent.com/$fullName/$branch/SKILL.md",
                                        htmlUrl = html
                                    )
                                )
                            }
                        }
                    }
                }
            }.onSuccess { found ->
                liveResults = found
                notice = if (found.isEmpty()) "未在 GitHub 搜到匹配仓库，可换个英文关键词或直接粘贴仓库链接。" else "已在 GitHub 实时搜到 ${found.size} 个相关插件仓库："
            }.onFailure {
                notice = "GitHub 实时搜索失败（${it.message}），可直接在下方精选库或粘贴链接安装。"
            }
            searching = false
        }
    }

    val shownList = remember(liveResults, curated, category, query) {
        val base = if (liveResults.isNotEmpty()) liveResults else curated
        base.filter { item ->
            val catOk = category == "全部" || item.kind == category || item.category == category
            val qOk = query.isBlank() || liveResults.isNotEmpty() ||
                item.repo.contains(query, true) || item.description.contains(query, true)
            catOk && qOk
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("探索 GitHub 技能与 MCP 插件", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            "输入关键词直接搜 GitHub 高星 Skill / MCP 仓库，或粘贴任意 GitHub 链接 / SKILL.md 地址一键下载启用。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜关键词 或 贴 github.com/...", fontSize = 12.5.sp) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { runSearchOrInstall() }),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            )
            Button(
                onClick = ::runSearchOrInstall,
                enabled = !searching && installingId == null && query.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.height(52.dp)
            ) {
                Text(if (query.trim().startsWith("http")) "一键装" else "搜索", fontSize = 13.sp)
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("全部", "Skill", "MCP", "办公文档", "浏览器自动化", "开发编程").forEach { cat ->
                FilterChip(
                    selected = category == cat,
                    onClick = { category = cat },
                    label = { Text(cat, fontSize = 11.5.sp) }
                )
            }
        }

        if (searching || installingId != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (notice.isNotBlank()) {
            Text(notice, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        }

        val installedNames = remember(installedSkills) { installedSkills.map { it.name.lowercase() }.toSet() }
        shownList.forEach { item ->
            val shortName = item.repo.substringAfter('/').lowercase()
            val alreadyInstalled = installedNames.any { it.contains(shortName) }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.repo, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = if (item.kind == "MCP") Color(0xFF0E7490).copy(alpha = 0.12f) else Color(0xFFD97706).copy(alpha = 0.12f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    item.kind,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (item.kind == "MCP") Color(0xFF0E7490) else Color(0xFFD97706),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Text("★ ${item.stars}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            item.description,
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Button(
                            onClick = {
                                if (item.kind == "MCP") {
                                    Toast.makeText(context, "前往 MCP 页可一键接入远程服务或粘贴 mcp.json", Toast.LENGTH_SHORT).show()
                                    onOpenMcp()
                                } else {
                                    scope.launch {
                                        installingId = item.id
                                        runCatching { skillRegistry.importFromUrl(item.installUrl, autoEnable = true) }
                                            .onSuccess { sk ->
                                                notice = "✓ 已自动安装并启用技能「${sk.name}」"
                                                Toast.makeText(context, "已安装并启用 ${sk.name}", Toast.LENGTH_SHORT).show()
                                            }
                                            .onFailure {
                                                // Open GitHub repo so user can copy raw SKILL.md / zip link cleanly
                                                notice = "该仓库含多个子技能，已为你打开仓库页；复制任意 SKILL.md 链接贴到上方即可一键装。"
                                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl))) }
                                            }
                                        installingId = null
                                    }
                                }
                            },
                            enabled = installingId == null,
                            modifier = Modifier.height(32.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            shape = RoundedCornerShape(9.dp)
                        ) {
                            Text(
                                if (installingId == item.id) "安装中" else if (alreadyInstalled) "✓ 已装" else if (item.kind == "MCP") "去接入" else "一键装",
                                fontSize = 11.5.sp
                            )
                        }
                        TextButton(
                            onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.htmlUrl))) } },
                            modifier = Modifier.height(24.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) { Text("看仓库 ↗", fontSize = 10.5.sp) }
                    }
                }
            }
        }
    }
}
