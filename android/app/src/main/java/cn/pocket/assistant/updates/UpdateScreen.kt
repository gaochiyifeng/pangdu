package cn.pocket.assistant.updates

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Download is explicitly initiated here; leaving this screen cancels its coroutine and partial file. */
@Composable
fun UpdateScreen() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = remember { UpdateStore(context) }
    val client = remember { UpdateClient(context) }
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(store.configuration()) }
    var status by remember { mutableStateOf(store.status()) }
    var task by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var operationRevision by remember { mutableLongStateOf(0L) }
    var message by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<UpdateProgress?>(null) }
    var downloaded by remember { mutableStateOf<DownloadedUpdate?>(null) }
    fun refreshStatus() {
        config = store.configuration()
        status = store.status()
        val cached = downloaded ?: return
        if (!cached.matchesRelease(status.latest, BuildConfig.VERSION_CODE.toLong())) {
            // The daily worker can withdraw or replace a release while this screen is open.
            // Drop the action, but leave files already handed to the system installer alone.
            downloaded = null
            message = "之前下载的版本已不可用，请重新检查更新。"
        }
    }
    var installAllowed by remember { mutableStateOf(UpdateClient.canRequestInstalls(context)) }
    var notificationAllowed by remember { mutableStateOf(UpdateNotifications.enabled(context)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationAllowed = UpdateNotifications.enabled(context)
        message = if (it) "更新通知已开启" else "通知未开启；仍可在此页面查看检查结果"
    }
    val systemSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        installAllowed = UpdateClient.canRequestInstalls(context)
        notificationAllowed = UpdateNotifications.enabled(context)
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) {
            refreshStatus()
            installAllowed = UpdateClient.canRequestInstalls(context)
            notificationAllowed = UpdateNotifications.enabled(context)
        } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(client) {
        try { client.cleanupExpiredDownloads() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Cache cleanup is optional; checks and downloads still report their own failures. */ }
    }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            scope.launch { refreshStatus() }
        }
        store.preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { store.preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true; message = ""; operationRevision++
        task = scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { message = "已取消；未完成的下载会被清理"; throw cancelled }
            catch (error: UpdateException) { message = error.message.orEmpty() }
            catch (_: Exception) { message = "操作未完成，请检查网络、存储或系统设置后重试" }
            finally { busy = false; progress = null; refreshStatus() }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("胖嘟 ${BuildConfig.VERSION_NAME}（内部版本 ${BuildConfig.VERSION_CODE}）", style = MaterialTheme.typography.titleMedium)
        PortalBetaCard(
            installAllowed = installAllowed,
            onRequestInstallPermission = { systemSettings.launch(UpdateClient.unknownSourcesIntent(context)) },
            onRefreshInstallPermission = { installAllowed = UpdateClient.canRequestInstalls(context) },
        )
        HorizontalDivider()
        Text("公开稳定版通道", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("每天自动检查更新", modifier = Modifier.weight(1f))
            Switch(config.automatic, { value -> run {
                withContext(Dispatchers.IO) { store.configure(config.feedUrl, value) }
                UpdateScheduler.reconcile(context)
                message = if (value) "已开启每日检查" else "已关闭自动检查"
            } }, enabled = !busy)
        }
        Text("发现新版提醒你，下载和安装由你决定。", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { run {
            val captured = store.configuration()
            val result = try { client.check(captured.feedUrl) }
            catch (error: UpdateException) { withContext(Dispatchers.IO) { store.record(captured, null, error.message) }; throw error }
            withContext(Dispatchers.IO) { store.record(captured, result) }
            downloaded?.file?.delete(); downloaded = null
            message = if (result.available) "发现新版本 ${result.manifest.versionName}" else "当前已是最新版本"
        } }, enabled = !busy && config.feedUrl.isNotBlank()) { Text(if (busy && progress == null) "检查中…" else "检查更新") }
        if (!notificationAllowed) OutlinedButton(onClick = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else systemSettings.launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }, enabled = !busy) { Text("开启更新通知") }
        Text(status.message, style = MaterialTheme.typography.bodyMedium)
        if (status.checkedAt > 0) Text("上次检查：${DateFormat.getDateTimeInstance().format(Date(status.checkedAt))}", style = MaterialTheme.typography.bodySmall)
        if (status.notification.isNotBlank()) Text(status.notification, style = MaterialTheme.typography.bodySmall)
        status.latest?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }?.let { release ->
            HorizontalDivider()
            Text("新版本 ${release.versionName}", style = MaterialTheme.typography.titleMedium)
            Text("下载大小：${"%.1f".format(release.sizeBytes / 1048576.0)} MB", style = MaterialTheme.typography.bodySmall)
            if (release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { run {
                downloaded?.file?.delete(); downloaded = null
                progress = UpdateProgress(0, release.sizeBytes)
                val progressRevision = operationRevision
                downloaded = client.download(release) { update -> scope.launch {
                    if (operationRevision == progressRevision && task?.isActive == true) progress = update
                } }
                message = "已下载并校验，可安装"
            } }, enabled = !busy && downloaded == null) { Text("下载更新") }
        }
        progress?.let { value ->
            LinearProgressIndicator(progress = { (value.receivedBytes.toFloat() / value.totalBytes).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            Text("已下载 ${"%.1f".format(value.receivedBytes / 1048576.0)} / ${"%.1f".format(value.totalBytes / 1048576.0)} MB", style = MaterialTheme.typography.bodySmall)
        }
        if (busy) TextButton(onClick = { task?.cancel() }) { Text("取消当前操作") }
        downloaded?.let { update ->
            if (!installAllowed) OutlinedButton(onClick = { systemSettings.launch(UpdateClient.unknownSourcesIntent(context)) }, enabled = !busy) {
                Text("允许安装此来源应用")
            }
            Button(onClick = { run {
                installAllowed = UpdateClient.canRequestInstalls(context)
                if (!installAllowed) throw UpdateException("install_permission", "请先在系统中允许胖嘟安装此来源应用。")
                val intent = try {
                    client.installerIntent(context, update)
                } catch (error: UpdateException) {
                    // A connection failure can be retried with the same verified bytes. If the
                    // file or release failed validation, let the user check or download again.
                    if (error.code != "network_error") downloaded = null
                    throw error
                }
                if (downloaded != update) throw UpdateException("update_changed", "版本已变更，请重新检查。")
                context.startActivity(intent)
                message = "请在系统页面确认安装"
            } }, enabled = !busy && installAllowed) { Text("安装更新") }
        }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        OutlinedButton(onClick = {
            val dlUrl = if (BuildConfig.OPEN_SOURCE_MODE) {
                PortalAccountStore(context).load().portalBaseUrl.takeIf { it.isNotBlank() }?.let { "$it/download.html" }.orEmpty()
            } else {
                "https://portal.example.com/download.html"
            }
            if (dlUrl.isNotBlank()) {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(dlUrl)))
                }
            }
        }, enabled = !busy) { Text("在浏览器打开官网下载页") }
        HorizontalDivider()
        BackupSection()
    }
}

