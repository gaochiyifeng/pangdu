package cn.pocket.assistant.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.AssistantViewModel
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.extensions.OptionalPluginRegistry

@Composable
internal fun ExtensionsHubScreen(
    vm: AssistantViewModel,
    open: (String) -> Unit
) {
    val context = LocalContext.current
    var pluginTick by remember { mutableIntStateOf(0) }
    val integrationsOn = remember(pluginTick) { OptionalPluginRegistry.isEnabled(context, OptionalPluginRegistry.PLUGIN_INTEGRATIONS) }
    val lifeOn = remember(pluginTick) { OptionalPluginRegistry.isEnabled(context, OptionalPluginRegistry.PLUGIN_LIFE_SERVICES) }
    val skills by vm.skills.catalogue.collectAsState()
    val mcpState by vm.mcp.catalogue.collectAsState()
    val enabledSkills = skills.count { it.enabled }
    val enabledMcp = mcpState.servers.count { it.enabled }
    val mcpTools = vm.mcp.specs().size

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "sec_core") {
            MuseSectionTitle("AI 工作台与核心扩展")
        }

        // Featured Card 0: Muse / Manus-style AI Workbench (Spaces + Artifacts)
        item(key = "card_workbench") {
            FeaturedExtensionCard(
                title = "AI 工作台 (Spaces & Artifacts)",
                subtitle = "持久化场景工作区 · 网页/流程图/代码/表格产物沙箱预览 · 联动多台电脑目录",
                badge = "工作台 · 实时产物画布",
                icon = Icons.Outlined.Dashboard,
                tint = Color(0xFF5243E8),
                onClick = { open("workbench") }
            )
        }

        // Featured Card 1: Skills Center
        item(key = "card_skills") {
            FeaturedExtensionCard(
                title = "技能包中心 (Skills)",
                subtitle = "内置精选一键装 · 贴 GitHub 链接自动下载 · 对话里直接让胖嘟安装",
                badge = if (skills.isEmpty()) "5 个精选内置" else "已装 ${skills.size} · 启用 $enabledSkills",
                icon = Icons.Outlined.AutoAwesome,
                tint = Color(0xFFD97706),
                onClick = { open("skills") }
            )
        }

        // Featured Card 2: MCP External Tools
        item(key = "card_mcp") {
            FeaturedExtensionCard(
                title = "MCP 外部工具",
                subtitle = "支持一键接入预设、粘贴 Claude/Cursor mcp.json、聊天自动配置",
                badge = if (mcpState.servers.isEmpty()) "支持一键预设" else "$enabledMcp 服务 · $mcpTools 工具",
                icon = Icons.Outlined.Extension,
                tint = Color(0xFF0E7490),
                onClick = { open("mcp") }
            )
        }

        // Featured Card 3: Explore GitHub Skills & MCP Plugins
        item(key = "card_github") {
            FeaturedExtensionCard(
                title = "探索 GitHub 技能与 MCP 插件",
                subtitle = "实时搜索 GitHub 高星 Skill / MCP 仓库，或粘贴链接一键安装启用",
                badge = "GitHub 实时搜索 · 一键装",
                icon = Icons.Outlined.Explore,
                tint = Color(0xFF6846EF),
                onClick = { open("github_explore") }
            )
        }

        item(key = "sec_channels") {
            MuseSectionTitle("消息通道与日常助手", modifier = Modifier.padding(top = 4.dp))
        }

        if (integrationsOn || lifeOn) {
            item(key = "grid_row_1") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (integrationsOn) {
                        GridFeatureCard(
                            title = "消息通道",
                            subtitle = "微信 / 飞书 / Telegram",
                            icon = Icons.Outlined.Forum,
                            tint = Color(0xFF16A34A),
                            modifier = Modifier.weight(1f),
                            onClick = { open("integrations") }
                        )
                    }
                    if (lifeOn) {
                        GridFeatureCard(
                            title = "生活服务",
                            subtitle = "取件码 / 自动记账 / 比价",
                            icon = Icons.Outlined.GridView,
                            tint = Color(0xFF0D9488),
                            modifier = Modifier.weight(1f),
                            onClick = { open("life") }
                        )
                    }
                }
            }
        }

        item(key = "grid_row_2") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GridFeatureCard(
                    title = "本机资料库",
                    subtitle = "文档知识库 / 联网搜索",
                    icon = Icons.AutoMirrored.Outlined.MenuBook,
                    tint = Color(0xFF7C3AED),
                    modifier = Modifier.weight(1f),
                    onClick = { open("knowledge") }
                )
                GridFeatureCard(
                    title = "任务中心",
                    subtitle = if (vm.runningTaskCount > 0) "${vm.runningTaskCount} 项正在执行" else "多智能体任务记录",
                    icon = Icons.Outlined.Checklist,
                    tint = Color(0xFF2563EB),
                    modifier = Modifier.weight(1f),
                    onClick = { open("task_center") }
                )
            }
        }

        item(key = "local_assistant") {
            MuseCard(
                onClick = { open("local_assistant") },
                haptic = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(16.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    MuseIconBadge(Icons.Outlined.FolderOpen, Color(0xFFEA580C), size = 42)
                    Column(Modifier.padding(horizontal = 12.dp).weight(1f)) {
                        Text("本机文件助手", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text("安全检索、总结与整理手机下载目录文档", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // Optional Plugins Gate (keeps Open-Source Pure Framework clean; users opt-in individually)
        item(key = "optional_plugins") {
            MuseCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (BuildConfig.OPEN_SOURCE_MODE) "可选外围插件（纯框架默认关闭，按需开启）" else "可选外围插件管理",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    OptionalPluginRegistry.all.forEach { plugin ->
                        val enabled = remember(pluginTick, plugin.id) { OptionalPluginRegistry.isEnabled(context, plugin.id) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(plugin.title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text(plugin.subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Switch(
                                checked = enabled,
                                onCheckedChange = { next ->
                                    OptionalPluginRegistry.setEnabled(context, plugin.id, next)
                                    pluginTick++
                                }
                            )
                        }
                    }
                }
            }
        }
        item(key = "ext_bottom_pad") { Spacer(Modifier.height(10.dp)) }
    }
}

@Composable
private fun FeaturedExtensionCard(
    title: String,
    subtitle: String,
    badge: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    MuseCard(
        onClick = onClick,
        haptic = true,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(16.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MuseIconBadge(icon, tint, size = 46)
            Column(Modifier.padding(horizontal = 13.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(color = tint.copy(alpha = 0.10f), shape = RoundedCornerShape(8.dp)) {
                    Text(badge, Modifier.padding(horizontal = 8.dp, vertical = 3.dp), fontSize = 11.sp, color = tint, fontWeight = FontWeight.SemiBold)
                }
            }
            Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GridFeatureCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    MuseCard(
        onClick = onClick,
        haptic = true,
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(15.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MuseIconBadge(icon, tint, size = 40)
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, fontSize = 11.5.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
