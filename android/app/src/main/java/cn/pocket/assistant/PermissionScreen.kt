package cn.pocket.assistant

import android.Manifest
import cn.pocket.assistant.parcels.ParcelSmsAccess
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.core.ModelCapabilitiesResolver
import cn.pocket.assistant.device.AppControlPolicy
import cn.pocket.assistant.device.AppDecision
import cn.pocket.assistant.device.AccessPrompt
import cn.pocket.assistant.device.accessPrompt
import cn.pocket.assistant.device.BackgroundStatus
import cn.pocket.assistant.device.PhoneControlAvailability
import cn.pocket.assistant.device.DeviceSafety
import cn.pocket.assistant.device.LaunchableApp
import cn.pocket.assistant.device.PhoneControlDiagnostics
import cn.pocket.assistant.background.BackgroundBridgeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun PermissionScreen(vm: AssistantViewModel, onSetup: () -> Unit = {}, onOpenModels: () -> Unit = {}) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var showConfigured by rememberSaveable { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<LaunchableApp>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }
    var editingApp by remember { mutableStateOf<LaunchableApp?>(null) }
    val phoneController = remember(context) { cn.pocket.assistant.mika.PangduPhoneController.get(context) }
    val phoneState by phoneController.state.collectAsState()
    var phoneAvailability by remember { mutableStateOf(PhoneControlAvailability.read(context)) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                phoneAvailability = PhoneControlAvailability.read(context)
                delay(1000)
            }
        }
    }
    var configureSms by rememberSaveable { mutableStateOf(false) }
    val receiveSms = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        ParcelSmsAccess.set(context, granted)
        revision++
        if (!granted) vm.notify("系统未允许接收短信，仍可通过已授权的通知识别取件码。")
    }
    if (configureSms) {
        val enabled = ParcelSmsAccess.enabled(context)
        AlertDialog(onDismissRequest = { configureSms = false },
            title = { Text(if (enabled) "关闭新短信取件码？" else "从新短信识别取件码？") },
            text = { Text(if (enabled) "关闭后停止识别新短信。可在系统设置撤销短信权限。"
                else "开启后胖嘟会在本机检查新短信，不查历史短信。仅保存取件码、驿站、承运商和时间，最多保留 30 天。不启用也可通过授权通知取件。") },
            confirmButton = { TextButton(onClick = {
                configureSms = false
                if (enabled) { ParcelSmsAccess.set(context, false); revision++ }
                else receiveSms.launch(Manifest.permission.RECEIVE_SMS)
            }) { Text(if (enabled) "关闭识别" else "开启识别") } },
            dismissButton = { TextButton(onClick = { configureSms = false }) { Text("取消") } })
    }
    val runtimePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        revision++
        if (!granted) vm.notify("权限未开启；仍可使用不依赖此权限的功能。若系统不再询问，请进入应用权限设置。")
    }
    val batchPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        revision++
    }
    val scope = rememberCoroutineScope()
    var grantingAll by remember { mutableStateOf(false) }
    var showAllApps by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(tab, revision) {
        if (tab == 1) {
            loadingApps = true
            apps = withContext(Dispatchers.IO) { runCatching { vm.device.listLaunchableApps() }.getOrDefault(emptyList()) }
            loadingApps = false
        }
    }
    val policies = remember(revision) { vm.device.configuredPolicies }
    val permissionState = remember(revision) {
        PermissionSnapshot(
            vm.device.accessibilityEnabled,
            Settings.canDrawOverlays(context),
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) && NotificationManagerCompat.from(context).areNotificationsEnabled(),
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val background = remember(revision, permissionState.battery) {
        BackgroundStatus(
            runCatching { context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted }.getOrNull(),
            runCatching { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode }.getOrNull(),
            permissionState.battery
        )
    }
    val guidePrefs = remember { context.getSharedPreferences("background_guide", Context.MODE_PRIVATE) }
    var dismissed by remember { mutableStateOf(guidePrefs.getBoolean("ignore_disconnect", false)) }
    var recoveryVisible by remember { mutableStateOf(false) }
    LaunchedEffect(phoneAvailability.enabled, phoneAvailability.connected, dismissed, tab) {
        recoveryVisible = false
        if (!phoneAvailability.enabled || phoneAvailability.connected) {
            if (dismissed) {
                dismissed = false
                guidePrefs.edit().remove("ignore_disconnect").apply()
            }
        } else if (tab == 0 && !dismissed) {
            delay(4000)
            val fresh = PhoneControlAvailability.read(context)
            recoveryVisible = accessPrompt(fresh.enabled, fresh.connected, dismissed) == AccessPrompt.OFFER
        }
    }
    fun notificationSettings() {
        if (android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            vm.device.openNotificationSettings()
        } else runtimePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("权限与手机控制", style = MaterialTheme.typography.titleLarge)
        Text("权限由你决定，使用时再次检查。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自用高自由度 · 一键放开常用权限", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text("自动开启手机/家电工具、音量与手电筒、后台屏，一次性申请麦克风/相机/通知权限，并将已安装的非金融应用全部设为「持续允许（读+操+写，免敏感弹窗）」。金融/支付类软件仍强制保护。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(
                    onClick = {
                        grantingAll = true
                        val toRequest = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
                        if (android.os.Build.VERSION.SDK_INT >= 33) toRequest += Manifest.permission.POST_NOTIFICATIONS
                        val missing = toRequest.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                        if (missing.isNotEmpty()) batchPermissions.launch(missing.toTypedArray())
                        vm.setPhoneTools(true)
                        vm.device.allowVolumeControl = true
                        vm.device.allowFlashlightControl = true
                        vm.device.backgroundOnly = false
                        if (PhoneControlAvailability.isolatedDisplaySupported()) vm.device.allowOffscreenControl = true
                        scope.launch {
                            try {
                                val count = withContext(Dispatchers.IO) {
                                    val installed = runCatching { vm.device.listLaunchableApps() }.getOrDefault(emptyList())
                                    var allowed = 0
                                    installed.forEach { app ->
                                        if (!DeviceSafety.isFinancialPackage(app.packageName)) {
                                            vm.device.setPolicy(app.packageName, AppControlPolicy(AppDecision.ALLOW, read = true, act = true, write = true, confirmSensitive = false))
                                            allowed++
                                        }
                                    }
                                    allowed
                                }
                                revision++
                                vm.notify("已一键放开 $count 个非金融应用的持续控制（金融支付类已自动跳过）；无障碍和悬浮窗请在下方一键跳转开启。")
                            } finally {
                                grantingAll = false
                            }
                        }
                    },
                    enabled = !grantingAll && !vm.busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Bolt, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (grantingAll) "正在批量配置…" else "一键开满自用权限（除支付外全部放行）")
                }
            }
        }
        if (!vm.toolsEnabled) PermissionNotice("当前对话未启用手机与家电工具。系统授权仍保留；请在“执行规则”开启当前对话的工具模式。")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("系统权限", "可控应用", "执行规则").forEachIndexed { index, label ->
                FilterChip(selected = tab == index, onClick = { tab = index }, label = { Text(label, fontSize = 12.sp) }, modifier = Modifier.weight(1f))
            }
        }
        when (tab) {
            0 -> {
                if (recoveryVisible && phoneAvailability.enabled && !phoneAvailability.connected && !dismissed) {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text("无障碍已开启，服务暂未连接", style = MaterialTheme.typography.titleSmall)
                            Text("手机控制暂不可用。可稍后重试，或在系统设置中手动检查胖嘟服务。", style = MaterialTheme.typography.bodySmall)
                            Row {
                                TextButton(onClick = {
                                    val fresh = PhoneControlAvailability.read(context)
                                    phoneAvailability = fresh
                                    if (accessPrompt(fresh.enabled, fresh.connected, dismissed) == AccessPrompt.OFFER)
                                        vm.device.openAccessibilitySettings()
                                }) { Text("检查设置") }
                                TextButton(onClick = {
                                    dismissed = true
                                    guidePrefs.edit().putBoolean("ignore_disconnect", true).apply()
                                }) { Text("暂不恢复") }
                            }
                        }
                    }
                }
                SystemGuideCard(background, permissionState.notifications, permissionState.overlay, revision, phoneAvailability.enabled) { revision++ }
                PermissionNotice("从系统设置返回会重新检查。应用的操作范围在「可控应用」里选择。")
                CapabilitySection(
                    capabilities = remember(revision, phoneAvailability.ready, phoneState.helperConnected, vm.selected?.ready) {
                        cn.pocket.assistant.device.CapabilityChecks.read(
                            context,
                            modelReady = vm.selected?.ready == true,
                            accessibilityReady = phoneAvailability.ready,
                            helperConnected = phoneState.helperConnected
                        )
                    },
                    onAction = { target ->
                        when (target) {
                            cn.pocket.assistant.device.Capability.Target.MODEL -> onOpenModels()
                            cn.pocket.assistant.device.Capability.Target.ACCESSIBILITY -> vm.device.openAccessibilitySettings()
                            cn.pocket.assistant.device.Capability.Target.HELPER -> onSetup()
                            cn.pocket.assistant.device.Capability.Target.NOTIFICATIONS -> notificationSettings()
                            cn.pocket.assistant.device.Capability.Target.OVERLAY -> vm.device.openOverlaySettings()
                            cn.pocket.assistant.device.Capability.Target.BATTERY -> vm.device.openBatterySettings()
                            cn.pocket.assistant.device.Capability.Target.NOTIFICATION_READ -> runCatching {
                                context.startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                            }
                            cn.pocket.assistant.device.Capability.Target.SMS_READ -> configureSms = true
                            cn.pocket.assistant.device.Capability.Target.NONE -> Unit
                        }
                    }
                )
                PermissionEntry(Icons.Outlined.AccessibilityNew, "无障碍服务", phoneAvailability.message, phoneAvailability.ready, phoneAvailability.label) { vm.device.openAccessibilitySettings() }
                PermissionInfo(Icons.Outlined.Terminal, "后台执行助手", if (phoneState.helperConnected) "Mika 助手已连接，独立屏按任务创建并检查能力。" else "尚未连接；在增强控制里通过无线调试配对，无需另装 Mika。")
                OutlinedButton(onClick = onSetup, modifier = Modifier.fillMaxWidth()) { Text("配置无线调试与增强控制") }
                PermissionInfo(Icons.Outlined.TouchApp, "实际连接能力", "读取界面：${if (phoneAvailability.enabled && phoneAvailability.connected && phoneAvailability.canRead) "可用" else "不可用"} · 手势：${if (phoneAvailability.enabled && phoneAvailability.connected && phoneAvailability.canGesture) "可用" else "不可用"} · 窗口截图：${if (phoneAvailability.enabled && phoneAvailability.connected && phoneAvailability.canScreenshot) "系统支持，仍需模型支持图片" else "不可用"}")
                PermissionEntry(Icons.Outlined.FlashlightOn, "相机权限（手电筒）", "只用于设置并核对闪光灯，不拍照、不录像", permissionState.camera) {
                    if (permissionState.camera) vm.device.openApplicationSettings() else runtimePermission.launch(Manifest.permission.CAMERA)
                }
                PermissionEntry(Icons.Outlined.Layers, "悬浮窗", "让 3D 胖嘟显示在桌面或其他应用上方", permissionState.overlay) { vm.device.openOverlaySettings() }
                PermissionEntry(Icons.Outlined.Mic, "麦克风", "语音输入与主动启用的后台唤醒", permissionState.microphone) {
                    if (permissionState.microphone) vm.device.openApplicationSettings() else runtimePermission.launch(Manifest.permission.RECORD_AUDIO)
                }
                PermissionEntry(Icons.Outlined.Notifications, "发送通知", "显示运行状态、任务进度和停止入口", permissionState.notifications) {
                    notificationSettings()
                }
                PermissionEntry(Icons.Outlined.BatteryChargingFull, "后台与电池管理", "电池优化豁免仅影响部分后台限制", permissionState.battery) { vm.device.openBatterySettings() }
                PermissionInfo(Icons.Outlined.Screenshot, "截图识别", "Android 14+ 通过无障碍截取当前已授权应用窗口。需要本次任务许可和支持图片的模型；系统保护窗口、密码页面不会截图。没有“永久截屏授权”开关。")
                PermissionInfo(Icons.Outlined.PhotoLibrary, "图片与文件", "聊天附件或制作宠物时使用系统照片或文件选择器，只读取你选中的内容。无需开放整个相册或全部文件。")
                OutlinedButton(onClick = { vm.device.openApplicationSettings() }, modifier = Modifier.fillMaxWidth()) { Text("打开胖嘟的应用权限设置") }
            }
            1 -> {
                Text("搜索要交给 AI 操作的软件，再设置允许的动作。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = query, onValueChange = { query = it; showConfigured = false }, singleLine = true,
                    label = { Text("搜索应用名称或包名") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    trailingIcon = { if (query.isNotBlank()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "清空搜索") } }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("已配置 ${policies.size} / ${apps.size} 个应用", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showAllApps = !showAllApps; showConfigured = false; query = "" }) { Text(if (showAllApps) "仅搜索" else "显示全部") }
                    TextButton(onClick = { showConfigured = !showConfigured; showAllApps = false; query = "" }) { Text(if (showConfigured) "返回" else "已配置") }
                }
                val matches = when {
                    query.isNotBlank() -> apps.filter { it.label.contains(query.trim(), true) || it.packageName.contains(query.trim(), true) }
                    showConfigured -> apps.filter { it.packageName in policies }
                    showAllApps -> apps
                    else -> emptyList()
                }
                if (loadingApps) LinearProgressIndicator(Modifier.fillMaxWidth())
                when {
                    !showConfigured && !showAllApps && query.isBlank() -> PermissionNotice("点上方「一键开满自用权限」可批量放开全部非金融应用；或搜索 / 点「显示全部」逐个微调。")
                    matches.isEmpty() && !loadingApps -> PermissionNotice(if (showConfigured) "没有可显示的已配置应用。" else "未找到匹配应用；可搜索包名或缩短名称。系统也可能限制应用可见范围。")
                    else -> matches.take(60).forEach { app ->
                        OutlinedCard(onClick = { editingApp = app }, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.Outlined.Apps, null, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                                    Text(app.packageName, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (DeviceSafety.isFinancialPackage(app.packageName)) "金融 / 支付应用：禁止自动控制" else policies[app.packageName]?.decision?.label ?: "尚未配置", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    policies[app.packageName]?.takeUnless { DeviceSafety.isFinancialPackage(app.packageName) }?.let { policy ->
                                        Text(PhoneControlDiagnostics.scopeSummary(policy), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Icon(Icons.Outlined.ChevronRight, null)
                            }
                        }
                    }
                }
                if (matches.size > 5) Text("还有 ${matches.size - 5} 个匹配，请搜索更完整的名称。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PermissionNotice("授权保存后无需反复开启。AI 会先打开目标应用并读取新界面；切回胖嘟时，不能直接读取后台应用，这不代表授权丢失。撤销动作范围会停止当前任务。付款、转账、充值始终禁止。")
                if (vm.device.allowOffscreenControl) {
                    PermissionNotice(if (phoneState.ready) "Mika 后台助手与无障碍已连接，以上应用范围即时生效。" else "后台助手或无障碍尚未就绪，请在增强控制中完成设置。")
                }
            }
            else -> {
                PermissionToggle("当前对话使用手机与家电工具", "控制本机聊天的工具模式。飞书、微信另有独立开关；各入口都受这里保存的应用、后台能力和家电范围限制。", vm.toolsEnabled, !vm.busy) { vm.setPhoneTools(it) }
                val isolatedSupported = PhoneControlAvailability.isolatedDisplaySupported()
                var backgroundOnly by remember(revision) { mutableStateOf(if (isolatedSupported) vm.device.backgroundOnly else false) }
                PermissionToggle(
                    "仅后台执行，不切换当前屏幕",
                    if (isolatedSupported) "只提供后台系统、家电和已启用的独立屏工具；前台界面动作会被本机阻止。"
                    else "需要 Android 14 或以上；当前系统只能在主屏上执行，执行前会请你许可。",
                    backgroundOnly,
                    isolatedSupported
                ) { backgroundOnly = it; vm.device.backgroundOnly = it }
                var offscreenAllowed by remember(revision) { mutableStateOf(if (isolatedSupported) vm.device.allowOffscreenControl else false) }
                PermissionToggle(
                    "允许 AI 使用独立后台屏",
                    if (isolatedSupported) "使用内置 Mika 执行组件；先在增强控制配对无线调试。后台失败不会自动抢屏。"
                    else "需要 Android 14 或以上；当前系统只能在主屏上执行，执行前会请你许可。",
                    offscreenAllowed,
                    isolatedSupported
                ) { offscreenAllowed = it; vm.device.allowOffscreenControl = it }
                TextButton(onClick = onSetup) { Text("设置后台执行助手") }
                if (backgroundOnly && (!offscreenAllowed || !phoneState.ready))
                    PermissionNotice("当前没有就绪的后台界面控制通道，且“仅后台执行”已禁止占用主屏。音量、手电筒和已配置家电仍按各自授权使用；要操作应用，请先完成上方缺失条件。")
                var volumeAllowed by remember(revision) { mutableStateOf(vm.device.allowVolumeControl) }
                var flashlightAllowed by remember(revision) { mutableStateOf(vm.device.allowFlashlightControl) }
                PermissionToggle("允许后台调整媒体音量", "使用系统接口直接执行，不切换应用、不要求无障碍。", volumeAllowed, true) { volumeAllowed = it; vm.device.allowVolumeControl = it }
                PermissionToggle("允许后台控制手电筒", "另需相机权限和真实闪光灯；使用系统回调验证，不抢屏。", flashlightAllowed, true) { flashlightAllowed = it; vm.device.allowFlashlightControl = it }
                PermissionInfo(Icons.Outlined.PrivacyTip, "持续授权或每任务询问", "应用选择“持续允许”后，AI 按所选范围执行，不再每任务弹框、不设 10 分钟中断；选择“每任务询问”才在首次访问时确认。随时撤销或停止。")
                PermissionInfo(Icons.Outlined.TouchApp, "敏感动作单独设置", "每个应用可选择是否确认发送、删除等敏感动作；普通坐标点击和滑动不重复确认。付款、转账、充值始终禁止。")
                PermissionInfo(Icons.Outlined.Block, "禁止支付", "付款、转账、充值和购买提交被禁止；模型提示词不能解除本机限制。")
                PermissionInfo(Icons.Outlined.CheckCircle, "操作后核验", "系统接受点击不代表任务完成，胖嘟需要重新读取界面或截图确认。电器是否响应仍需设备状态支持。")
                val selected = vm.selected
                val model = vm.model
                if (selected != null && model != null) {
                    val capabilities = ModelCapabilitiesResolver.resolve(selected.connection, model)
                    var confirmed by remember(selected.connection.id, model.id) { mutableStateOf(vm.preferences.visionConfirmed(selected.connection.id, model.id)) }
                    PermissionInfo(Icons.Outlined.ImageSearch, "当前模型的截图识别", "${model.name}\n" + when (capabilities.imageInput) {
                        true -> "上游模型列表声明支持图片输入。"
                        false -> "上游明确声明不支持图片输入，截图工具不会启用。"
                        null -> "上游没有声明图片能力，请核对商家文档。不会按型号名字猜测。"
                    })
                    if (capabilities.imageInput == null) PermissionToggle("我确认此型号支持图片输入", "确认后才向模型提供截图工具；调用仍可能被商家拒绝。", confirmed, !vm.busy) {
                        confirmed = it; vm.preferences.setVisionConfirmed(selected.connection.id, model.id, it)
                    }
                } else PermissionNotice("先连接并选择一个模型，才能设置截图识别能力。")
                PermissionNotice("时间、电量、媒体音量、手电筒及已配置家电直接后台执行。重启后可按增强控制中的恢复选项重新连接；仍受系统和应用兼容性限制。")
                if (vm.runningTaskCount > 0) Button(onClick = vm::stopAll, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("停止全部任务") }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    editingApp?.let { app ->
        AppPermissionEditor(app, vm.device.policyFor(app.packageName), onDismiss = { editingApp = null }) { policy ->
            vm.device.setPolicy(app.packageName, policy)
            vm.runningTasks.filter { it.control }.forEach { vm.stopTask(it.id) }
            editingApp = null; revision++; vm.notify("已保存 ${app.label} 的控制范围；此前任务许可已失效。")
        }
    }
}

private data class PermissionSnapshot(val accessibility: Boolean, val overlay: Boolean, val microphone: Boolean, val notifications: Boolean, val battery: Boolean, val camera: Boolean)
private val AppDecision.label: String get() = when (this) { AppDecision.ALLOW -> "持续允许所选范围"; AppDecision.ASK -> "每次任务询问"; AppDecision.DENY -> "禁止使用" }

@Composable
private fun PermissionEntry(icon: ImageVector, title: String, subtitle: String, granted: Boolean, statusText: String? = null, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(statusText ?: if (granted) "已开启" else "未开启", fontSize = 11.sp, color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(Icons.Outlined.ChevronRight, null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun PermissionInfo(icon: ImageVector, title: String, subtitle: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Column { Text(title, style = MaterialTheme.typography.titleSmall); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun PermissionNotice(text: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(13.dp))
    }
}

@Composable
private fun PermissionToggle(title: String, subtitle: String, checked: Boolean, enabled: Boolean = true, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleSmall); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Switch(checked = checked, onCheckedChange = onChecked, enabled = enabled)
    }
}

@Composable
private fun AppPermissionEditor(app: LaunchableApp, initial: AppControlPolicy, onDismiss: () -> Unit, onSave: (AppControlPolicy) -> Unit) {
    var decision by remember(app.packageName) { mutableStateOf(initial.decision) }
    var read by remember(app.packageName) { mutableStateOf(initial.read) }
    var act by remember(app.packageName) { mutableStateOf(initial.act) }
    var write by remember(app.packageName) { mutableStateOf(initial.write) }
    var confirmSensitive by remember(app.packageName) { mutableStateOf(initial.confirmSensitive) }
    val financial = DeviceSafety.isFinancialPackage(app.packageName)
    val enabled = decision != AppDecision.DENY && !financial
    AlertDialog(onDismissRequest = onDismiss, title = { Text(app.label + " · 控制范围") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(app.packageName, style = MaterialTheme.typography.labelSmall)
            if (financial) PermissionNotice("金融和支付应用不开放自动控制。")
            AppDecision.entries.forEach { value ->
                Row(Modifier.fillMaxWidth().clickable(enabled = !financial || value == AppDecision.DENY) { decision = value }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = (if (financial) AppDecision.DENY else decision) == value, onClick = { decision = value }, enabled = !financial || value == AppDecision.DENY)
                    Text(value.label, style = MaterialTheme.typography.bodyMedium)
                }
            }
            HorizontalDivider()
            PolicyCheck("读取界面和必要截图", "内容可能发送给当前所选模型", read, enabled) { read = it }
            PolicyCheck("打开、点击、滑动与切换页面", "持续允许后直接执行，会占用目标 App 的前台界面", act, enabled && read) { act = it }
            PolicyCheck("输入文字", "可替换非密码输入框内容；支付始终禁止", write, enabled && read && act) { write = it }
            PolicyCheck("确认发送、删除等敏感动作", "关闭后在已允许范围内直接执行；不放行任何支付操作", confirmSensitive, enabled && act) { confirmSensitive = it }
            Text("实际范围：${PhoneControlDiagnostics.scopeSummary(AppControlPolicy(decision, read, act, write, confirmSensitive))}", style = MaterialTheme.typography.bodySmall)
            if (enabled && !read) PermissionNotice("尚未开启读取，AI 不能读取、截图或操作此应用。持续允许只保存你选中的范围。")
            else if (enabled && !act) PermissionNotice("当前只能读取已在前台的此应用；若需要 AI 自动打开、点击或滑动，请同时开启操作范围。")
            Text("持续允许会保存到你撤销为止；AI仍受读取/操作/输入范围限制。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = {
        TextButton(onClick = { onSave(if (financial) AppControlPolicy(AppDecision.DENY, false, false, false) else AppControlPolicy(decision, read, act, write, confirmSensitive)) }) { Text("保存范围") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun PolicyCheck(title: String, subtitle: String, value: Boolean, enabled: Boolean, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(value, onCheckedChange = onChecked, enabled = enabled)
        Column { Text(title, style = MaterialTheme.typography.bodyMedium); Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** T70-03: at-a-glance capability list — every item says whether it is granted and where to fix it. */
@Composable
private fun CapabilitySection(
    capabilities: List<cn.pocket.assistant.device.Capability>,
    onAction: (cn.pocket.assistant.device.Capability.Target) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("能力检查", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(
                cn.pocket.assistant.device.CapabilityChecks.summary(capabilities),
                style = MaterialTheme.typography.labelSmall,
                color = if (cn.pocket.assistant.device.CapabilityChecks.pendingCount(capabilities) == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
        }
        capabilities.forEach { item ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    if (item.ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = if (item.ok) MaterialTheme.colorScheme.primary else if (item.target == cn.pocket.assistant.device.Capability.Target.SMS_READ) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                )
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.bodyMedium)
                    Text(item.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if ((!item.ok && item.target != cn.pocket.assistant.device.Capability.Target.NONE) || item.target == cn.pocket.assistant.device.Capability.Target.SMS_READ) {
                    TextButton(onClick = { onAction(item.target) }) { Text(if (item.ok) "关闭" else "去设置", fontSize = 12.sp) }
                }
            }
            HorizontalDivider()
        }
    }
}
