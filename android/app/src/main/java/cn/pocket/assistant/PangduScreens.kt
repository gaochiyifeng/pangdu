package cn.pocket.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import cn.pocket.assistant.core.*
import cn.pocket.assistant.cards.CardParser
import cn.pocket.assistant.ui.CardContent
import cn.pocket.assistant.pet.*
import cn.pocket.assistant.tasks.StreamingPreview
import cn.pocket.assistant.ui.*
import cn.pocket.assistant.voice.*
import cn.pocket.assistant.attachments.AttachmentKind
import kotlinx.coroutines.launch

@Composable
internal fun PangduApp(
    vm: AssistantViewModel,
    requestedAction: String,
    actionNumber: Int,
    incomingShareText: String? = null,
    onShareConsumed: () -> Unit = {}
) {
    // Skip composing navigation, permission launchers and actions against an empty database.
    // A failed restore also clears loading, so the normal storage warning remains reachable.
    if (vm.loading) {
        Box(Modifier.fillMaxSize().testTag("chat-restoring")) {
            MuseLoadingSplash(dark = isSystemInDarkTheme())
        }
        return
    }
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var navigation by rememberSaveable(stateSaver = listSaver<NavigationHistory, String>(save = { it.pages }, restore = { NavigationHistory(it) })) { mutableStateOf(NavigationHistory()) }
    var lastNavDepth by remember { mutableIntStateOf(navigation.pages.size) }
    var navForward by remember { mutableStateOf(true) }
    val page = navigation.current
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val screenState = rememberSaveableStateHolder()
    val rootTabs = remember { listOf("chat", "devices", "extensions", "me") }
    val isRootTab = page in rootTabs
    var drawer by remember { mutableStateOf<String?>(null) }
    var lastDrawerSide by remember { mutableStateOf("left") }
    if (drawer != null) lastDrawerSide = drawer!!
    var showNavInActiveChat by rememberSaveable { mutableStateOf(false) }
    val hasActiveChat = vm.history.isNotEmpty() || vm.busy ||
        vm.data.taskRuns[vm.data.activeConversationKey].orEmpty().isNotEmpty()
    LaunchedEffect(vm.history.size, vm.busy, vm.data.activeConversationKey) {
        if (hasActiveChat) showNavInActiveChat = false
    }
    val immersiveChat = page == "chat" && hasActiveChat && !showNavInActiveChat
    val pagerState = rememberPagerState(
        initialPage = rootTabs.indexOf(page).coerceAtLeast(0),
        pageCount = { rootTabs.size }
    )
    fun open(route: String) {
        navForward = true
        lastNavDepth = navigation.pages.size
        navigation = navigation.open(route)
    }
    fun selectTab(tab: String) {
        drawer = null
        if (tab == "chat" && page == "chat" && hasActiveChat && showNavInActiveChat) {
            showNavInActiveChat = false
            return
        }
        navForward = false
        lastNavDepth = navigation.pages.size
        navigation = navigation.switchTab(tab)
    }
    fun goBack() {
        navForward = false
        lastNavDepth = navigation.pages.size
        navigation = navigation.back()
    }

    val petPrefs = remember { PetPreferences(context) }
    val modelCharacters = remember(context) { ModelCharacters(context) }
    if (modelCharacters.loading && (modelCharacters.enabled || page == "model_characters")) {
        LaunchedEffect(modelCharacters) { modelCharacters.load() }
    }
    val petRev by PetPreferences.revision.collectAsState()
    val characterId = remember(petRev) { petPrefs.characterId }
    val reduceMotion = remember(petRev) { petPrefs.reduceMotion }
    LaunchedEffect(page, reduceMotion) {
        val idx = rootTabs.indexOf(page)
        if (idx >= 0 && pagerState.currentPage != idx) {
            if (!reduceMotion && kotlin.math.abs(pagerState.currentPage - idx) == 1) {
                pagerState.animateScrollToPage(
                    idx,
                    animationSpec = spring(dampingRatio = 0.92f, stiffness = 500f)
                )
            } else {
                pagerState.scrollToPage(idx)
            }
        }
    }
    val themeMode = remember(petRev) { petPrefs.themeMode }
    val sysDark = isSystemInDarkTheme()
    var dark by remember(themeMode, sysDark) {
        mutableStateOf(
            when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> sysDark
            }
        )
    }
    var showOnboarding by rememberSaveable { mutableStateOf(false) }
    var showModelInfo by remember { mutableStateOf(false) }
    var showSearchDialog by remember { mutableStateOf(false) }

    var startWake by rememberSaveable { mutableStateOf(false) }
    var startCall by rememberSaveable { mutableStateOf(false) }
    val personal = remember { PersonalizationPreferences(context) }
    val personalRevision by personal.revision.collectAsState()
    val assistantName = remember(personalRevision, characterId) {
        val custom = personal.name
        if (custom == "胖嘟") "胖嘟狗" else custom
    }
    val accent = remember(personalRevision) { personal.accentHex }
    val speaking by SpeechOutput.playing.collectAsState()
    val backgroundWork by BackgroundWorkRegistry.state.collectAsState()
    var showTopModelSheet by remember { mutableStateOf(false) }

    // Background pre-warm paired PCs & keep-alive foreground service on app start
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            cn.pocket.assistant.pc.PcDirectBridge.refreshSavedComputers(context)
            if (cn.pocket.assistant.pc.PcDirectBridge.isKeepAliveEnabled(context)) {
                cn.pocket.assistant.pc.PcKeepAliveService.sync(context)
                cn.pocket.assistant.pc.PcDirectBridge.preWarmAllAsync(context)
            }
        }
    }

    LaunchedEffect(dark) {
        (context as? Activity)?.let { activity ->
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { ChatDictationAudio.cancelActive(); if (startCall) VoiceService.startCall(context) else VoiceService.start(context, startWake) } else vm.notify("麦克风未授权，可继续打字聊天。")
    }
    fun voice(wake: Boolean = false, call: Boolean = false) {
        ChatDictationAudio.cancelActive()
        startWake = wake; startCall = call
        if (call) { open("call"); if (VoiceState.callActive) return }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { if (call) VoiceService.startCall(context) else VoiceService.start(context, wake) }
        else microphone.launch(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(actionNumber) { when (requestedAction) {
        PetController.ACTION_OPEN_VOICE -> voice(call = true)
        PetController.ACTION_OPEN_SETTINGS -> open("pet")
        "open_updates" -> { drawer = null; open("updates") }
    } }
    BackHandler(drawer != null || navigation.canGoBack || immersiveChat) {
        when {
            drawer != null -> drawer = null
            immersiveChat -> showNavInActiveChat = true
            else -> goBack()
        }
    }

    PocketTheme(dark, accent) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().systemBarsPadding().displayCutoutPadding().imePadding()) {
                Column(Modifier.fillMaxSize()) {
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            Modifier.fillMaxWidth().height(52.dp)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (page == "chat" || !isRootTab) {
                                IconButton(
                                    onClick = {
                                        when {
                                            !isRootTab -> backDispatcher?.onBackPressed()
                                            else -> drawer = "left"
                                        }
                                    },
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Icon(
                                        if (!isRootTab) Icons.AutoMirrored.Outlined.ArrowBack else Icons.Outlined.Menu,
                                        if (!isRootTab) "返回上一页" else "打开会话侧栏",
                                        modifier = Modifier.size(21.dp)
                                    )
                                }
                            } else {
                                Spacer(Modifier.width(8.dp))
                            }
                            if (page == "chat") {
                                // Clean editorial Model Picker Pill with whisper-soft diffused shadow
                                val modelLabel = vm.model?.name?.ifBlank { vm.model?.id.orEmpty() }
                                    ?: manufacturers.firstOrNull { it.id == vm.selected?.connection?.platformId }?.name
                                    ?: "选择模型"
                                val pillInteraction = remember { MutableInteractionSource() }
                                val isDarkBar = MaterialTheme.colorScheme.background.luminance() < 0.4f
                                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                    Surface(
                                        onClick = { showTopModelSheet = true },
                                        interactionSource = pillInteraction,
                                        modifier = Modifier
                                            .musePressScale(pillInteraction, targetScale = 0.96f)
                                            .shadow(
                                                elevation = if (isDarkBar) 3.dp else 8.dp,
                                                shape = RoundedCornerShape(999.dp),
                                                ambientColor = Color(0xFF141824).copy(alpha = if (isDarkBar) 0.35f else 0.05f),
                                                spotColor = Color(0xFF141824).copy(alpha = if (isDarkBar) 0.4f else 0.07f),
                                                clip = false
                                            ),
                                        shape = RoundedCornerShape(999.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(
                                            0.6.dp,
                                            if (isDarkBar) Color.White.copy(alpha = 0.09f)
                                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                                        )
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            if (vm.busy || VoiceState.active) {
                                                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp)
                                            } else {
                                                Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                                            }
                                            Text(
                                                modelLabel,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                letterSpacing = (-0.15).sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 170.dp)
                                            )
                                            Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            } else {
                                AnimatedContent(
                                    targetState = pageTitle(page),
                                    transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(110)) },
                                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                                    label = "topbar-title"
                                ) { titleText ->
                                    Text(
                                        titleText,
                                        fontSize = if (isRootTab) 18.sp else 16.5.sp,
                                        fontWeight = if (isRootTab) FontWeight.Bold else FontWeight.SemiBold,
                                        letterSpacing = (-0.25).sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (page == "chat") {
                                var expanded by remember { mutableStateOf(false) }
                                if (hasActiveChat) {
                                    IconButton(
                                        onClick = { showNavInActiveChat = !showNavInActiveChat },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            if (showNavInActiveChat) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.KeyboardArrowUp,
                                            if (showNavInActiveChat) "收起底栏" else "唤出底栏",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                                if (!vm.taskRunning && !VoiceState.callActive && backgroundWork.isEmpty()) {
                                    IconButton(
                                        enabled = vm.chatAvailable,
                                        onClick = { ChatDictationAudio.cancelActive(); vm.newChat(); showNavInActiveChat = false },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(Icons.Outlined.EditNote, "新建对话", modifier = Modifier.size(20.dp))
                                    }
                                }
                                Box {
                                    IconButton(onClick = { expanded = true }, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.Outlined.MoreHoriz, "更多对话操作", modifier = Modifier.size(20.dp))
                                    }
                                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                                        DropdownMenuItem(text = { Text("刷新模型列表") }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) },
                                            enabled = !vm.refreshingModels && !vm.busy, onClick = { expanded = false; vm.refreshModels() })
                                        DropdownMenuItem(text = { Text("搜索对话") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                                            onClick = { expanded = false; showSearchDialog = true })
                                        DropdownMenuItem(text = { Text("导出对话") }, leadingIcon = { Icon(Icons.Outlined.Share, null) },
                                            enabled = vm.history.isNotEmpty(), onClick = {
                                                expanded = false
                                                val send = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/markdown"
                                                    putExtra(Intent.EXTRA_SUBJECT, "胖嘟对话记录.md")
                                                    putExtra(Intent.EXTRA_TEXT, vm.exportCurrentConversationMarkdown())
                                                }
                                                context.startActivity(Intent.createChooser(send, "导出对话记录"))
                                            })
                                        DropdownMenuItem(text = { Text("模型详情") }, leadingIcon = { Icon(Icons.Outlined.Info, null) },
                                            enabled = vm.model != null, onClick = { expanded = false; showModelInfo = true })
                                        DropdownMenuItem(text = { Text("检查更新") }, leadingIcon = { Icon(Icons.Outlined.SystemUpdate, null) },
                                            onClick = { expanded = false; open("updates") })
                                        DropdownMenuItem(text = { Text("使用引导") }, leadingIcon = { Icon(Icons.Outlined.HelpOutline, null) },
                                            onClick = { expanded = false; showOnboarding = true })
                                    }
                                }
                            } else if (page == "devices") {
                                FilledTonalButton(
                                    onClick = { openComputer(context, autoScan = true) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.height(34.dp)
                                ) {
                                    Icon(Icons.Outlined.QrCodeScanner, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("扫一扫", fontSize = 12.sp)
                                }
                            } else if (page == "me") {
                                IconButton(onClick = { open("updates") }, modifier = Modifier.size(42.dp)) {
                                    Icon(Icons.Outlined.SystemUpdate, "检查更新")
                                }
                            }
                        }
                    }
                    if (!isRootTab) HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    if ((VoiceState.callActive && page != "call") || vm.taskRunning || vm.busy || speaking || backgroundWork.isNotEmpty() || vm.runningTaskCount > 0) {
                        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                            if (VoiceState.callActive && page != "call") IconButton(onClick = { open("call") }, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.Call, "返回语音通话", tint = MaterialTheme.colorScheme.primary) }
                            val count = vm.runningTaskCount + backgroundWork.size
                            TextButton(onClick = { open("task_center") }, modifier = Modifier.weight(1f)) {
                                Text(if (count > 0) "任务中心 · $count" else if (speaking) "正在朗读" else "任务中心", maxLines = 1)
                            }
                            if (vm.taskRunning) IconButton(onClick = vm::togglePause) {
                                Icon(if (vm.pauseRequested) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                                    if (vm.pauseRequested) "继续任务" else "暂停任务", tint = MaterialTheme.colorScheme.primary)
                            }
                            if (vm.busy || speaking || backgroundWork.isNotEmpty()) {
                                TextButton(onClick = {
                                    ChatDictationAudio.cancelActive()
                                    if (vm.busy || speaking) vm.stop() else BackgroundWorkRegistry.cancelAll()
                                }) {
                                    Icon(Icons.Outlined.Stop, "立即停止任务和播报", tint = MaterialTheme.colorScheme.error)
                                    Text("停止", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    if ((page.startsWith("vendor:") || page == "connections") && vm.connectionMessage.isNotBlank()) Text(vm.connectionMessage, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer).padding(8.dp), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Box(Modifier.weight(1f)) {
                        // Lazily pre-warm only adjacent root tab (beyondViewportPageCount = 1) for instant cold launch + silky switches.
                        HorizontalPager(
                            state = pagerState,
                            userScrollEnabled = false,
                            beyondViewportPageCount = 1,
                            modifier = Modifier.fillMaxSize()
                        ) { index ->
                            when (index) {
                                0 -> ChatScreen(
                                    vm = vm,
                                    assistantName = assistantName,
                                    welcomeName = personal.name,
                                    modelCharacters = modelCharacters,
                                    characterId = characterId,
                                    reduceMotion = reduceMotion,
                                    showModelControlsSheet = showTopModelSheet,
                                    onDismissModelControlsSheet = { showTopModelSheet = false },
                                    navigate = { open(it) },
                                    library = { open("library") },
                                    setup = { open("connections") },
                                    voice = { voice(call = true) }
                                )
                                1 -> DeviceHubScreen(vm, active = (page == "devices"), onSwitchToChat = { selectTab("chat") }) { open(it) }
                                2 -> ExtensionsHubScreen(vm) { open(it) }
                                else -> MeHubScreen(vm, assistantName, characterId, petPrefs) { open(it) }
                            }
                        }
                        val subRoute: String? = if (isRootTab) null else page
                        AnimatedContent(
                            targetState = subRoute,
                            transitionSpec = {
                                val pushing = when {
                                    initialState == null && targetState != null -> true
                                    initialState != null && targetState == null -> false
                                    else -> navForward
                                }
                                PangduMotion.subpageTransition(isForward = pushing, reduceMotion = reduceMotion)
                            },
                            modifier = Modifier.fillMaxSize(),
                            label = "subpage-transition"
                        ) { routePage ->
                            if (routePage != null) {
                                Surface(
                                    modifier = Modifier.fillMaxSize(),
                                    color = MaterialTheme.colorScheme.background
                                ) {
                                    screenState.SaveableStateProvider(routePage) {
                                        when {
                                            routePage.startsWith("vendor:") -> {
                                                val route = routePage.removePrefix("vendor:")
                                                VendorEditor(vm, manufacturers.first { it.id == route.substringBefore(':') },
                                                    route.substringAfter(':', "").takeIf { it.isNotBlank() })
                                            }
                                            routePage == "call" -> VoiceCallScreen(vm, assistantName, { voice(call = true) }, { VoiceService.stop(context); goBack() })
                                            routePage == "library" -> LibraryPage(vm, { goBack() }, { open("connections") })
                                            routePage == "connections" -> SettingsPage(vm) { open("vendor:$it") }
                                            routePage == "pangdu_account" -> cn.pocket.assistant.auth.PangduAccountScreen(vm) { vendor, id ->
                                                if (manufacturers.any { it.id == vendor }) open("vendor:" + vendor + (id?.let { ":$it" } ?: ""))
                                            }
                                            routePage == "permissions" -> PermissionScreen(vm, { open("execution") }, { open("connections") })
                                            routePage == "home" -> HomeControlScreen(vm.home, false, onAiEnabled = { vm.setPhoneTools(true) }) { open("ir_library") }
                                            routePage == "ir_library" -> IrCatalogScreen(vm.home) { allowAi ->
                                                if (allowAi) vm.setPhoneTools(true)
                                                goBack()
                                            }
                                            routePage == "integrations" -> IntegrationScreen(vm.phoneControlBusy)
                                            routePage == "telegram" -> cn.pocket.assistant.integrations.telegram.TelegramSettingsScreen()
                                            routePage == "multi_channels" -> cn.pocket.assistant.integrations.channels.MultiChannelSettingsScreen { open("telegram") }
                                            routePage == "affiliate" -> cn.pocket.assistant.affiliate.AffiliateSettingsScreen()
                                            routePage == "knowledge" -> KnowledgeLibraryScreen()
                                            routePage == "privacy" -> cn.pocket.assistant.privacy.PrivacySettingsScreen()
                                            routePage == "usage" -> UsageScreen(currentConversationId = vm.data.activeConversationKey)
                                            routePage == "background" -> EnhancedExecutionScreen { open("execution_help") }
                                            routePage == "execution" -> EnhancedExecutionScreen { open("execution_help") }
                                            routePage == "execution_help" -> ExecutionHelpScreen()
                                            routePage == "control_demo" -> ControlDemoScreen(vm)
                                            routePage == "tasks" -> TaskSettingsScreen(vm)
                                            routePage == "task_center" -> TaskCenterScreen(vm) { key -> if (vm.openConversation(key)) selectTab("chat") }
                                            routePage == "skills" -> cn.pocket.assistant.extensions.skills.SkillsScreen()
                                            routePage == "mcp" -> cn.pocket.assistant.extensions.mcp.McpScreen { goBack() }
                                            routePage == "github_explore" -> cn.pocket.assistant.extensions.GithubPluginExplorerScreen(onOpenMcp = { open("mcp") })
                                            routePage == "workbench" -> cn.pocket.assistant.workbench.WorkbenchSpacesScreen(vm) { promptPrefix ->
                                                vm.draft = promptPrefix
                                                selectTab("chat")
                                            }
                                            routePage == "relay_servers" -> cn.pocket.assistant.pc.RelayServersScreen()
                                            routePage == "context" -> ContextSettingsScreen(vm)
                                            routePage == "personalization" -> PersonalizationScreen(vm)
                                            routePage == "model_characters" -> ModelCharacterSettings(modelCharacters)
                                            routePage == "local_assistant" -> cn.pocket.assistant.localagent.LocalAssistantScreen()
                                            routePage == "life" -> LifeShortcuts(::open) { request ->
                                                vm.draft = listOf(vm.draft.trimEnd(), request).filter { it.isNotBlank() }.joinToString("\n")
                                                selectTab("chat")
                                            }
                                            routePage == "pet" -> PetSettingsPage()
                                            routePage == "memory" -> MemoryScreen(vm)
                                            routePage == "voice" -> VoiceSettings(vm) { voice(it) }
                                            routePage == "appearance" -> AppearanceScreen(vm, dark) { dark = it; vm.preferences.dark = it }
                                            routePage == "about" -> AboutScreen(onNavigate = { open(it) }, onReplayOnboarding = { showOnboarding = true })
                                            routePage == "updates" -> cn.pocket.assistant.updates.UpdateScreen()
                                            routePage == "feedback" -> cn.pocket.assistant.feedback.FeedbackScreen()
                                            routePage == "advanced" -> AdvancedSettingsScreen(vm, open = { open(it) }, onHelp = { open("execution_help") })
                                            else -> MeHubScreen(vm, assistantName, characterId, petPrefs) { open(it) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                    if (page == "chat" && hasActiveChat && drawer == null && !imeVisible) {
                        // Natural pull-up / swipe bar so user never has to hunt for a top-left exit arrow!
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { showNavInActiveChat = !showNavInActiveChat }
                                .pointerInput(Unit) {
                                    var dySum = 0f
                                    detectVerticalDragGestures(
                                        onDragStart = { dySum = 0f },
                                        onVerticalDrag = { _, dy -> dySum += dy },
                                        onDragEnd = {
                                            if (dySum < -24f) showNavInActiveChat = true
                                            else if (dySum > 24f) showNavInActiveChat = false
                                        }
                                    )
                                }
                                .padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier
                                    .width(34.dp)
                                    .height(3.5.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.outlineVariant)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (showNavInActiveChat) "下滑 / 点此收起底栏" else "上滑 / 点此唤出底栏",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    val showBottomBar = isRootTab && drawer == null && !immersiveChat && !imeVisible
                    AnimatedVisibility(
                        visible = showBottomBar,
                        enter = if (reduceMotion) fadeIn(tween(0)) else expandVertically(tween(150)) + fadeIn(tween(120)),
                        exit = if (reduceMotion) fadeOut(tween(0)) else shrinkVertically(tween(120)) + fadeOut(tween(90))
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                tonalElevation = 0.dp,
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            ) {
                                Row(
                                    Modifier.fillMaxSize().padding(horizontal = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    listOf(
                                        Triple("chat", "对话", Icons.Filled.ChatBubble to Icons.Outlined.ChatBubbleOutline),
                                        Triple("devices", "设备", Icons.Filled.Devices to Icons.Outlined.Devices),
                                        Triple("extensions", "扩展", Icons.Filled.AutoAwesome to Icons.Outlined.AutoAwesome),
                                        Triple("me", "我的", Icons.Filled.Person to Icons.Outlined.PersonOutline)
                                    ).forEach { (tabId, label, icons) ->
                                        val selected = page == tabId
                                        val tabInteraction = remember(tabId) { MutableInteractionSource() }
                                        val tint by animateColorAsState(
                                            targetValue = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            animationSpec = tween(160),
                                            label = "tab-tint-$tabId"
                                        )
                                        val pillBg by animateColorAsState(
                                            targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f) else Color.Transparent,
                                            animationSpec = tween(180),
                                            label = "tab-bg-$tabId"
                                        )
                                        val pillWidth by animateDpAsState(
                                            targetValue = if (selected) 48.dp else 24.dp,
                                            animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
                                            label = "tab-w-$tabId"
                                        )
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxHeight()
                                                .musePressScale(tabInteraction, targetScale = 0.94f)
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable(
                                                    interactionSource = tabInteraction,
                                                    indication = null,
                                                    onClick = {
                                                        if (!selected) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        selectTab(tabId)
                                                    }
                                                ),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .width(pillWidth)
                                                    .height(28.dp)
                                                    .clip(RoundedCornerShape(99.dp))
                                                    .background(pillBg),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    if (selected) icons.first else icons.second,
                                                    label,
                                                    modifier = Modifier.size(20.dp),
                                                    tint = tint
                                                )
                                            }
                                            Spacer(Modifier.height(2.dp))
                                            Text(
                                                label,
                                                fontSize = 11.sp,
                                                lineHeight = 12.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                color = tint
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (page == "chat" && drawer == null) {
                    Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().padding(top = 76.dp, bottom = 140.dp).width(14.dp).pointerInput(Unit) {
                        var travel = 0f
                        detectHorizontalDragGestures(onDragStart = { travel = 0f }, onHorizontalDrag = { _, x -> travel += x }, onDragEnd = { if (travel > 45) drawer = "left" })
                    })
                }
                AnimatedVisibility(
                    visible = drawer != null,
                    enter = fadeIn(tween(if (reduceMotion) 0 else 180)),
                    exit = fadeOut(tween(if (reduceMotion) 0 else 150)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .28f)).clickable { drawer = null })
                }
                val side = lastDrawerSide
                AnimatedVisibility(
                    visible = drawer != null,
                    enter = if (reduceMotion) fadeIn(tween(0)) else slideInHorizontally(
                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 460f),
                        initialOffsetX = { if (side == "left") -it else it }
                    ),
                    exit = if (reduceMotion) fadeOut(tween(0)) else slideOutHorizontally(
                        animationSpec = spring(dampingRatio = 0.90f, stiffness = 500f),
                        targetOffsetX = { if (side == "left") -it else it }
                    ),
                    modifier = Modifier.align(if (side == "left") Alignment.CenterStart else Alignment.CenterEnd)
                ) {
                    val drawerShape = if (side == "left") RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp)
                    else RoundedCornerShape(topStart = 26.dp, bottomStart = 26.dp)
                    Surface(
                        Modifier.widthIn(max = 316.dp).fillMaxWidth(.85f).fillMaxHeight(),
                        shape = drawerShape,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 18.dp
                    ) {
                        Column(Modifier.padding(18.dp).then(if (side == "right") Modifier.verticalScroll(rememberScrollState()) else Modifier.fillMaxHeight()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (side == "left") "会话与项目" else "我的胖嘟", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                IconButton(onClick = { drawer = null }) { Icon(Icons.Outlined.Close, "收起侧栏") }
                            }
                            if (side == "left") {
                                ConversationSidebar(vm.data, vm.loading, { ChatDictationAudio.cancelActive(); vm.newChat(); drawer = null }, { key -> ChatDictationAudio.cancelActive(); if (vm.openConversation(key)) drawer = null },
                            vm::archiveConversation, vm::restoreConversation, vm::deleteConversation, { route ->
                                drawer = null
                                if (route == "computer") openComputer(context) else open(route)
                            },
                                    ProjectActions(vm::selectProjectFilter, vm::createProject, vm::renameProject, vm::deleteProject, vm::moveConversationToProject), Modifier.weight(1f))
                            } else {
                        Image(painterResource(PetPreferences.avatarResId(characterId)), "胖嘟形象", Modifier.fillMaxWidth().height(124.dp))
                                // Open-source edition ships exclusively with the Pangdu Dog mascot.
                                HorizontalDivider()
                                TextButton(onClick = { open("pet"); drawer = null }, modifier = Modifier.fillMaxWidth()) {
                                    Text("桌面宠物", Modifier.weight(1f), fontSize = 14.sp)
                                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                }
                                TextButton(onClick = { open("memory"); drawer = null }, modifier = Modifier.fillMaxWidth()) {
                                    Text("记忆", Modifier.weight(1f), fontSize = 14.sp)
                                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                }
                                TextButton(onClick = { open("appearance"); drawer = null }, modifier = Modifier.fillMaxWidth()) {
                                    Text("外观", Modifier.weight(1f), fontSize = 14.sp)
                                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                }
                                TextButton(onClick = { open("settings"); drawer = null }, modifier = Modifier.fillMaxWidth()) {
                                    Text("设置", Modifier.weight(1f), fontSize = 14.sp)
                                    Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

            }
        }

        if (showModelInfo) vm.selected?.let { current ->
            vm.model?.let { model -> ModelDetails(model, current.connection) { showModelInfo = false } }
        }
        // The guide is always available from the chat menu and About.
        if (showOnboarding) {
            OnboardingDialog(
                hasReadyModel = vm.selected?.ready == true,
                toolsEnabled = vm.toolsEnabled,
                onOpenConnections = { open("connections") },
                onOpenPermissions = { open("permissions") },
                onSetPhoneControl = { vm.setPhoneTools(it) },
                onFinish = { showOnboarding = false }
            )
        }

        // T70-08: System Share Entry Dialog
        if (!vm.loading && !incomingShareText.isNullOrBlank()) {
            ShareEntryDialog(
                sharedText = incomingShareText,
                onAskPangdu = { text ->
                    onShareConsumed()
                    open("chat")
                    vm.draft = text
                },
                onComparePrice = { text ->
                    onShareConsumed()
                    open("chat")
                    vm.draft = "帮我解析这个商品链接并查券比价：$text"
                },
                onSaveToLibrary = { text ->
                    cn.pocket.assistant.library.KnowledgeLibraryStore(context).addDocument("分享内容", text)
                    onShareConsumed()
                    vm.notify("已将分享内容存入本机资料库。")
                },
                onSaveToMemory = { text ->
                    vm.addMemoryItem(text)
                    onShareConsumed()
                    vm.notify("已将分享内容记入长期记忆。")
                },
                onDismiss = onShareConsumed
            )
        }

        // Full-text Conversation Search Dialog
        if (showSearchDialog) {
            var searchQ by remember { mutableStateOf("") }
            val hits = remember(searchQ, vm.data.sessions) { vm.searchAllConversations(searchQ) }
            AlertDialog(
                onDismissRequest = { showSearchDialog = false },
                title = { Text("搜索对话记录") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = searchQ,
                            onValueChange = { searchQ = it },
                            label = { Text("输入关键词检索全部历史会话…") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (searchQ.isNotBlank() && hits.isEmpty()) {
                            Text("未找到包含该关键词的对话。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        hits.take(8).forEach { (convKey, snippet) ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (vm.openConversation(convKey)) {
                                            showSearchDialog = false
                                        }
                                    }
                            ) {
                                Text(snippet, Modifier.padding(10.dp), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showSearchDialog = false }) { Text("关闭") }
                }
            )
        }
    }
}

private fun pageTitle(page: String): String = if (page.startsWith("vendor:")) "配置模型连接" else mapOf(
    "devices" to "设备与连接",
    "extensions" to "扩展与工具",
    "me" to "我的与设置",
    "execution_help" to "增强控制指引",
    "execution" to "终端与执行环境",
    "task_center" to "任务中心",
    "workbench" to "AI 工作台 · Spaces & Artifacts",
    "skills" to "技能管理",
    "mcp" to "MCP 工具",
    "github_explore" to "探索 GitHub 插件",
    "relay_servers" to "IPv4 加速与服务器池",
    "advanced" to "高级设置",
    "settings" to "设置",
    "integrations" to "消息平台连接",
    "telegram" to "Telegram 机器人",
    "multi_channels" to "消息通道配置",
    "pangdu_account" to "账号与模型连接",
    "knowledge" to "本机资料库",
    "affiliate" to "生活服务接口",
    "privacy" to "隐私记录",
    "usage" to "用量与费用",
    "model_characters" to "AI 娘",
    "local_assistant" to "本机文件助手",
    "life" to "生活服务",
    "home" to "智能家居",
    "ir_library" to "添加红外家电",
    "background" to "后台执行与配对",
    "connections" to "模型连接与密钥",
    "permissions" to "权限与手机控制",
    "library" to "模型库",
    "pet" to "形象与桌面宠物",
    "voice" to "语音与唤醒",
    "call" to "语音通话",
    "control_demo" to "手机控制验证",
    "tasks" to "任务执行设置",
    "context" to "上下文与自动压缩",
    "personalization" to "称呼、音色与主题色",
    "memory" to "我的记忆",
    "appearance" to "深色模式与外观",
    "updates" to "检查更新",
    "feedback" to "反馈与建议",
    "about" to "关于胖嘟"
)[page] ?: "胖嘟"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(
    vm: AssistantViewModel,
    assistantName: String,
    welcomeName: String,
    modelCharacters: ModelCharacters,
    characterId: String,
    reduceMotion: Boolean,
    showModelControlsSheet: Boolean = false,
    onDismissModelControlsSheet: () -> Unit = {},
    navigate: (String) -> Unit,
    library: () -> Unit,
    setup: () -> Unit,
    voice: () -> Unit
) {
    val context = LocalContext.current
    if (BuildConfig.STARTUP_TIMING && vm.chatAvailable) SideEffect { (context as? MainActivity)?.onChatComposed() }
    val dictation = rememberChatDictation(vm)
    var fileTarget by remember { mutableStateOf<DictationTarget?>(null) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = fileTarget
        fileTarget = null
        if (target != null) vm.addAttachments(target, uris)
    }
    val speaking by SpeechOutput.playing.collectAsState()
    val speechError by SpeechOutput.lastError.collectAsState()
    var readingText by remember { mutableStateOf<String?>(null) }
    var autoRead by remember { mutableStateOf(vm.preferences.speakResults) }
    var models by remember { mutableStateOf(false) }; var reasoning by remember { mutableStateOf(false) }; var details by remember { mutableStateOf<ModelInfo?>(null) }
    var contextSettings by remember { mutableStateOf(false) }
    val scroll = key(vm.data.activeConversationKey) { rememberLazyListState() }; val scope = rememberCoroutineScope()
    val viewportHeight by remember { derivedStateOf { scroll.layoutInfo.viewportSize.height } }
    val history = remember(vm.history) { visibleChatTurns(vm.history) }
    val streams by vm.streamingPreviews.collectAsState()
    val stream = streams[vm.data.activeConversationKey]
    val traces = vm.data.taskRuns[vm.data.activeConversationKey].orEmpty()
    val selectedConnection = vm.selected?.connection
    val selectedModel = vm.model
    val capability = remember(selectedConnection, selectedModel) {
        selectedConnection?.let { ModelCapabilitiesResolver.resolve(it, selectedModel) }
    }
    val lastAssistantIndex = remember(history) { history.lastOrNull { it.value.role == "assistant" }?.index }
    var follow by remember(vm.data.activeConversationKey) { mutableStateOf(true) }
    LaunchedEffect(scroll.isScrollInProgress) { if (!scroll.isScrollInProgress) follow = !scroll.canScrollForward }
    LaunchedEffect(history.size, vm.busy, viewportHeight, stream?.text?.length ?: 0, stream?.reasoning?.length ?: 0) {
        if (follow && (history.isNotEmpty() || stream != null)) scroll.scrollToItem((scroll.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
    }
    fun pickFile() {
        ChatDictationAudio.cancelActive()
        fileTarget = vm.inputTarget()
        filePicker.launch(arrayOf(
            "image/jpeg", "image/png", "image/webp", "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "text/*", "application/json", "application/octet-stream"
        ))
    }
    val ready = vm.selected?.ready == true && vm.model != null
    val canAttach = !vm.busy && !vm.importingAttachments && !vm.conversationReadOnly
    Column(Modifier.fillMaxSize()) {
        val welcome = history.isEmpty() && !vm.busy && stream == null && !vm.conversationReadOnly &&
            traces.none { it.replyIndex == null }
        if (welcome) {
            val role = if (ready && modelCharacters.enabled) vm.model?.let {
                ReplyModel(vm.selected?.connection?.platformId.orEmpty(), it.id, it.name, vm.effort).character()
            } else null
            ChatWelcome(
                name = welcomeName,
                ready = ready,
                onConnect = if (ready) library else setup,
                onFiles = { if (canAttach) pickFile() },
                onDevices = { navigate("permissions") },
                onHome = { navigate("life") },
                modifier = Modifier.fillMaxWidth().weight(1f),
                portrait = modelCharacters.display(role),
                characterAvatarRes = PetPreferences.avatarResId(characterId),
                onComputer = { openComputer(context) },
                onSkills = { navigate("skills") },
                onMcp = { navigate("mcp") },
                onVoice = voice,
                onSmartHome = { navigate("home") },
                onSettings = { navigate("settings") }
            )
            if (vm.message.isNotBlank() && vm.message != "完成") {
                Text(vm.message, Modifier.padding(horizontal = 18.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            speechError?.let { Text(it, Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        } else LazyColumn(state = scroll, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(history, key = { "${vm.data.activeConversationKey}:${it.index}" }) { indexed ->
                val turn = indexed.value
                val showCard: @Composable (String) -> Unit = { json ->
                    if (json == LOCAL_PICKUPS_CARD) {
                        if (!vm.conversationReadOnly) LocalPickupsCard()
                    } else {
                        val card = remember(json) { runCatching { CardParser.parse(json) }.getOrNull() }
                        if (card != null) CardContent(card, onAction = { action ->
                            vm.draft = action.value
                            scope.launch { scroll.animateScrollToItem((scroll.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
                        })
                    }
                }
                if (turn.role == "tool") {
                    turn.card?.let { showCard(it) }
                    return@items
                }
                val isLastAssistant = turn.role == "assistant" && indexed.index == lastAssistantIndex
                val isUserTurn = turn.role == "user"
                val isDarkChat = MaterialTheme.colorScheme.background.luminance() < 0.4f
                val userBubbleShape = RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp)
                val userBubbleBrush = if (isDarkChat) {
                    Brush.linearGradient(listOf(Color(0xFF332D6D), Color(0xFF29245A)))
                } else {
                    Brush.linearGradient(listOf(MaterialTheme.colorScheme.primary, lerp(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.secondary, 0.45f)))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUserTurn) Arrangement.End else Arrangement.Start) {
                    if (isUserTurn) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(.86f)
                                .wrapContentWidth(Alignment.End)
                                .shadow(
                                    elevation = if (isDarkChat) 4.dp else 10.dp,
                                    shape = userBubbleShape,
                                    ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                    spotColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                                    clip = false
                                )
                                .clip(userBubbleShape)
                                .background(userBubbleBrush)
                        ) {
                            Column(Modifier.padding(horizontal = 15.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (turn.text.isNotBlank()) {
                                    androidx.compose.foundation.text.selection.SelectionContainer {
                                        Text(
                                            turn.text,
                                            fontSize = 15.sp,
                                            lineHeight = 23.sp,
                                            color = if (isDarkChat) Color(0xFFF2F4F8) else Color.White
                                        )
                                    }
                                }
                                turn.card?.let { showCard(it) }
                                ChatAttachmentSummary(turn.attachments)
                            }
                        }
                    } else {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val stamp = turn.replyModel
                                val portrait = modelCharacters.display(stamp?.character())
                                if (portrait != null) Image(portrait, null, Modifier.size(22.dp).clip(CircleShape), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                                else Image(painterResource(PetPreferences.avatarResId(characterId)), null, Modifier.size(20.dp).clip(CircleShape))
                                Spacer(Modifier.width(7.dp))
                                val caption = stamp?.let { it.name.ifBlank { it.id } }.orEmpty()
                                Text(
                                    if (caption.isBlank()) assistantName else "$assistantName · $caption",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                val actionTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                if (isLastAssistant && !vm.busy && vm.canRegenerate) {
                                    IconButton(onClick = { vm.regenerateLastReply() }, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Outlined.Refresh, "重新生成回复", Modifier.size(15.dp), tint = actionTint)
                                    }
                                }
                                IconButton(onClick = { vm.branchConversationFromTurn(indexed.index) }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Outlined.CallSplit, "从此处创建分支对话", Modifier.size(15.dp), tint = actionTint)
                                }
                                IconButton(onClick = { if (speaking && readingText == turn.text) SpeechOutput.stop() else { readingText = turn.text; SpeechOutput.speak(context, turn.text) } }, modifier = Modifier.size(28.dp)) {
                                    Icon(
                                        if (speaking && readingText == turn.text) Icons.Outlined.Stop else Icons.Outlined.VolumeUp,
                                        if (speaking && readingText == turn.text) "停止朗读" else "朗读这条回复",
                                        Modifier.size(15.dp),
                                        tint = if (speaking && readingText == turn.text) MaterialTheme.colorScheme.primary else actionTint
                                    )
                                }
                            }
                            if (turn.role == "assistant") traces.firstOrNull { it.replyIndex == indexed.index && (it.steps.isNotEmpty() || it.state != "complete") }?.let { run ->
                                TaskTraceCard(
                                    trace = run,
                                    onApprove = { stepId, always -> vm.approveTraceStep(run.id, stepId, always) },
                                    onDeny = { stepId -> vm.denyTraceStep(run.id, stepId) },
                                    onRetry = { stepId -> vm.retryTraceStep(run.id, stepId) }
                                )
                            }
                            if (turn.text.isNotBlank()) ChatMessageContent(turn.text)
                            turn.card?.let { showCard(it) }
                            ChatAttachmentSummary(turn.attachments)
                        }
                    }
                }
            }
            if (stream != null && (stream.text.isNotBlank() || stream.reasoning.isNotBlank())) {
                item(key = "stream:${vm.data.activeConversationKey}") { StreamingReplyBubble(assistantName, stream) }
            }
            item {
                if (vm.conversationReadOnly) Text("只读历史 · 原连接已变更或删除，请选择可用模型继续。", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
                if (!vm.busy && vm.message.isNotBlank() && vm.message != "完成" && history.lastOrNull()?.value?.text?.contains(vm.message) != true) Text(vm.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                speechError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                traces.filter { it.replyIndex == null && (it.steps.isNotEmpty() || it.state != "complete") }.forEach { run ->
                    Text(assistantName, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    TaskTraceCard(
                        trace = run,
                        onApprove = { stepId, always -> vm.approveTraceStep(run.id, stepId, always) },
                        onDeny = { stepId -> vm.denyTraceStep(run.id, stepId) },
                        onRetry = { stepId -> vm.retryTraceStep(run.id, stepId) }
                    )
                }
                if (vm.busy && !vm.paused) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            }
        }
        if (!follow && history.isNotEmpty()) TextButton(onClick = { follow = true; scope.launch { scroll.animateScrollToItem((scroll.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) } }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("回到最新消息 ↓", fontSize = 11.sp) }
        if (VoiceState.awaitingCommand) Text(VoiceState.text.ifBlank { "正在聆听…" }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)

        var pcDrawerExpanded by remember { mutableStateOf(false) }
        var pcQuickConnectOpen by remember { mutableStateOf(false) }
        var plusMenuOpen by remember { mutableStateOf(false) }

        val savedPcsFlow by cn.pocket.assistant.pc.PcDirectBridge.savedComputers.collectAsState()
        val connectedPcIds by cn.pocket.assistant.pc.PcDirectBridge.connectedPcIds.collectAsState()
        val pcBindVer by cn.pocket.assistant.pc.PcDirectBridge.bindingVersion.collectAsState()
        val pairedPcs = remember(savedPcsFlow, pcBindVer) {
            val fromFlow = savedPcsFlow.filter { it.isTunnel && it.fingerprint.isNotBlank() && it.pairedPhone.isNotBlank() }
            if (fromFlow.isNotEmpty()) fromFlow else cn.pocket.assistant.pc.PcDirectBridge.loadPairedComputers(context)
        }
        val pcBinding = remember(vm.data.activeConversationKey, pcBindVer, pairedPcs) {
            cn.pocket.assistant.pc.PcDirectBridge.bindingFor(vm.data.activeConversationKey, pairedPcs.firstOrNull()?.id.orEmpty())
        }
        val mountedPcIds = remember(pcBinding, pairedPcs) { pcBinding.mountedIds(pairedPcs) }
        val activePc = pairedPcs.firstOrNull { it.id == pcBinding.pcId } ?: pairedPcs.firstOrNull()

        cn.pocket.assistant.pc.PcChatMiniDock(
            conversationKey = vm.data.activeConversationKey,
            expanded = pcDrawerExpanded,
            showQuickConnect = pcQuickConnectOpen,
            onDismissOverlays = { pcDrawerExpanded = false; pcQuickConnectOpen = false },
            onStartProjectChat = { pc, cwd, agentId -> vm.startPcProjectChat(pc, cwd, agentId) }
        )

        // Editorial floating 2-row composer with diffused morning-mist drop shadow
        val composerShape = RoundedCornerShape(24.dp)
        val isDarkComposer = MaterialTheme.colorScheme.background.luminance() < 0.4f
        Surface(
            Modifier
                .padding(horizontal = 10.dp, vertical = 6.dp)
                .fillMaxWidth()
                .shadow(
                    elevation = if (isDarkComposer) 8.dp else 14.dp,
                    shape = composerShape,
                    ambientColor = Color(0xFF141824).copy(alpha = if (isDarkComposer) 0.45f else 0.06f),
                    spotColor = Color(0xFF141824).copy(alpha = if (isDarkComposer) 0.55f else 0.09f),
                    clip = false
                )
                .testTag("chat-composer"),
            shape = composerShape,
            border = BorderStroke(
                0.65.dp,
                if (isDarkComposer) Color.White.copy(alpha = 0.09f)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
            ),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 0.dp
        ) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                val skillCatalogue by vm.skills.catalogue.collectAsState()
                val target = vm.inputTarget()
                val conversation = vm.data.activeConversationKey
                var budget by remember(vm, target) { mutableStateOf<Pair<cn.pocket.assistant.context.ContextBudgetPlan, Int>?>(null) }
                LaunchedEffect(vm, target, vm.selected, vm.model, vm.history, vm.draft, vm.pendingAttachments, vm.contextRevision,
                    vm.data.conversationContextStarts[conversation], vm.data.conversationSummaries[conversation],
                    contextSettings, vm.requestContextPlan, vm.requestContextTokens, skillCatalogue) {
                    val snapshot = androidx.compose.runtime.snapshots.Snapshot.takeSnapshot()
                    try {
                        budget = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { snapshot.enter { vm.contextPreview() } }
                    } finally { snapshot.dispose() }
                }

                ChatDictationStatus(dictation.state, dictation.cancel)
                if (vm.importingAttachments) Text("正在读取附件…", Modifier.padding(horizontal = 8.dp), fontSize = 11.sp)
                ChatAttachmentInput(vm.pendingAttachments, vm::removeAttachment, enabled = !vm.busy && !vm.importingAttachments)
                if (vm.pendingAttachments.any { it.kind == AttachmentKind.IMAGE } && capability?.imageInput == null)
                    Text("上游未声明图片能力，将尝试提交图片。", Modifier.padding(horizontal = 8.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

                // ROW 1: Spacious primary input row
                Row(Modifier.fillMaxWidth().testTag("chat-entry"), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        IconButton(onClick = { plusMenuOpen = true }, enabled = canAttach, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Outlined.Add, "附件与快捷工具", Modifier.size(21.dp))
                        }
                        DropdownMenu(plusMenuOpen, onDismissRequest = { plusMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("发图片 / PDF / 文档") },
                                leadingIcon = { Icon(Icons.Outlined.AttachFile, null) },
                                onClick = { plusMenuOpen = false; pickFile() }
                            )
                            if (activePc != null) {
                                DropdownMenuItem(
                                    text = { Text("截电脑屏发给 AI 看") },
                                    leadingIcon = { Icon(Icons.Outlined.ScreenshotMonitor, null) },
                                    onClick = {
                                        plusMenuOpen = false
                                        vm.draft = (vm.draft.trimEnd() + "\n请先调用 pc_screenshot 截取当前电脑屏幕并告诉我屏幕内容。").trim()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("拉取电脑剪贴板") },
                                    leadingIcon = { Icon(Icons.Outlined.ContentPaste, null) },
                                    onClick = {
                                        plusMenuOpen = false
                                        scope.launch {
                                            runCatching { cn.pocket.assistant.pc.PcDirectBridge.getClipboard(context, activePc) }
                                                .onSuccess { clip ->
                                                    if (clip.isNotBlank()) vm.draft = (vm.draft + if (vm.draft.isBlank()) clip else "\n$clip")
                                                    else vm.notify("电脑剪贴板为空")
                                                }
                                                .onFailure { vm.notify("拉取剪贴板失败：${it.message}") }
                                        }
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("开启语音通话") },
                                leadingIcon = { Icon(Icons.Outlined.GraphicEq, null) },
                                onClick = { plusMenuOpen = false; voice() }
                            )
                        }
                    }
                    BasicTextField(
                        vm.draft, { vm.draft = it },
                        Modifier.weight(1f).heightIn(min = 38.dp).padding(vertical = 8.dp, horizontal = 2.dp),
                        maxLines = 4,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { input ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (vm.draft.isEmpty()) Text(
                                    if (activePc != null) "问问$welcomeName，或直接给电脑派活…" else "问问$welcomeName…",
                                    fontSize = 14.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                input()
                            }
                        }
                    )
                    ChatDictationButton(dictation.state, enabled = !vm.conversationReadOnly && !vm.busy, onClick = dictation.microphone)
                    val sendActive = vm.busy || (vm.draft.isNotBlank() || vm.pendingAttachments.isNotEmpty()) && !vm.conversationReadOnly && !vm.importingAttachments
                    val sendBg by animateColorAsState(
                        targetValue = if (sendActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow,
                        animationSpec = tween(160),
                        label = "send-bg"
                    )
                    val sendFg by animateColorAsState(
                        targetValue = if (sendActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        animationSpec = tween(160),
                        label = "send-fg"
                    )
                    FilledIconButton(
                        onClick = {
                            ChatDictationAudio.cancelActive()
                            if (vm.busy) vm.stop() else if (!ready) setup() else vm.send()
                        },
                        enabled = sendActive,
                        shape = CircleShape,
                        modifier = Modifier.size(36.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = sendBg,
                            contentColor = sendFg,
                            disabledContainerColor = sendBg,
                            disabledContentColor = sendFg
                        )
                    ) {
                        Icon(
                            if (vm.busy) Icons.Outlined.Stop else Icons.Outlined.ArrowUpward,
                            if (vm.busy) "停止任务" else if (!ready) "连接模型后发送" else "发送",
                            Modifier.size(19.dp)
                        )
                    }
                }

                // ROW 2: Clean comfortable 32dp strip (Reasoning + Multi-PC Capsules + Quick Remote/Terminal + Merged Context/Usage!)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 3.dp)
                        .testTag("chat-stats"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()).testTag("chat-models"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val reasoningShort = capability?.reasoningOptions?.firstOrNull { it.id == vm.effort }?.label?.substringBefore(" ·")
                            ?: if (vm.thinkingMode == "enabled") "深度" else "自动"
                        Surface(
                            onClick = { if (ready) reasoning = true else setup() },
                            shape = RoundedCornerShape(9.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                        ) {
                            Text(
                                "🧠 $reasoningShort ▾",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        pairedPcs.forEach { pc ->
                            val mounted = pc.id in mountedPcIds
                            val online = pc.id in connectedPcIds
                            Surface(
                                onClick = {
                                    cn.pocket.assistant.pc.PcDirectBridge.toggleMountedPc(vm.data.activeConversationKey, pc.id, pairedPcs)
                                    if (!online) scope.launch { runCatching { cn.pocket.assistant.pc.PcDirectBridge.ensureConnectedAndFetchWorkspace(context, pc) } }
                                },
                                shape = RoundedCornerShape(9.dp),
                                color = if (mounted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Box(Modifier.size(6.dp).background(if (online) Color(0xFF16A34A) else Color(0xFF9CA3AF), CircleShape))
                                    Text(
                                        pc.name.take(12),
                                        fontSize = 11.sp,
                                        fontWeight = if (mounted) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (mounted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                        Surface(
                            onClick = { pcQuickConnectOpen = !pcQuickConnectOpen; pcDrawerExpanded = false },
                            shape = RoundedCornerShape(9.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Text(
                                if (pairedPcs.isEmpty()) "＋连电脑" else "＋",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        if (activePc != null) {
                            Surface(
                                onClick = { launchUnifiedRemoteDesktop(context, scope, activePc) },
                                shape = RoundedCornerShape(9.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(Icons.Outlined.DesktopWindows, "60FPS 远程桌面", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(14.dp))
                                    Text("远控", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                                }
                            }
                            Surface(
                                onClick = { pcDrawerExpanded = !pcDrawerExpanded; pcQuickConnectOpen = false },
                                shape = RoundedCornerShape(9.dp),
                                color = if (pcDrawerExpanded) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Icon(
                                    if (pcDrawerExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.Tune,
                                    "电脑目录、AI终端与权限",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp).size(15.dp)
                                )
                            }
                        }
                    }
                    // Single crisp context pill (tap -> context settings; usage accessible in Me / Top Sheet)
                    val ctxText = budget?.let { (_, used) ->
                        if (used >= 1000) String.format("%.1fK", used / 1000f) else "${used}"
                    } ?: "上下文"
                    Text(
                        ctxText,
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { if (ready) contextSettings = true else setup() }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
    // Unified Top Bar Model & Controls Bottom Sheet
    if (showModelControlsSheet) {
        ModalBottomSheet(onDismissRequest = onDismissModelControlsSheet) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("模型与对话设置", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { onDismissModelControlsSheet(); library() },
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Outlined.Layers, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(manufacturers.firstOrNull { it.id == vm.selected?.connection?.platformId }?.name ?: "模型库", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.5.sp)
                    }
                    Button(
                        onClick = {
                            onDismissModelControlsSheet()
                            if (ready) models = true else if (vm.data.connections.any { it.ready }) library() else setup()
                        },
                        modifier = Modifier.weight(1.2f), shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(vm.model?.name ?: "选择型号", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.5.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { onDismissModelControlsSheet(); reasoning = true },
                        enabled = !vm.busy && ready,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("推理：${capability?.reasoningOptions?.firstOrNull { it.id == vm.effort }?.label?.substringBefore(" ·") ?: "自动"}", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            autoRead = !autoRead
                            vm.preferences.speakResults = autoRead
                            if (!autoRead) SpeechOutput.stop()
                        },
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(if (autoRead) Icons.Outlined.VolumeUp else Icons.Outlined.VolumeOff, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (autoRead) "自动朗读开" else "自动朗读关", fontSize = 12.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onDismissModelControlsSheet(); contextSettings = true }, modifier = Modifier.weight(1f)) { Text("上下文管理") }
                    TextButton(onClick = { onDismissModelControlsSheet(); navigate("usage") }, modifier = Modifier.weight(1f)) { Text("用量与费用") }
                    TextButton(onClick = { onDismissModelControlsSheet(); details = vm.model }, enabled = ready, modifier = Modifier.weight(1f)) { Text("模型详情") }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
    if (models) vm.selected?.let { current ->
        ModelPicker(
            models = current.models,
            selected = vm.model?.id.orEmpty(),
            onDismiss = { models = false },
            onSelect = {
                ChatDictationAudio.cancelActive()
                vm.select(current.connection.id, it.id)
                models = false
            },
            onDetail = { details = it },
            refreshing = vm.refreshingModels,
            onRefresh = { vm.refreshModels(connectionId = current.connection.id) }
        )
    }
    if (contextSettings) ModalBottomSheet(onDismissRequest = { contextSettings = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(.88f)) { ContextSettingsScreen(vm) { contextSettings = false } }
    }
    details?.let { model -> vm.selected?.let { ModelDetails(model, it.connection) { details = null } } }
    var thinkingBudgetInput by remember(vm.data.activeConversationKey, vm.model?.id, vm.thinkingBudget) { mutableStateOf((vm.thinkingBudget ?: 1024).toString()) }
    if (reasoning) AlertDialog(onDismissRequest = { reasoning = false }, title = { Text("推理设置") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("按本型号能力显示，保存在当前对话。", fontSize = 12.sp)
        if (capability?.thinkingModes?.isNotEmpty() == true) {
            Text("思考模式", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            (listOf<String?>(null) + capability.thinkingModes).forEach { mode ->
                val apply = { vm.setThinking(mode, if (mode == "enabled") thinkingBudgetInput.toIntOrNull() ?: 1024 else null) }
                Row(Modifier.fillMaxWidth().clickable(onClick = apply), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(vm.thinkingMode == mode, { apply() })
                    Text(if (mode == null) "自动" else AnthropicThinking.label(mode), fontSize = 13.sp)
                }
            }
            if (vm.thinkingMode == "enabled") {
                OutlinedTextField(thinkingBudgetInput, { thinkingBudgetInput = it.filter(Char::isDigit).take(8) },
                    label = { Text("思考预算 token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { vm.setThinking("enabled", thinkingBudgetInput.toIntOrNull()) }) { Text("保存预算") }
            }
            Text(capability.thinkingSource, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
        }
        Text("推理强度", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
        EffortSlider(
            options = capability?.reasoningOptions.orEmpty(),
            selectedId = vm.effort,
            onSelect = { vm.setReasoning(it) },
            reduceMotion = reduceMotion,
            characterId = characterId
        )
        if (vm.reasoningError.isNotBlank()) Text(vm.reasoningError, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
    } }, confirmButton = { TextButton(onClick = { reasoning = false }) { Text("关闭") } })
}

@Composable
private fun StreamingReplyBubble(name: String, preview: StreamingPreview) {
    var showReasoning by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(name, color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
            if (preview.reasoning.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.55.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(onClickLabel = if (showReasoning) "收起思考过程" else "展开思考过程") { showReasoning = !showReasoning }
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            Modifier
                                .width(2.5.dp)
                                .height(if (showReasoning) 36.dp else 16.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                        )
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("思考过程", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                Icon(if (showReasoning) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                                    Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (showReasoning) Text(preview.reasoning, fontSize = 12.sp, lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
            if (preview.text.isNotBlank()) ChatMessageContent(preview.text)
            else Text("正在生成…", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
