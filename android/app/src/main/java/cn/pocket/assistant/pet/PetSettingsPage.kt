package cn.pocket.assistant.pet

import android.Manifest
import android.animation.ValueAnimator
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PetSettingsPage() {
    val context = LocalContext.current
    val view = LocalView.current
    val prefs = remember { PetPreferences(context) }
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var characterId by remember { mutableStateOf(prefs.characterId) }
    var transforming by remember { mutableStateOf(false) }
    var previewIntroChar by remember { mutableStateOf<String?>(null) }
    val petRevision by PetPreferences.revision.collectAsState()
    val reduceMotion = remember(petRevision) { prefs.reduceMotion }
    val animatePreview = !reduceMotion && ValueAnimator.areAnimatorsEnabled()
    var launcherFollows by remember { mutableStateOf(prefs.launcherFollowsCharacter) }
    var hideDuringTask by remember { mutableStateOf(prefs.hideDuringTask) }
    var size by remember { mutableFloatStateOf(prefs.sizeDp.toFloat()) }
    var autonomous by remember { mutableStateOf(prefs.autonomous) }
    var previewWalking by remember { mutableStateOf(false) }
    var rotation by remember { mutableFloatStateOf(.2f) }
    var version by remember { mutableIntStateOf(0) }
    var web by remember { mutableStateOf<PetDisplayView?>(null) }
    var previewStatus by remember { mutableStateOf("") }
    var poseLabel by remember { mutableStateOf("轻轻呼吸") }
    var visualMode by remember { mutableStateOf(prefs.visualMode) }
    var surfaceMode by remember { mutableStateOf(prefs.surfaceMode) }
    var restX by remember { mutableFloatStateOf(prefs.restX) }
    var restY by remember { mutableFloatStateOf(prefs.restY) }
    var roamRange by remember { mutableFloatStateOf(prefs.roamRange) }
    var show3dTools by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var config by remember { mutableStateOf(PetGenerationConfig()) }
    var configLoaded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }

    val previewScale by animateFloatAsState(
        targetValue = if (transforming) 0.55f else 1.0f,
        animationSpec = tween(durationMillis = 380),
        label = "petTransformScale"
    )
    val previewAlpha by animateFloatAsState(
        targetValue = if (transforming) 0.25f else 1.0f,
        animationSpec = tween(durationMillis = 380),
        label = "petTransformAlpha"
    )

    LaunchedEffect(Unit) {
        try { config = withContext(Dispatchers.IO) { PetConfigStore(context).load() }; configLoaded = true }
        catch (_: Exception) { note = "3D 服务配置解密失败，原文件已保留。" }
        while (isActive) { delay(800); tick++; autonomous = prefs.autonomous }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try { val info = withContext(Dispatchers.IO) { PetAssets.importModel(context, uri) }; prefs.visualMode = "glb"; visualMode = "glb"; note = "已导入 ${info.animationCount} 个动画片段，可预览检查。"; version++; PetController.refresh(context) }
            catch (e: Exception) { note = e.message ?: "无法导入这个 GLB。" }
            finally { busy = false }
        }
    }
    val pictures = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.size > 4) note = "这个 3D 服务最多接收 4 张，已选前 4 张。"
        selected = uris.take(4)
    }
    val wallpaperPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (PetController.isWallpaperActive(context)) {
            prefs.surfaceMode = "wallpaper"; surfaceMode = "wallpaper"; PetController.stop(context)
            note = "动态壁纸已启用，胖嘟显示在桌面图标后。"
        } else note = "尚未应用胖嘟动态壁纸，可再次打开系统预览。"
    }
    val running = remember(tick) { PetController.running }
    val generating = remember(tick) { PetGenerationService.running }
    val status = remember(tick) { prefs.generationStatus }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("桌面形象与互动", style = MaterialTheme.typography.titleLarge)
            Text(
                if (cn.pocket.assistant.BuildConfig.DOG_ONLY) "当前使用胖嘟狗桌面陪伴形象，可调节大小、位置与互动反应。"
                else "选择形象后，桌宠、聊天头像和推理滑杆会同步更新。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // T20-08: Character Selection Cards (hidden completely in Official Stable DOG_ONLY build)
            if (!cn.pocket.assistant.BuildConfig.DOG_ONLY) {
                Text("选择当前形象", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("sister", "dog", "classic").filter { it in PetPreferences.VALID_CHARACTERS }.forEach { id ->
                        val isSelected = characterId == id
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(if (isSelected) 2.dp else 1.dp, if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    if (characterId != id) {
                                        scope.launch {
                                            transforming = true
                                            delay(360)
                                            prefs.characterId = id
                                            characterId = id
                                            prefs.visualMode = "illustrated"
                                            visualMode = "illustrated"
                                            version++
                                            if (Build.VERSION.SDK_INT >= 30) {
                                                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                            }
                                            PetController.refresh(context)
                                            delay(380)
                                            transforming = false
                                            web?.show(PetPose.WAVE)
                                            note = "已切换为 ${PetPreferences.characterName(id)}，桌宠与聊天形象已同步更新。"
                                        }
                                    }
                                }
                        ) {
                            Column(
                                Modifier.padding(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Image(
                                    painter = painterResource(PetPreferences.avatarResId(id)),
                                    contentDescription = PetPreferences.characterName(id),
                                    modifier = Modifier.size(64.dp)
                                )
                                Text(PetPreferences.characterName(id), fontSize = 13.sp, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium)
                                Text(
                                    "机甲萌犬",
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = visualMode == "illustrated", onClick = { prefs.visualMode = "illustrated"; visualMode = "illustrated"; version++; PetController.refresh(context) }, label = { Text("动态立绘") })
                FilterChip(selected = visualMode == "glb", enabled = PetAssets.modelFile(context).isFile && surfaceMode != "wallpaper", onClick = { prefs.visualMode = "glb"; prefs.useCustom = true; visualMode = "glb"; version++; PetController.refresh(context) }, label = { Text("自备 3D 模型") })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("宠物大小 · ${size.toInt()} dp", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { size = 200f; prefs.sizeDp = 200; PetController.refresh(context) }) { Text("恢复默认") }
            }
            Slider(value = size, onValueChange = { size = it }, onValueChangeFinished = { prefs.sizeDp = size.toInt(); PetController.refresh(context) }, valueRange = 100f..360f)
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
                key(version, characterId) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height((size * 1.35f).coerceIn(150f, 420f).dp)
                            .scale(previewScale)
                            .alpha(previewAlpha),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        AndroidView(factory = { PetDisplayView(it).also { view -> web = view; view.onRenderStatus = { message -> previewStatus = message }; view.onPose = { poseLabel = it } } }, onReset = null,
                            onRelease = { view -> if (web === view) web = null; view.destroy() }, update = { it.setPreviewPlaying(previewWalking && animatePreview && previewIntroChar == null) },
                            modifier = Modifier.width(size.dp).fillMaxHeight())
                    }
                }
            }
            if (previewStatus.isNotBlank()) Text(previewStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Text(if (visualMode == "glb") prefs.modelName else "${PetPreferences.characterSubtitle(characterId)} · $poseLabel", fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { previewWalking = !previewWalking }, enabled = animatePreview) { Text(if (previewWalking) "暂停预览" else "播放预览") }
                if (visualMode == "glb") {
                    Text("转动模型", fontSize = 11.sp)
                    Slider(value = rotation, onValueChange = { rotation = it; web?.turn(it) }, valueRange = -3.14f..3.14f, modifier = Modifier.weight(1f))
                } else Text("点击下方动作按钮可立即测试反应", fontSize = 11.sp)
            }
            if (visualMode == "illustrated") Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf("看看你" to PetPose.OBSERVE, "打招呼" to PetPose.WAVE, "走两步" to PetPose.WALK, "坐一会" to PetPose.SIT, "躺下休息" to PetPose.REST).forEach { (label, pose) ->
                    OutlinedButton(onClick = { previewWalking = true; web?.show(pose) }, enabled = animatePreview) { Text(label, fontSize = 11.sp) }
                }
            }
            if (note.isNotBlank()) Text(note, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            Text("登场预览", style = MaterialTheme.typography.titleMedium)
            Text(
                if (animatePreview) "双击、长按两秒或返回可退出。"
                else "已关闭动效，无法播放预览。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { previewIntroChar = "dog" }, enabled = animatePreview) { Text("预览：胖嘟狗", fontSize = 12.sp) }
            }

            // T20-11: Launcher Icon Follows Character
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("桌面图标跟随形象", fontSize = 13.sp)
                    Text(
                        "开启后桌面应用图标切换为胖嘟狗（部分系统桌面可能将图标排到末页）",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = launcherFollows, onCheckedChange = { launcherFollows = it; prefs.launcherFollowsCharacter = it })
            }

            // T20-12: Keep pet active during tasks vs hide
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("任务执行期间隐藏桌宠", fontSize = 13.sp)
                    Text("默认关闭：任务开始、需要确认、完成或收到快递时，桌宠会通过动作和气泡提醒你", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = hideDuringTask, onCheckedChange = { hideDuringTask = it; prefs.hideDuringTask = it })
            }

            HorizontalDivider()
            Text("让胖嘟待在哪里", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = surfaceMode == "overlay", onClick = { prefs.surfaceMode = "overlay"; surfaceMode = "overlay" }, label = { Text("应用上方") })
                FilterChip(selected = surfaceMode == "wallpaper", onClick = { prefs.surfaceMode = "wallpaper"; surfaceMode = "wallpaper"; prefs.visualMode = "illustrated"; visualMode = "illustrated"; PetController.stop(context); version++ }, label = { Text("桌面图标后") })
            }
            Text(if (surfaceMode == "wallpaper") "使用 Android 动态壁纸，胖嘟真正位于桌面图标后。系统预览确认后会替换当前壁纸，使用紫色背景；打开其他 App 后自然留在桌面。" else "悬浮宠物显示在普通 App 上方，支持重力抛掷、落地反弹与贴边半藏；单击互动，双击或长按打开菜单。", style = MaterialTheme.typography.bodySmall)
            if (surfaceMode == "overlay") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        try {
                            if (!PetController.hasOverlayPermission(context)) { PetController.requestOverlayPermission(context); note = "在系统页面允许悬浮窗后，返回点击启用。" }
                            else { PetController.start(context); if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                        } catch (e: Exception) { note = e.message ?: "请检查悬浮窗权限。" }
                    }, enabled = !running, modifier = Modifier.weight(1f)) { Text(if (running) "宠物已开启" else "启用桌面宠物") }
                    OutlinedButton(onClick = { PetController.stop(context) }, enabled = running) { Text("隐藏") }
                }
            } else {
                Button(onClick = {
                    try { PetController.stop(context); wallpaperPicker.launch(PetController.wallpaperIntent(context)) }
                    catch (_: Exception) { note = "系统暂未提供动态壁纸选择器，请在系统壁纸设置中选择胖嘟。" }
                }) { Text(if (PetController.isWallpaperActive(context)) "查看系统壁纸预览" else "设为动态壁纸") }
                Text("不会读取 OriginOS 的图标位置。你可以把休息点放在喜欢的图标附近，让图标自然挡住她；在桌面传递触摸事件时，单击胖嘟暂停 / 恢复，双击进入语音。", style = MaterialTheme.typography.bodySmall)
                Text("休息点 · 左右位置", fontSize = 12.sp)
                Slider(value = restX, onValueChange = { restX = it; prefs.restX = it }, valueRange = 0f..1f)
                Text("休息点 · 上下位置", fontSize = 12.sp)
                Slider(value = restY, onValueChange = { restY = it; prefs.restY = it }, valueRange = 0f..1f)
                Text("散步范围 · ${(roamRange * 100).toInt()}%", fontSize = 12.sp)
                Slider(value = roamRange, onValueChange = { roamRange = it; prefs.roamRange = it }, valueRange = 0f..1f)
                Text("设为 0% 时留在休息点，仍会呼吸、观察和变换姿势。切到应用上方会暂停壁纸中的宠物，避免出现两个胖嘟；关闭动态壁纸请在系统壁纸设置换回原壁纸。", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("自主活动", fontSize = 13.sp); Text("散步、观察、坐下和休息；可随时暂停", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Switch(checked = autonomous, onCheckedChange = { autonomous = it; prefs.autonomous = it })
            }
            PetPacingSettings(prefs)
            HorizontalDivider()
            TextButton(onClick = { show3dTools = !show3dTools }) { Text(if (show3dTools) "收起可选 3D 工具" else "展开可选 3D 模型与生成工具") }
            if (show3dTools) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { modelPicker.launch(arrayOf("*/*")) }, enabled = !busy && !generating) { Text("导入动画 GLB") }
                    TextButton(onClick = { prefs.visualMode = "illustrated"; visualMode = "illustrated"; version++; PetController.refresh(context) }, enabled = !busy) { Text("恢复动态立绘") }
                }
                Text("导入文件需要自带贴图、网格、骨骼动画，最大 40 MB；不支持外链资源和 Draco 压缩。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider()
                Text("用图片制作 3D 宠物", style = MaterialTheme.typography.titleMedium)
                Text("支持 Meshy 多图转 3D 协议及兼容中转。按上游能力接收 1–4 张图片，完成建模、绑定骨骼和走路动作后下载到手机。普通聊天 API 不具备这个接口。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = config.name, onValueChange = { config = config.copy(name = it) }, label = { Text("3D 服务名称") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = configLoaded && !generating)
                OutlinedTextField(value = config.url, onValueChange = { config = config.copy(url = it.trim()) }, label = { Text("HTTPS API 基础地址") }, placeholder = { Text("https://你的3D服务") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = configLoaded && !generating)
                OutlinedTextField(value = config.key, onValueChange = { config = config.copy(key = it.trim()) }, label = { Text("3D API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = configLoaded && !generating)
                OutlinedTextField(value = config.model, onValueChange = { config = config.copy(model = it.trim()) }, label = { Text("上游 3D 型号") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = configLoaded && !generating)
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    TextButton(onClick = { config = config.copy(url = "https://api.meshy.ai", name = "Meshy 官方") }, enabled = !generating && configLoaded) { Text("填入官方地址") }
                    OutlinedButton(onClick = { scope.launch { try { MeshyClient().validate(config); withContext(Dispatchers.IO) { PetConfigStore(context).save(config) }; note = "3D 配置已加密保存，尚未发起付费任务。" } catch (e: Exception) { note = e.message.orEmpty() } } }, enabled = !generating && configLoaded) { Text("保存配置") }
                }
                OutlinedButton(onClick = { pictures.launch(arrayOf("image/png", "image/jpeg", "image/webp")) }, enabled = !generating && !busy) { Text(if (selected.isEmpty()) "选择 1–4 张参考图" else "已选 ${selected.size} 张，重新选择") }
                if (selected.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { selected.forEach { uri -> PetReferenceThumbnail(uri) } }
                Text("建议同一成年角色的正面、侧面与全身，四肢清楚。复杂长裙或遮挡可能使自动绑骨失败；每张最多 10 MB，上传前会压缩。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (busy || generating) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Button(onClick = { confirm = true }, enabled = configLoaded && selected.isNotEmpty() && !busy && !generating) { Text("制作新 3D 宠物") }
                    if (generating) OutlinedButton(onClick = { PetGenerationService.cancel(context) }) { Text("停止等待") }
                    else if (prefs.generationTask.isNotBlank()) TextButton(onClick = { try { PetGenerationService.resume(context) } catch (e: Exception) { note = e.message.orEmpty() } }) { Text("继续获取") }
                }
                Text("停止等待不会撤销上游已提交任务或退款。任务 ID 会保留；继续时查询已有任务并完成剩余步骤（包括尚未提交的绑骨），不会重复提交已知任务。制作完成后本地离线播放，不逐帧调用 API。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(16.dp))
        }

        // Full-screen Intro Animation Preview Overlay
        if (previewIntroChar != null) {
            IntroAnimationOverlay(
                characterId = previewIntroChar!!,
                visible = true,
                onFinished = { previewIntroChar = null }
            )
        }
    }

    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("提交图片制作 3D 宠物") }, text = {
        Text("将把选择的 ${selected.size} 张图片发送至 ${config.url}，请求建模与骨骼绑定。服务可能分别计费，以你的上游账户价格为准。生成失败或停止等待不代表费用撤销。已有形象会保留，只有新文件检查通过后才替换。")
    }, confirmButton = { TextButton(onClick = {
        confirm = false; scope.launch {
            busy = true
            try {
                MeshyClient().validate(config)
                val count = withContext(Dispatchers.IO) { PetConfigStore(context).save(config); PetAssets.stageReferences(context, selected).size }
                PetGenerationService.start(context, count); note = "已开始制作，可离开本页，通知中能停止等待。"
            } catch (e: Exception) { note = e.message ?: "未能启动制作。" } finally { busy = false }
        }
    }) { Text("提交到这个服务") } }, dismissButton = { TextButton(onClick = { confirm = false }) { Text("返回检查") } })
}

@Composable
private fun PetReferenceThumbnail(uri: Uri) {
    val context = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 160) sample *= 2
                context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) }
            }.getOrNull()
        }
    }
    bitmap?.let { Image(it.asImageBitmap(), contentDescription = "已选择的参考图", modifier = Modifier.size(65.dp)) }
}