@Composable
private fun PortalBetaCard(
    installAllowed: Boolean,
    onRequestInstallPermission: () -> Unit,
    onRefreshInstallPermission: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountStore = remember { PortalAccountStore(context) }
    val betaClient = remember { PortalBetaClient(context) }

    var session by remember { mutableStateOf(accountStore.load()) }
    var serverUrl by remember { mutableStateOf(session.portalBaseUrl) }
    var email by remember { mutableStateOf(session.email) }
    var nickname by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totp by remember { mutableStateOf("") }
    var needTotp by remember { mutableStateOf(false) }
    var registerMode by remember { mutableStateOf(false) }
    var showServerField by remember { mutableStateOf(BuildConfig.OPEN_SOURCE_MODE || serverUrl.isBlank()) }

    val defaultDeviceInfo = remember { "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}".trim().take(120) }
    var applyDeviceInfo by remember { mutableStateOf(defaultDeviceInfo) }
    var applyReason by remember { mutableStateOf("") }
    var latestApp by remember { mutableStateOf<PortalBetaApplication?>(null) }
    var showInviteBox by remember { mutableStateOf(false) }
    var inviteCode by remember { mutableStateOf("") }
    var betaCheck by remember { mutableStateOf<PortalBetaCheckResult?>(null) }
    var betaProgress by remember { mutableStateOf<UpdateProgress?>(null) }
    var downloadedBetaFile by remember { mutableStateOf<java.io.File?>(null) }
    var betaBusy by remember { mutableStateOf(false) }
    var betaMessage by remember { mutableStateOf("") }

    fun runBeta(block: suspend () -> Unit) {
        if (betaBusy) return
        betaBusy = true
        betaMessage = ""
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: UpdateException) {
                betaMessage = err.message.orEmpty()
                session = accountStore.load()
            } catch (_: Exception) {
                betaMessage = "操作失败，请检查网络或服务器地址后重试。"
            } finally {
                betaBusy = false
                betaProgress = null
            }
        }
    }

    LaunchedEffect(session.isSignedIn) {
        if (session.isSignedIn && betaCheck == null) {
            runCatching {
                val res = betaClient.checkBeta(BuildConfig.VERSION_CODE.toLong())
                betaCheck = res
                latestApp = runCatching { betaClient.fetchMyApplication() }.getOrNull()
                session = accountStore.load()
            }
        }
    }

    cn.pocket.assistant.ui.MuseCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("账号与管理员内测下发（可选）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (session.isSignedIn) "${session.email} · " + when {
                            session.role == "admin" -> "管理员（可在后台审批与发放内测）"
                            session.releaseTrack == "beta" -> "管理员已批准内测 (beta)"
                            else -> "普通稳定版账号（可提交内测申请）"
                        } else "仅管理员可发放内测版；注册后只能提交内测申请，等管理员批准后即可下载。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (session.isSignedIn) {
                    TextButton(onClick = {
                        runBeta {
                            betaClient.logout()
                            PortalRelayTicketManager.clear(context)
                            session = accountStore.load()
                            betaCheck = null
                            latestApp = null
                            downloadedBetaFile?.delete()
                            downloadedBetaFile = null
                            betaMessage = "已退出账号，官方中转凭据已清除。"
                        }
                    }, enabled = !betaBusy) { Text("退出") }
                }
            }

            if (!session.isSignedIn) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !registerMode,
                        onClick = { registerMode = false; betaMessage = "" },
                        label = { Text("登录已有账号") },
                    )
                    FilterChip(
                        selected = registerMode,
                        onClick = { registerMode = true; needTotp = false; betaMessage = "" },
                        label = { Text("注册普通账号") },
                    )
                }
                if (showServerField) {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("账号服务器地址（HTTPS）") },
                        placeholder = { Text("https://portal.example.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("邮箱") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (registerMode) {
                    OutlinedTextField(
                        value = nickname,
                        onValueChange = { nickname = it.take(32) },
                        label = { Text("昵称（方便管理员识别，可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(if (registerMode) "设置密码（至少 8 位且含字母和数字）" else "密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!registerMode && needTotp) {
                    OutlinedTextField(
                        value = totp,
                        onValueChange = { totp = it.filter(Char::isDigit).take(6) },
                        label = { Text("验证器 6 位动态码") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!registerMode) {
                        Button(
                            onClick = {
                                runBeta {
                                    when (val out = betaClient.login(serverUrl, email, password, totp)) {
                                        is PortalLoginOutcome.NeedTotp -> {
                                            needTotp = true
                                            betaMessage = "此账号开启了二次验证，请输入验证器中的 6 位动态码。"
                                        }
                                        is PortalLoginOutcome.SignedIn -> {
                                            session = out.session
                                            password = ""
                                            totp = ""
                                            needTotp = false
                                            val relayRes = runCatching { PortalRelayTicketManager.refreshAndSync(context, force = true) }.getOrNull()
                                            val res = betaClient.checkBeta(BuildConfig.VERSION_CODE.toLong())
                                            betaCheck = res
                                            latestApp = runCatching { betaClient.fetchMyApplication() }.getOrNull()
                                            val relayTip = if (relayRes != null) "官方中转已激活；" else ""
                                            betaMessage = if (res.updateAvailable && res.release != null) {
                                                "登录成功！${relayTip}收到管理员下发的内测版 ${res.release.versionName}"
                                            } else {
                                                "登录成功！${relayTip}当前暂无新的内测下发。"
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = !betaBusy && serverUrl.isNotBlank() && email.isNotBlank() && password.isNotBlank(),
                        ) { Text(if (betaBusy) "登录中…" else "登录并检查内测") }
                    } else {
                        Button(
                            onClick = {
                                runBeta {
                                    val cfg = betaClient.fetchSiteConfig(serverUrl)
                                    if (cfg.emailVerificationRequired) {
                                        val cleanBase = betaClient.normalizeBaseUrl(serverUrl)
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("$cleanBase/register.html")))
                                        }
                                        betaMessage = "该服务器启用了邮箱验证码，已为你打开网页注册页；注册完回到这里登录并提交内测申请。"
                                    } else {
                                        session = betaClient.register(serverUrl, email, password, nickname)
                                        password = ""
                                        registerMode = false
                                        val relayRes = runCatching { PortalRelayTicketManager.refreshAndSync(context, force = true) }.getOrNull()
                                        betaCheck = betaClient.checkBeta(BuildConfig.VERSION_CODE.toLong())
                                        latestApp = runCatching { betaClient.fetchMyApplication() }.getOrNull()
                                        val relayTip = if (relayRes != null) "官方中转已激活；" else ""
                                        betaMessage = "普通稳定版账号已注册并登录！${relayTip}如需内测版请填写下方信息提交内测申请。"
                                    }
                                }
                            },
                            enabled = !betaBusy && serverUrl.isNotBlank() && email.isNotBlank() && password.length >= 8,
                        ) { Text(if (betaBusy) "注册中…" else "注册普通账号") }
                    }
                    if (!showServerField) {
                        TextButton(onClick = { showServerField = true }, enabled = !betaBusy) { Text("改服务器") }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            runBeta {
                                val res = betaClient.checkBeta(BuildConfig.VERSION_CODE.toLong())
                                betaCheck = res
                                latestApp = runCatching { betaClient.fetchMyApplication() }.getOrNull()
                                session = accountStore.load()
                                downloadedBetaFile?.delete()
                                downloadedBetaFile = null
                                betaMessage = when {
                                    res.updateAvailable && res.release != null -> "收到管理员下发的内测版 ${res.release.versionName}（构建 ${res.release.versionCode}）"
                                    res.release != null -> "当前已是管理员下发的最新内测版（${res.release.versionName}）"
                                    else -> "管理员暂未向你下发新的内测版本。"
                                }
                            }
                        },
                        enabled = !betaBusy,
                    ) { Text(if (betaBusy && betaProgress == null) "检查中…" else "检查内测更新") }
                    if (session.role == "admin" && session.portalBaseUrl.isNotBlank()) {
                        OutlinedButton(onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("${session.portalBaseUrl}/admin.html#beta")))
                            }
                        }, enabled = !betaBusy) { Text("去管理后台发放") }
                    } else if (session.releaseTrack == "beta") {
                        OutlinedButton(onClick = {
                            runBeta {
                                session = betaClient.leaveBeta()
                                betaCheck = null
                                betaMessage = "已退出内测通道，切回稳定版。"
                            }
                        }, enabled = !betaBusy) { Text("退出内测") }
                    }
                }

                if (session.role != "admin") {
                    val app = latestApp
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("内测资格申请（仅管理员可批准发放）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            if (app != null) {
                                val statusLabel = when (app.status) {
                                    "pending" -> "⏳ 申请待管理员审核与发放"
                                    "approved" -> "✅ 管理员已批准你的内测申请"
                                    "rejected" -> "❌ 上次申请未通过（可重新提交）"
                                    else -> app.status
                                }
                                Text(statusLabel, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                if (app.adminNote.isNotBlank()) {
                                    Text("管理员备注：${app.adminNote}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            } else if (!session.isBetaEligible) {
                                Text("当前账号为稳定版。提交申请后，管理员会在后台核验并定向发放内测安装包。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (app?.status != "pending") {
                                OutlinedTextField(
                                    value = applyDeviceInfo,
                                    onValueChange = { applyDeviceInfo = it.take(120) },
                                    label = { Text("当前设备信息") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = applyReason,
                                    onValueChange = { applyReason = it.take(300) },
                                    label = { Text("申请说明（想测什么场景，可选）") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedButton(
                                        onClick = {
                                            runBeta {
                                                latestApp = betaClient.applyForBeta("android", applyDeviceInfo, applyReason)
                                                applyReason = ""
                                                betaMessage = "内测申请已提交！请等待管理员审批并逐个定向发送内测包。"
                                            }
                                        },
                                        enabled = !betaBusy,
                                    ) { Text("提交内测申请") }
                                }
                            }
                        }
                    }
                }

                betaCheck?.release?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }?.let { rel ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                (if (rel.forced) "【重点内测】" else "【内测下发】") + "${rel.versionName}（构建 ${rel.versionCode}）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            if (rel.sizeBytes > 0) {
                                Text("安装包大小：${"%.1f".format(rel.sizeBytes / 1048576.0)} MB · SHA-256 ${rel.sha256.take(12)}…", fontSize = 11.5.sp)
                            }
                            if (rel.notes.isNotBlank()) Text(rel.notes, style = MaterialTheme.typography.bodySmall)
                            betaProgress?.let { p ->
                                LinearProgressIndicator(
                                    progress = { (p.receivedBytes.toFloat() / p.totalBytes.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text("已下载 ${"%.1f".format(p.receivedBytes / 1048576.0)} / ${"%.1f".format(p.totalBytes / 1048576.0)} MB", fontSize = 11.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (downloadedBetaFile == null) {
                                    Button(
                                        onClick = {
                                            runBeta {
                                                betaProgress = UpdateProgress(0, rel.sizeBytes.coerceAtLeast(1L))
                                                val file = betaClient.downloadAndVerifyBetaApk(rel) { prog ->
                                                    scope.launch { betaProgress = prog }
                                                }
                                                downloadedBetaFile = file
                                                betaMessage = "内测包已通过 SHA-256 与签名一致校验，点击安装即可升级。"
                                            }
                                        },
                                        enabled = !betaBusy,
                                    ) { Text("下载并校验内测包") }
                                } else {
                                    if (!installAllowed) {
                                        OutlinedButton(onClick = onRequestInstallPermission, enabled = !betaBusy) {
                                            Text("允许安装应用")
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            onRefreshInstallPermission()
                                            val file = downloadedBetaFile ?: return@Button
                                            if (!UpdateClient.canRequestInstalls(context)) {
                                                betaMessage = "请先在系统设置中允许胖嘟安装未知应用，授权后返回再点一次安装。"
                                                onRequestInstallPermission()
                                                return@Button
                                            }
                                            runCatching {
                                                context.startActivity(betaClient.installerIntent(context, file))
                                            }.onSuccess {
                                                betaMessage = "已唤起系统安装器，请确认升级。"
                                            }.onFailure { err ->
                                                betaMessage = "唤起系统安装器失败：${err.message ?: err.javaClass.simpleName}"
                                            }
                                        },
                                        enabled = !betaBusy,
                                    ) { Text("立即安装内测版") }
                                }
                            }
                        }
                    }
                }
            }

            if (betaMessage.isNotBlank()) {
                Text(betaMessage, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
