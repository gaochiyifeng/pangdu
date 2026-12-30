package cn.pocket.assistant

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import cn.pocket.assistant.ui.MuseCard
import cn.pocket.assistant.ui.MuseIconBadge
import cn.pocket.assistant.ui.MuseSectionTitle
import cn.pocket.assistant.ui.musePressScale
import cn.pocket.assistant.library.DiagnosticExporter
import cn.pocket.assistant.library.BraveSearchApi
import cn.pocket.assistant.library.BraveSearchCredentialStore
import cn.pocket.assistant.library.KnowledgeLibraryStore
import cn.pocket.assistant.memory.MemoryKind
import cn.pocket.assistant.pet.PetPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

@Composable
internal fun SettingsHub(open: (String) -> Unit) {
    SettingsGroupedBody(
        modelSummary = "多厂家 API / OAuth 账号与最新模型排序",
        open = open
    )
}

@Composable
internal fun MeHubScreen(
    vm: AssistantViewModel,
    assistantName: String,
    characterId: String,
    petPrefs: PetPreferences,
    open: (String) -> Unit
) {
    var memoryCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(vm.memoryRevision) {
        memoryCount = withContext(Dispatchers.IO) { runCatching { vm.memoryItems().size }.getOrDefault(0) }
    }
    val currentModelLabel = vm.model?.name?.ifBlank { vm.model?.id }.orEmpty()
        .ifBlank { "尚未选择模型 · 点此配置" }
    val groups = remember(currentModelLabel) { buildSettingsGroups("当前：$currentModelLabel") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Companion Profile Card
        item(key = "profile_card") {
            MuseCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                contentPadding = PaddingValues(16.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Image(
                            painterResource(PetPreferences.avatarResId(characterId)),
                            assistantName,
                            Modifier.size(60.dp).clip(CircleShape),
                            contentScale = ContentScale.Crop
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(assistantName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text(
                                if (BuildConfig.DOG_ONLY) {
                                    "v${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE} · 纯享胖嘟狗"
                                } else {
                                    "v${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE} · 点击下方切换形象"
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalButton(
                            onClick = { open("updates") },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("更新", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (false) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("dog" to "胖嘟狗").forEach { (id, label) ->
                                val selected = characterId == id
                                val chipInt = remember(id) { MutableInteractionSource() }
                                Surface(
                                    onClick = { petPrefs.characterId = id },
                                    interactionSource = chipInt,
                                    shape = RoundedCornerShape(13.dp),
                                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(
                                        if (selected) 1.2.dp else 0.5.dp,
                                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                                    ),
                                    modifier = Modifier.weight(1f).musePressScale(chipInt, targetScale = 0.96f)
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Image(painterResource(PetPreferences.avatarResId(id)), label, Modifier.size(22.dp).clip(CircleShape), contentScale = ContentScale.Crop)
                                        Spacer(Modifier.width(5.dp))
                                        Text(label, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QuickStatChip("桌面宠物", "3D 陪伴", Icons.Outlined.Pets, Modifier.weight(1f)) { open("pet") }
                        QuickStatChip("我的记忆", "$memoryCount 条", Icons.Outlined.Psychology, Modifier.weight(1f)) { open("memory") }
                        QuickStatChip("用量费用", "统计", Icons.Outlined.Analytics, Modifier.weight(1f)) { open("usage") }
                    }
                }
            }
        }

        groups.forEach { (groupTitle, items) ->
            item(key = "grp_hdr:$groupTitle") {
                MuseSectionTitle(groupTitle, modifier = Modifier.padding(top = 2.dp))
            }
            item(key = "grp_card:$groupTitle") {
                SettingsGroupCard(items = items, open = open)
            }
        }
        item(key = "me_bottom_pad") { Spacer(Modifier.height(10.dp)) }
    }
}

@Composable
private fun QuickStatChip(
    title: String,
    value: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.musePressScale(interaction, targetScale = 0.96f),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(value, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private data class SettingRowItem(
    val route: String,
    val title: String,
    val subtitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: androidx.compose.ui.graphics.Color
)

private fun buildSettingsGroups(modelSummary: String): List<Pair<String, List<SettingRowItem>>> = listOf(
    "模型与对话" to listOf(
        SettingRowItem("connections", "模型与账号连接", modelSummary, Icons.Outlined.Layers, androidx.compose.ui.graphics.Color(0xFF5243E8)),
        SettingRowItem("library", "模型库与最新排序", "最新模型优先展示，一键刷新列表", Icons.Outlined.AutoAwesome, androidx.compose.ui.graphics.Color(0xFF7C3AED)),
        SettingRowItem("model_characters", "AI 娘形象", "为不同模型分配专属立绘与人设", Icons.Outlined.Face, androidx.compose.ui.graphics.Color(0xFFDB2777)),
        SettingRowItem("context", "上下文与自动压缩", "默认 128K 窗口，支持自定义上限", Icons.Outlined.Tune, androidx.compose.ui.graphics.Color(0xFF0284C7)),
        SettingRowItem("pangdu_account", "账号同步与托管", "胖嘟统一账号与云端配置", Icons.Outlined.AccountCircle, androidx.compose.ui.graphics.Color(0xFF4F46E5))
    ),
    "权限与自动化" to listOf(
        SettingRowItem("permissions", "权限与手机控制", "支持自用一键放开，金融支付硬拦截", Icons.Outlined.AdminPanelSettings, androidx.compose.ui.graphics.Color(0xFF2563EB)),
        SettingRowItem("execution", "后台执行与无线调试", "Mika 虚拟屏、Shizuku 与无线 ADB", Icons.Outlined.Terminal, androidx.compose.ui.graphics.Color(0xFF059669)),
        SettingRowItem("privacy", "生活数据授权", "取件码、账单与隐私边界管理", Icons.Outlined.VerifiedUser, androidx.compose.ui.graphics.Color(0xFF0D9488)),
        SettingRowItem("affiliate", "生活服务接口", "比价查券与本地生活扩展配置", Icons.Outlined.ShoppingBag, androidx.compose.ui.graphics.Color(0xFFD97706))
    ),
    "语音与外观" to listOf(
        SettingRowItem("voice", "语音与唤醒", "离线唤醒词、朗读与实时语音通话", Icons.Outlined.GraphicEq, androidx.compose.ui.graphics.Color(0xFFE11D48)),
        SettingRowItem("personalization", "称呼、音色与主题色", "自定义昵称、回复风格与主色调", Icons.Outlined.Palette, androidx.compose.ui.graphics.Color(0xFF9333EA)),
        SettingRowItem("appearance", "深色模式与外观", "跟随系统 / 浅色 / 深色与动效设置", Icons.Outlined.DarkMode, androidx.compose.ui.graphics.Color(0xFF475569))
    ),
    "系统与更新" to listOf(
        SettingRowItem("updates", "检查版本更新", "应用内验签直装更新（v${BuildConfig.VERSION_NAME}）", Icons.Outlined.SystemUpdate, androidx.compose.ui.graphics.Color(0xFF16A34A)),
        SettingRowItem("advanced", "高级设置与任务规则", "任务上限、控制诊断与开发者项", Icons.Outlined.Settings, androidx.compose.ui.graphics.Color(0xFF64748B)),
        SettingRowItem("feedback", "反馈与建议", "提交问题记录或功能想法", Icons.Outlined.Feedback, androidx.compose.ui.graphics.Color(0xFFEA580C)),
        SettingRowItem("about", "关于胖嘟", "自主商业双许可（GPL-3.0）与版本信息", Icons.Outlined.Info, androidx.compose.ui.graphics.Color(0xFF6B7280))
    )
)

@Composable
private fun SettingsGroupCard(items: List<SettingRowItem>, open: (String) -> Unit) {
    MuseCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            items.forEachIndexed { idx, item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { open(item.route) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MuseIconBadge(item.icon, item.tint, size = 36)
                    Column(Modifier.padding(horizontal = 12.dp).weight(1f)) {
                        Text(item.title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text(
                            item.subtitle,
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
                }
                if (idx < items.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 62.dp, end = 14.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupedBody(
    modelSummary: String,
    open: (String) -> Unit,
    embedded: Boolean = false
) {
    val groups = remember(modelSummary) { buildSettingsGroups(modelSummary) }
    val content: @Composable ColumnScope.() -> Unit = {
        groups.forEach { (groupTitle, items) ->
            MuseSectionTitle(groupTitle, modifier = Modifier.padding(top = 2.dp))
            SettingsGroupCard(items = items, open = open)
        }
    }

    if (embedded) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            groups.forEach { (groupTitle, items) ->
                item(key = "shdr:$groupTitle") { MuseSectionTitle(groupTitle) }
                item(key = "scard:$groupTitle") { SettingsGroupCard(items = items, open = open) }
            }
        }
    }
}

@Composable
internal fun AdvancedSettings(open: (String) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("tasks" to "任务执行规则", "control_demo" to "控制诊断", "background" to "后台执行与配对").forEach { (route, title) ->
            TextButton(onClick = { open(route) }, modifier = Modifier.fillMaxWidth()) {
                Text(title, Modifier.weight(1f)); Icon(Icons.Outlined.ChevronRight, null)
            }
        }
    }
}

@Composable
internal fun MemoryScreen(vm: AssistantViewModel) {
    val context = LocalContext.current
    val petPrefs = remember { PetPreferences(context) }
    val charId = petPrefs.characterId
    val charName = PetPreferences.characterName(charId)

    var input by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var selectedKind by remember { mutableStateOf<MemoryKind?>(null) }
    var showArchived by remember { mutableStateOf(false) }
    var confirmClearAll by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importJsonInput by remember { mutableStateOf("") }
    var statusBanner by remember { mutableStateOf("") }

    val items = remember(vm.memoryRevision, showArchived) { vm.memoryItems(includeArchived = showArchived) }
    val relationship = remember(vm.memoryRevision, charId) { vm.relationshipFor(charId) }
    var nicknameInput by remember(relationship.nicknameForUser) { mutableStateOf(relationship.nicknameForUser.ifBlank { "主人" }) }

    val filtered = remember(items, searchQuery, selectedKind, showArchived) {
        items.filter { item ->
            val statusMatch = if (showArchived) item.status == "archived" else item.status == "active"
            val kindMatch = selectedKind == null || item.kind == selectedKind
            val queryMatch = searchQuery.isBlank() || item.content.contains(searchQuery, ignoreCase = true)
            statusMatch && kindMatch && queryMatch
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("我的记忆", style = MaterialTheme.typography.titleLarge)
        Text(
            "胖嘟记住的偏好与日常小事只存在这台手机上，你可以随时查看、修改、导出或清空。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (statusBanner.isNotBlank()) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(statusBanner, Modifier.padding(10.dp), fontSize = 12.sp)
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(painterResource(PetPreferences.avatarResId(charId)), charName, Modifier.size(48.dp))
                    Column(Modifier.weight(1f)) {
                        Text("与 $charName 的默契 · ${relationship.stage}", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("亲密度 ${relationship.closeness}/100 · 相伴 ${relationship.streakDays} 天", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = nicknameInput,
                        onValueChange = { nicknameInput = it.take(20) },
                        label = { Text("对你的称呼") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        vm.updateRelationshipNickname(charId, nicknameInput.trim().ifBlank { "主人" })
                        statusBanner = "已更新称呼为“${nicknameInput.trim().ifBlank { "主人" }}”。"
                    }) { Text("保存") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                label = { Text("添加一条记忆（例如：我喜欢生椰拿铁）") },
                maxLines = 3
            )
            Button(
                onClick = {
                    vm.addMemoryItem(input, selectedKind ?: MemoryKind.PREFERENCE)
                    input = ""
                    statusBanner = "已记入本机记忆。"
                },
                enabled = input.isNotBlank()
            ) { Text("记住") }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("搜索记忆内容…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = !showArchived && selectedKind == null, onClick = { showArchived = false; selectedKind = null }, label = { Text("全部") })
            MemoryKind.entries.forEach { k ->
                FilterChip(
                    selected = !showArchived && selectedKind == k,
                    onClick = { showArchived = false; selectedKind = k },
                    label = { Text(k.label) }
                )
            }
            FilterChip(selected = showArchived, onClick = { showArchived = !showArchived }, label = { Text("已归档") })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                val json = vm.exportMemoriesJson()
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_SUBJECT, "胖嘟记忆备份.json")
                    putExtra(Intent.EXTRA_TEXT, json)
                }
                context.startActivity(Intent.createChooser(sendIntent, "导出记忆备份"))
            }) { Text("导出备份", fontSize = 12.sp) }

            OutlinedButton(onClick = { showImportDialog = true }) { Text("导入备份", fontSize = 12.sp) }

            TextButton(onClick = { confirmClearAll = true }) {
                Text("清空全部", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }

        if (filtered.isEmpty()) {
            Text("暂无匹配的记忆条目。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            filtered.forEach { memory ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(memory.content, fontSize = 13.sp)
                            Text(
                                "${memory.kind.label}${if (memory.pinned) " · 已置顶" else ""}${if (memory.eventDate != null) " · ${memory.eventDate}" else ""}",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { vm.togglePinMemoryItem(memory.id) }) {
                            Icon(
                                if (memory.pinned) Icons.Outlined.PushPin else Icons.Outlined.BookmarkBorder,
                                contentDescription = if (memory.pinned) "取消置顶" else "置顶",
                                tint = if (memory.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { vm.deleteMemoryItem(memory.id) }) {
                            Icon(Icons.Outlined.DeleteOutline, "删除记忆")
                        }
                    }
                }
            }
        }
    }

    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text("确认清空全部记忆？") },
            text = { Text("清空后本机保存的所有记忆都将被删除，无法恢复（建议先导出备份）。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearAll = false
                    vm.clearAllMemories()
                    statusBanner = "已清空全部记忆。"
                }) { Text("确认清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearAll = false }) { Text("取消") }
            }
        )
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("导入记忆备份") },
            text = {
                OutlinedTextField(
                    value = importJsonInput,
                    onValueChange = { importJsonInput = it },
                    label = { Text("粘贴导出的记忆备份内容") },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val count = vm.importMemoriesJson(importJsonInput)
                        showImportDialog = false
                        importJsonInput = ""
                        statusBanner = "已成功导入 $count 条记忆。"
                    },
                    enabled = importJsonInput.isNotBlank()
                ) { Text("导入") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
internal fun KnowledgeLibraryScreen() {
    val context = LocalContext.current
    val store = remember { KnowledgeLibraryStore(context) }
    val braveCredentials = remember(context) { BraveSearchCredentialStore(context) }
    val scope = rememberCoroutineScope()
    var chunks by remember { mutableStateOf(store.listAll()) }
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var braveKey by remember { mutableStateOf("") }
    var braveConfigured by remember { mutableStateOf(false) }
    var braveLoadFinished by remember { mutableStateOf(false) }
    var braveBusy by remember { mutableStateOf(false) }
    var braveLoadFailed by remember { mutableStateOf(false) }
    var braveNote by remember { mutableStateOf("") }

    LaunchedEffect(braveCredentials) {
        val result = withContext(Dispatchers.IO) { runCatching { braveCredentials.load() != null } }
        result.onSuccess { braveConfigured = it }
            .onFailure { braveLoadFailed = true; braveNote = "Brave 凭据无法读取，现有文件已保留。删除损坏凭据后才能重新配置。" }
        braveLoadFinished = true
    }

    val displayed = remember(chunks, query) {
        if (query.isBlank()) chunks else store.search(query, 20)
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("本机资料库", style = MaterialTheme.typography.titleLarge)
        Text("放入常用的参考资料、笔记或说明文档，聊天时胖嘟会自动按需查阅。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Brave Search 联网搜索", style = MaterialTheme.typography.titleSmall)
                Text("单独填写 Brave Search API Key。胖嘟只会把它发送到 api.search.brave.com，验证时会搜索“${BraveSearchApi.TEST_QUERY}”。密钥使用 Android Keystore 加密保存在本机。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(when { !braveLoadFinished -> "正在读取安全凭据…"; braveConfigured -> "已配置独立 Brave 凭据"; else -> "尚未配置" }, fontSize = 12.sp,
                    color = if (braveConfigured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = braveKey, onValueChange = { braveKey = it.take(4096) },
                    label = { Text("Brave Search API Key") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), enabled = !braveBusy && !braveLoadFailed,
                    modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        val candidate = braveKey.trim()
                        if (candidate.isBlank()) { braveNote = "请先填写 Brave Search API Key。"; return@Button }
                        braveBusy = true; braveNote = "正在验证…"
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    val response = BraveSearchApi.execute(BraveSearchApi.TEST_QUERY, candidate)
                                    val message = BraveSearchApi.validationMessage(response)
                                    if (!response.successful || message != "密钥验证成功。") return@runCatching false to message
                                    braveCredentials.save(candidate)
                                    true to message
                                }.getOrElse { false to "验证失败，凭据未保存。请检查网络、密钥和本机存储。" }
                            }
                            braveConfigured = result.first || braveConfigured
                            if (result.first) braveKey = ""
                            braveNote = result.second
                            braveBusy = false
                        }
                    }, enabled = braveLoadFinished && !braveBusy && !braveLoadFailed) { Text(if (braveBusy) "正在验证…" else "验证并保存") }
                    if (braveConfigured || braveLoadFailed) OutlinedButton(onClick = {
                        braveBusy = true
                        scope.launch {
                            val cleared = withContext(Dispatchers.IO) { runCatching { braveCredentials.clear(); true }.getOrDefault(false) }
                            if (cleared) { braveConfigured = false; braveLoadFailed = false; braveKey = ""; braveNote = "Brave Search 凭据已删除。" }
                            else braveNote = "删除失败；请检查本机存储后重试。"
                            braveBusy = false
                        }
                    }, enabled = braveLoadFinished && !braveBusy) { Text("删除凭据") }
                }
                if (braveNote.isNotBlank()) Text(braveNote, fontSize = 12.sp,
                    color = if (braveNote.contains("成功") || braveNote.contains("已删除")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (note.isNotBlank()) {
            Text(note, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        }

        OutlinedTextField(title, { title = it }, label = { Text("资料标题") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(body, { body = it }, label = { Text("资料正文") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth())
        Button(
            onClick = {
                val added = store.addDocument(title.trim().ifBlank { "未命名资料" }, body)
                chunks = store.listAll()
                title = ""; body = ""
                note = "已保存 $added 段资料内容。"
            },
            enabled = body.isNotBlank()
        ) { Text("存入资料库") }

        HorizontalDivider()
        OutlinedTextField(query, { query = it }, label = { Text("搜索已存资料…") }, singleLine = true, modifier = Modifier.fillMaxWidth())

        if (displayed.isEmpty()) {
            Text("暂无已保存的资料。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            displayed.forEach { chunk ->
                Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(chunk.title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text(chunk.content, fontSize = 12.sp, maxLines = 4)
                        }
                        IconButton(onClick = { store.delete(chunk.id); chunks = store.listAll() }) {
                            Icon(Icons.Outlined.DeleteOutline, "删除资料")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppearanceScreen(vm: AssistantViewModel, dark: Boolean, change: (Boolean) -> Unit) {
    val context = LocalContext.current
    val petPrefs = remember { PetPreferences(context) }
    val systemDark = isSystemInDarkTheme()
    var themeMode by remember { mutableStateOf(petPrefs.themeMode) }
    var reduceMotion by remember { mutableStateOf(petPrefs.reduceMotion) }
    var style by remember { mutableStateOf(vm.data.assistantStyle) }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("深色模式与动效", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system" to "跟随系统", "light" to "浅色模式", "dark" to "深色模式").forEach { (mode, label) ->
                FilterChip(
                    selected = themeMode == mode,
                    onClick = {
                        themeMode = mode
                        petPrefs.themeMode = mode
                        change(when (mode) {
                            "dark" -> true
                            "light" -> false
                            else -> systemDark
                        })
                    },
                    label = { Text(label) }
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("减少动画", fontSize = 14.sp)
                Text("简化界面动效，暂停角色动画预览", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = reduceMotion, onCheckedChange = { reduceMotion = it; petPrefs.reduceMotion = it })
        }
        HorizontalDivider()
        OutlinedTextField(style, { style = it }, Modifier.fillMaxWidth(), label = { Text("对话风格与补充设定") }, minLines = 3)
        Button(onClick = { vm.setStyle(style) }) { Text("保存风格") }
    }
}

@Composable
internal fun AboutScreen(onNavigate: (String) -> Unit = {}, onReplayOnboarding: () -> Unit = {}) {
    val context = LocalContext.current
    val petRev by PetPreferences.revision.collectAsState()
    val charId = remember(petRev) { PetPreferences(context).characterId }
    var viewingFile by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showFoundationNotices by remember { mutableStateOf(false) }

    val components = remember {
        runCatching {
            val json = context.assets.open("licenses/index.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val filesArr = o.optJSONArray("files") ?: JSONArray()
                Triple(
                    o.optString("name") + " (" + o.optString("version") + ")",
                    o.optString("license") + " · " + o.optString("usage"),
                    (0 until filesArr.length()).map { filesArr.getString(it) }
                )
            }
        }.getOrDefault(emptyList())
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Image(
                painter = painterResource(PetPreferences.avatarResId(charId)),
                contentDescription = "胖嘟",
                modifier = Modifier.size(68.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("胖嘟 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.headlineSmall)
                Text(
                    if (BuildConfig.OPEN_SOURCE_MODE) "开源自托管跨设备 AI 工作台 · 60FPS 原生远控" else "多模型 AI 聊天与跨设备工作台",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "版权所有 © 2026 胖嘟（Pangdu）· 自主商业双许可",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "开源许可：GNU GPL-3.0 + 胖嘟商业双许可（闭源商用须获授权 · 零 AGPL）",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onReplayOnboarding) { Text("新手引导", fontSize = 12.sp) }
            OutlinedButton(onClick = {
                val privacyEntries = cn.pocket.assistant.privacy.PrivacyCenter.get(context).ledger.load()
                val logs = privacyEntries.map { "${it.time}: [${it.app}] ${it.what} (${it.purpose})" }
                val zipBytes = DiagnosticExporter.buildDiagnosticZipBytes(
                    BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, logs,
                    privacyEntries.size
                )
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "胖嘟诊断日志")
                    putExtra(Intent.EXTRA_TEXT, "胖嘟诊断包（已自动脱敏，${zipBytes.size} 字节）\n" + logs.takeLast(20).joinToString("\n") { line -> DiagnosticExporter.redact(line) })
                }
                context.startActivity(Intent.createChooser(sendIntent, "分享诊断日志"))
            }) { Text("导出诊断日志", fontSize = 12.sp) }
        }

        HorizontalDivider()
        Text("自主商业版权与 GPL-3.0 双许可声明", style = MaterialTheme.typography.titleMedium)
        Text(
            "胖嘟（Pangdu）全端软件、AI 工作台与 PangduStream v1（60FPS 跨设备远控 / 打洞 / 中继 / 电脑控手机内核）均由胖嘟 100% 独立自主研发（零第三方 AGPL 传染依赖），依法享有完整自主著作权与商业许可权利。\n• 社区开源许可：采用 GNU GPL-3.0（个人学习与开源使用免费；任何修改并分发本软件的衍生版本须按 GPL-3.0 同步开源全部代码）。\n• 商业授权许可：企业或个人如需闭源商用、定制 OEM 或商业发行，须向胖嘟（Pangdu）获取正式商业授权；品牌名称、Logo 与专属素材商标权益归胖嘟独家所有。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        val primaryNotice = components.firstOrNull()
        val foundationNotices = if (components.size > 1) components.drop(1) else emptyList()

        if (primaryNotice != null) {
            val (title, subtitle, files) = primaryNotice
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    Text(subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        files.forEach { fileName ->
                            OutlinedButton(
                                onClick = {
                                    val content = runCatching {
                                        context.assets.open("licenses/$fileName").bufferedReader().use { it.readText() }
                                    }.getOrDefault("无法读取 $fileName")
                                    viewingFile = fileName to content
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text(
                                    when (fileName) {
                                        "PANGDU-NOTICE.txt" -> "胖嘟商业双许可声明"
                                        "PANGDU-GPL-3.0.txt" -> "GPL-3.0 商业双许可说明"
                                        "GPL-3.0.txt" -> "GNU GPL-3.0 原文"
                                        "THIRD_PARTY_NOTICES.md" -> "基础库合规汇总"
                                        else -> fileName
                                    },
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        if (foundationNotices.isNotEmpty()) {
            OutlinedButton(
                onClick = { showFoundationNotices = !showFoundationNotices },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    if (showFoundationNotices) "收起编译期基础运行库合规致谢" else "查看编译期基础运行库合规致谢（${foundationNotices.size} 项）",
                    fontSize = 12.sp
                )
            }
        }

        if (showFoundationNotices) {
            foundationNotices.forEach { (title, subtitle, files) ->
                Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            files.forEach { fileName ->
                                OutlinedButton(
                                    onClick = {
                                        val content = runCatching {
                                            context.assets.open("licenses/$fileName").bufferedReader().use { it.readText() }
                                        }.getOrDefault("无法读取 $fileName")
                                        viewingFile = fileName to content
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text(fileName, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    viewingFile?.let { (fileName, content) ->
        AlertDialog(
            onDismissRequest = { viewingFile = null },
            title = { Text(fileName, fontSize = 14.sp) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(content, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { viewingFile = null }) { Text("关闭") }
            }
        )
    }
}
