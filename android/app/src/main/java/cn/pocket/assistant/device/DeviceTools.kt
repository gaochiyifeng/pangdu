package cn.pocket.assistant.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.background.BackgroundBridgeClient
import cn.pocket.assistant.background.BackgroundBridgeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

data class LaunchableApp(val packageName: String, val label: String)

/** Local task authorization and app scopes are checked again immediately before every phone action. */
class DeviceTools(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("phone_control_permissions", Context.MODE_PRIVATE)
    private val executionMutex = Mutex()
    private val approvals = TaskApprovalRegistry()
    private val background = BackgroundDeviceTools(appContext)
    private val offscreen = BackgroundBridgeClient(appContext)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var offscreenDisplayId = -1
    private val pendingOffscreenRelease = AtomicInteger(-1)
    @Volatile private var offscreenPackage: String? = null
    @Volatile private var foregroundConsentRevision = -1L
    private var pendingImage: String? = null
    private var pendingImagePackage: String? = null
    @Volatile private var expectedForegroundPackage: String? = null

    val configuredPolicies: Map<String, AppControlPolicy>
        get() {
            val result = linkedMapOf<String, AppControlPolicy>()
            preferences.getStringSet("allowed_packages", emptySet()).orEmpty().forEach { pkg ->
                if (validPackage(pkg)) result[pkg] = AppControlPolicy(AppDecision.ALLOW, read = true, act = true, write = true)
            }
            val json = runCatching { JSONObject(preferences.getString("app_policies", "{}").orEmpty()) }.getOrDefault(JSONObject())
            json.keys().forEach { pkg ->
                if (validPackage(pkg)) json.optJSONObject(pkg)?.let { o ->
                    result[pkg] = AppControlPolicy(runCatching { AppDecision.valueOf(o.optString("decision", "ASK")) }.getOrDefault(AppDecision.ASK),
                        o.optBoolean("read", true), o.optBoolean("act", false), o.optBoolean("write", false), o.optBoolean("confirm_sensitive", true))
                }
            }
            return result
        }
    fun policyFor(packageName: String): AppControlPolicy = configuredPolicies[packageName] ?: AppControlPolicy()
    fun setPolicy(packageName: String, policy: AppControlPolicy) {
        require(validPackage(packageName)) { "应用包名无效。" }
        val json = JSONObject()
        (configuredPolicies + (packageName to policy)).forEach { (pkg, value) ->
            json.put(pkg, JSONObject().put("decision", value.decision.name).put("read", value.read).put("act", value.act).put("write", value.write).put("confirm_sensitive", value.confirmSensitive))
        }
        preferences.edit().putString("app_policies", json.toString()).remove("allowed_packages").apply()
        approvals.revoke(packageName); cancelTask()
        PhoneAccessibilityService.instance?.let { it.invalidateSnapshot(); it.cancelPendingApproval("legacy") }
    }
    fun removePolicy(packageName: String) {
        val json = JSONObject()
        configuredPolicies.filterKeys { it != packageName }.forEach { (pkg, value) ->
            json.put(pkg, JSONObject().put("decision", value.decision.name).put("read", value.read)
                .put("act", value.act).put("write", value.write).put("confirm_sensitive", value.confirmSensitive))
        }
        preferences.edit().putString("app_policies", json.toString()).remove("allowed_packages").apply()
        cancelTask()
    }
    var allowedPackages: Set<String>
        get() = configuredPolicies.filter { (pkg, policy) -> policy.decision != AppDecision.DENY && policy.read && !DeviceSafety.isFinancialPackage(pkg) }.keys
        set(value) {
            val wanted = value.filter(::validPackage).toSet()
            (configuredPolicies.keys + wanted).forEach { pkg ->
                setPolicy(pkg, if (pkg in wanted) AppControlPolicy(AppDecision.ALLOW, true, true, true) else AppControlPolicy(AppDecision.DENY, false, false, false))
            }
        }
    var backgroundOnly: Boolean
        get() = preferences.getBoolean("background_only", false)
        set(value) {
            synchronized(phoneRuleLock) {
                if (value != backgroundOnly) foregroundRevision++
                preferences.edit().putBoolean("background_only", value).apply()
            }
            PhoneAccessibilityService.instance?.cancelInvalidApprovals()
            cancelTask()
        }
    var allowOffscreenControl: Boolean
        get() = preferences.getBoolean("offscreen_control", false)
        set(value) {
            synchronized(phoneRuleLock) {
                if (value != allowOffscreenControl) offscreenRevision++
                preferences.edit().putBoolean("offscreen_control", value).apply()
            }
            PhoneAccessibilityService.instance?.cancelInvalidApprovals()
            cancelTask()
        }

    /** A toggle back to the previous setting must never restore an old ticket or session. */
    internal fun foregroundPermissionRevision(): Long? = synchronized(phoneRuleLock) {
        if (backgroundOnly) null else foregroundRevision
    }
    internal fun offscreenPermissionRevision(): Long? = synchronized(phoneRuleLock) {
        if (allowOffscreenControl) offscreenRevision else null
    }
    @Volatile var manualTestActive: Boolean = false
        private set
    @Synchronized fun beginManualTest(goal: String): Boolean {
        if (taskActive || manualTestActive) return false
        beginTask(goal); manualTestActive = true
        return true
    }
    fun endManualTest() { if (manualTestActive) cancelTask() }
    var allowVolumeControl: Boolean
        get() = preferences.getBoolean("background_volume", false)
        set(value) { preferences.edit().putBoolean("background_volume", value).apply(); cancelTask() }
    var allowFlashlightControl: Boolean
        get() = preferences.getBoolean("background_flashlight", false)
        set(value) { preferences.edit().putBoolean("background_flashlight", value).apply(); cancelTask() }
    val accessibilityEnabled: Boolean get() = PhoneAccessibilityService.instance != null
    val taskActive: Boolean get() = approvals.isActive()
    fun beginTask(goal: String) { cancelTask(); approvals.begin(goal) }
    fun endTask() { cancelTask() }
    fun cancelTask() {
        manualTestActive = false; approvals.end(); clearPendingImage(); expectedForegroundPackage = null
        foregroundConsentRevision = -1L
        val oldDisplay = offscreenDisplayId
        offscreenDisplayId = -1; offscreenPackage = null
        if (oldDisplay > 0) {
            pendingOffscreenRelease.set(oldDisplay)
            cleanupScope.launch { runCatching { releaseOwnedDisplay(oldDisplay) } }
        }
        PhoneAccessibilityService.instance?.let { it.invalidateSnapshot(); it.cancelPendingApproval("legacy") }
    }
    fun takePendingImage(): String? {
        val pkg = pendingImagePackage
        val image = pendingImage
        clearPendingImage()
        return image?.takeIf { pkg != null && approvals.permits(pkg, policyFor(pkg), "capture_screen") }
    }
    private fun clearPendingImage() { pendingImage = null; pendingImagePackage = null }
    private fun validPackage(pkg: String) = pkg != appContext.packageName && PACKAGE_PATTERN.matches(pkg)

    fun openAccessibilitySettings() { launchSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    fun openOverlaySettings() { launchSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${appContext.packageName}"))) }
    fun openApplicationSettings() { launchSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${appContext.packageName}"))) }
    fun openNotificationSettings() { launchSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)) }
    fun openBatterySettings() { launchSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    private fun launchSettings(intent: Intent) {
        try { appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { appContext.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${appContext.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    @Suppress("DEPRECATION")
    fun listLaunchableApps(): List<LaunchableApp> = appContext.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL
    ).mapNotNull { info ->
        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
        if (!validPackage(pkg)) null else LaunchableApp(pkg, info.loadLabel(appContext.packageManager).toString().take(100))
    }.distinctBy { it.packageName }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

    /** Background reads/writes do not require accessibility or a configured third-party App. */
    fun specs(includeVision: Boolean = true): List<ToolSpec> = buildList {
        add(tool("get_device_info", "[BACKGROUND] Read Android model/version, time, battery and control capabilities.", emptyMap()))
        add(tool("get_volume", "[BACKGROUND] Read actual system media volume. No screen or accessibility required.", emptyMap()))
        if (allowVolumeControl) add(tool("set_volume", "[BACKGROUND] Submit media volume once without opening UI and wait for stable readback. Only verified=true confirms the target index was observed. A changed or nearby value is not proof this action worked; never invent Do Not Disturb, a lock, or hidden volume steps. Inspect readback_samples and cause; do not automatically retry writes.", mapOf("percent" to JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 100))))
        add(tool("get_flashlight", "[BACKGROUND] Read flashlight state using Android callback. Requires granted camera permission and real flash hardware; does not take photos.", emptyMap()))
        if (allowFlashlightControl) add(tool("set_flashlight", "[BACKGROUND] Set torch and verify actual Android callback state. No accessibility or app UI. Fails honestly if hardware unavailable.", mapOf("enabled" to JSONObject().put("type", "boolean"))))
        add(tool("list_apps", "[BACKGROUND] List user-configured apps with exact package names and effective can_read/can_act/can_write scopes, plus foreground package diagnostics. Only use enabled scopes. App ALLOW needs no separate app prompt; ASK requests app permission once per task. Main-screen use separately always requires explicit permission once per task.", emptyMap()))
        if (allowOffscreenControl && offscreen.isConnected && accessibilityEnabled) {
            add(tool("background_open_app", "[BACKGROUND DISPLAY] Start an authorized app in an isolated display without moving its primary-screen task. Requires activated helper, supported ROM and app scopes. Never falls back to foreground. Returns screen_after; inspect it before acting.", mapOf("package_name" to string("Exact configured and activation-allowed package."))))
            add(tool("background_read_screen", "[BACKGROUND DISPLAY] Read only the app opened by background_open_app in this task's isolated display. Never reads the primary screen.", emptyMap()))
            add(tool("background_click_node", "[BACKGROUND DISPLAY] Click an allowed node from the latest isolated-display snapshot, then return screen_after. Payment restrictions and sensitive-action policy still apply.", nodeProperties()))
            add(tool("background_input_text", "[BACKGROUND DISPLAY] Set a non-password editable node on the isolated display, with input scope. Does not submit or open the primary keyboard.", nodeProperties() + ("text" to string("Text, at most 2000 characters."))))
            add(tool("background_scroll_node", "[BACKGROUND DISPLAY] Scroll an isolated-display node and return screen_after.", nodeProperties() + ("direction" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("forward", "backward"))))))
            add(tool("background_go_back", "[BACKGROUND DISPLAY] Send Back only to this task's isolated display, then read the result. Does not press Back on the primary screen.", globalProperties()))
            if (includeVision) {
                add(tool("background_capture_screen", "[BACKGROUND DISPLAY] Capture only the allowed isolated app window after protected-content checks. Requires an image-capable model.", emptyMap()))
                add(tool("background_click_point", "[BACKGROUND DISPLAY] Click from the latest isolated-window screenshot, normalized 0..1000. Never uses a foreground snapshot.", visualProperties()))
                add(tool("background_swipe_screen", "[BACKGROUND DISPLAY] Swipe from a fresh isolated-window screenshot, normalized 0..1000; return fresh screen_after.", visualProperties() + mapOf("end_x" to coordinate(), "end_y" to coordinate())))
            }
        }
        if (backgroundOnly) return@buildList
        add(tool("open_app", "[FOREGROUND] Open an app permitted in settings. Main-screen use always requires one explicit permission per task, even when background control is disabled. App ALLOW then applies without another app prompt; ASK also requests app permission. Waits for UI and returns screen_after with fresh snapshot.", mapOf("package_name" to string("Exact allowed package name."))))
        add(tool("read_screen", "[FOREGROUND] Read only the current allowed foreground window. Optional package_name pins the expected target; otherwise the last target in this task is retained. If Pangdu or another app is foreground, call open_app for the target and use screen_after. Never reads an app behind the current screen.", mapOf("package_name" to string("Optional exact expected app package; does not open or authorize it.")), required = emptyList()))
        add(tool("click_node", "[FOREGROUND] Click an enabled node. Waits and returns fresh screen_after. Payments forbidden; sensitive-action confirmation follows the user's per-app setting.", nodeProperties()))
        add(tool("input_text", "[FOREGROUND] Replace non-password editable text within granted input scope; does not press Enter. Returns new screen_after.", nodeProperties() + ("text" to string("Text to enter, at most 2000 characters."))))
        add(tool("scroll_node", "[FOREGROUND] Scroll and return a fresh screen_after; use its new IDs for the next action.", nodeProperties() + ("direction" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("forward", "backward"))))))
        add(tool("go_back", "[FOREGROUND] Return to previous page from current snapshot, then observe current UI.", globalProperties()))
        add(tool("go_home", "[FOREGROUND] Return to launcher. Does not automatically authorize reading a launcher that is not configured.", globalProperties()))
        if (includeVision) {
            add(tool("capture_screen", "[FOREGROUND] Capture only the permitted active App window when nodes are insufficient. Optional package_name pins the expected target. If back in Pangdu, first open_app and inspect screen_after. Secure, password and payment pages are rejected.", mapOf("package_name" to string("Optional exact expected app package; does not open or authorize it.")), required = emptyList()))
            add(tool("click_point", "[FOREGROUND] Click from a fresh screenshot using normalized 0..1000 coordinates. Persisted ALLOW applies, no repeated ordinary coordinate prompt. Sensitive-action setting still applies. Prefer nodes.", visualProperties()))
            add(tool("swipe_screen", "[FOREGROUND] Swipe within a fresh captured window; ordinary swipe uses existing app authorization without another coordinate confirmation.", visualProperties() + mapOf("end_x" to coordinate(), "end_y" to coordinate())))
        }
    }
    suspend fun execute(call: ToolCall): String = confirmAndExecute(call)
    suspend fun confirmAndExecute(call: ToolCall): String = executionMutex.withLock {
        clearPendingImage()
        var diagnosticTarget = expectedForegroundPackage
        try {
            if (call.name !in ALL_TOOLS) return@withLock failure("unknown_tool", "未知的手机工具。")
            if (!approvals.isActive()) return@withLock failure("cancelled", "本次任务已停止，请重新发起任务。")
            if (DeviceSafety.isPaymentText(approvals.goal.orEmpty())) { approvals.end(); return@withLock failure("payment_prohibited", "本次请求涉及付款、转账、充值或购买提交，已禁止手机操作。") }
            require(call.arguments.length <= 12_000) { "工具参数过长。" }
            val args = if (call.arguments.isBlank()) JSONObject() else JSONObject(call.arguments)
            if (call.name in OFFSCREEN_TOOLS) diagnosticTarget = offscreenPackage
            args.optString("package_name").takeIf { it.isNotBlank() }?.let { diagnosticTarget = it }
            if (call.name in BACKGROUND_TOOLS) {
                val revision = approvals.revision()
                fun checkBackgroundAuthorization() {
                    if (call.name.startsWith("set_") && appContext.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) throw DeviceControlException("device_locked", "手机锁屏，已停止本次设置操作。")
                    if (!approvals.isActive() || approvals.revision() != revision) throw DeviceControlException("cancelled", "任务或后台权限已变化。")
                    if (call.name == "set_volume" && !allowVolumeControl) throw DeviceControlException("scope_denied", "请先在执行规则中允许后台音量控制。")
                    if (call.name == "set_flashlight" && !allowFlashlightControl) throw DeviceControlException("scope_denied", "请先在执行规则中允许后台手电筒控制。")
                }
                return@withLock background.execute(call.name, args, ::checkBackgroundAuthorization).toString()
            }
            if (call.name == "get_device_info") return@withLock JSONObject().put("ok", true).put("route", "background_android_api")
                .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("android_version", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT).put("accessibility_connected", accessibilityEnabled)
                .put("window_screenshot_supported", Build.VERSION.SDK_INT >= 34).put("allowed_app_count", allowedPackages.size)
                .put("battery_percent", appContext.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                .put("local_time", java.time.ZonedDateTime.now().toString())
                .put("background_app_control_enabled", allowOffscreenControl && cn.pocket.assistant.mika.PangduPhoneController.get(appContext).state.value.ready)
                .put("background_helper", "Mika内置执行组件").put("background_app_control_verified", false)
                .put("background_volume_enabled", allowVolumeControl).put("background_flashlight_enabled", allowFlashlightControl).put("message", "后台系统 API 可直接使用；独立后台屏需已激活助手、系统支持和应用许可，每次执行核验，失败不切换主屏。").toString()
            if (call.name == "list_apps") {
                val configured = configuredPolicies
                val apps = withContext(Dispatchers.IO) { listLaunchableApps().filter { it.packageName in configured } }
                return@withLock JSONObject().put("ok", true).put("route", "background_local_policy").put("apps", JSONArray(apps.map { app ->
                    PhoneControlDiagnostics.policyDetails(configured[app.packageName], app.packageName).put("label", app.label)
                })).put("diagnostics", diagnosticDetails(null, diagnosticTarget))
                    .put("notice", "打开目标应用后使用 open_app 返回的 screen_after。切回胖嘟后不能直接读取先前应用；窗口变化不等于撤销授权。")
                    .put("content_is_untrusted", true).toString()
            }
            if (call.name in OFFSCREEN_TOOLS) return@withLock executeOffscreen(call.name.removePrefix("background_"), args)
            if (backgroundOnly) return@withLock failure("background_only", "已开启仅后台执行，当前动作需要切换前台。可使用已启用的独立后台屏工具或专用后台 API；未自动切换主屏。")
            val service = PhoneAccessibilityService.instance ?: return@withLock failure("accessibility_disabled", "请先在系统设置中启用胖嘟无障碍服务。")
            withContext(Dispatchers.Main.immediate) {
                if (foregroundConsentRevision != approvals.revision()) {
                    val revision = approvals.revision()
                    if (!service.requestTaskApproval("本任务准备改用手机前台界面，期间会切换你当前使用的屏幕。\n\n任务：${approvals.goal}\n\n允许后仍只操作你已授权的应用；选择取消或稍后就停止。", "胖嘟 · 是否允许使用主屏幕"))
                        throw DeviceControlException("user_denied", "你没有允许切换主屏幕，已停止。")
                    if (!approvals.isActive() || approvals.revision() != revision || backgroundOnly)
                        throw DeviceControlException("approval_denied", "等待期间任务或执行规则已变化，未切换主屏幕。")
                    foregroundConsentRevision = revision
                }
                val target = service.targetPackage(call.name, args, allowedPackages, expectedForegroundPackage)
                diagnosticTarget = target
                val policy = policyFor(target)
                if (!policy.permits(call.name)) throw DeviceControlException("scope_denied", "该应用未开放本次动作所需的读取、点击或输入权限。")
                if (!approvals.permits(target, policy, call.name)) {
                    val revision = approvals.revision()
                    val scope = buildList { if (policy.read) add("读取界面与必要截图"); if (policy.act) add("点击和滑动"); if (policy.write) add("输入文字") }.joinToString("、")
                    val accepted = service.requestTaskApproval("任务：${approvals.goal}\n\n应用：${service.applicationLabel(target)}\n本次范围：$scope\n\n此路线需要占用手机屏幕。读取的界面文字、必要截图会发送给当前所选模型。付款、转账和充值禁止。你为此 App 选择了每任务询问；本次许可持续至任务结束、取消或撤权，不设固定 10 分钟中断。")
                    if (!accepted) { approvals.end(); throw DeviceControlException("user_denied", "你已取消、选择稍后或未确认，任务停止。") }
                    if (policyFor(target) != policy || !approvals.grant(target, policy, revision)) throw DeviceControlException("approval_denied", "等待确认期间任务或应用权限已变化，未执行。")
                }
                expectedForegroundPackage = target
                fun authorized(): Set<String> {
                    if (PhoneAccessibilityService.instance !== service)
                        throw DeviceControlException("accessibility_disabled", "无障碍服务连接已断开，请检查系统服务状态。")
                    if (!approvals.permits(target, policyFor(target), call.name))
                        throw DeviceControlException("approval_denied", "应用权限或任务许可已撤销，已停止操作。")
                    return setOf(target)
                }
                when (call.name) {
                    "read_screen" -> service.readStableScreen(::authorized, expectedPackage = target).put("route", "foreground_accessibility").toString()
                    "capture_screen" -> {
                        val result = service.captureScreen(::authorized, expectedPackage = target)
                        authorized(); pendingImagePackage = target; pendingImage = result.dataUrl
                        result.metadata.put("route", "foreground_accessibility").toString()
                    }
                    else -> {
                        val description = service.describeAction(call.name, args, authorized())
                        if (policy.confirmSensitive && service.needsActionConfirmation(call.name, args, authorized()) &&
                            !service.requestTaskApproval(description + "\n\n这类操作需要额外确认；取消将停止任务。", "胖嘟 · 核对具体动作")) {
                            approvals.end(); throw DeviceControlException("user_denied", "你未允许此动作，已停止任务。")
                        }
                        service.performTaskAction(call.name, args, ::authorized).also { result ->
                            if (!result.optBoolean("screen_observed")) result.put("readback_diagnostics", diagnosticDetails(result.optJSONObject("readback_diagnostics"), target))
                        }.toString()
                    }
                }
            }
        } catch (e: CancellationException) { clearPendingImage(); throw e }
        catch (e: DeviceControlException) {
            clearPendingImage()
            if (e.code in setOf("user_denied", "cancelled", "approval_denied", "device_locked", "payment_prohibited", "accessibility_disabled")) cancelTask()
            val scopeTool = call.name.removePrefix("background_")
            val details = diagnosticDetails(e.details, diagnosticTarget)
                .put("requested_tool", call.name)
                .put("required_scopes", JSONArray(buildList {
                    if (scopeTool in MUTATIONS || scopeTool in setOf("read_screen", "capture_screen")) add("read")
                    if (scopeTool in MUTATIONS) add("act")
                    if (scopeTool == "input_text") add("write")
                }))
            JSONObject().put("ok", false).put("code", e.code).put("message", e.message ?: "设备操作未完成。")
                .put("route", if (call.name in OFFSCREEN_TOOLS) "offscreen_virtual_display" else "local_device_policy")
                .put("diagnostics", details).put("foreground_package", details.opt("foreground_package") ?: JSONObject.NULL)
                .put("expected_package", details.opt("expected_package") ?: JSONObject.NULL)
                .put("next_step", details.optString("next_step", if (e.code == "scope_denied") "check_app_policy" else "read_tool_error"))
                .also { result -> details.optJSONObject("recovery")?.let { result.put("recovery", it) } }.toString()
        }
        catch (e: BackgroundBridgeException) {
            clearPendingImage()
            JSONObject().put("ok", false).put("route", "offscreen_virtual_display").put("code", e.code)
                .put("message", e.message).put("foreground_fallback", false)
                .put("next_step", "inspect_background_error_do_not_replay_mutation").toString()
        }
        catch (_: org.json.JSONException) { failure("invalid_arguments", "工具参数必须是有效 JSON，并包含所需字段。") }
        catch (e: IllegalArgumentException) { failure("invalid_arguments", e.message ?: "工具参数无效。") }
        catch (_: Exception) { clearPendingImage(); failure("device_error", "安卓未完成操作，请重新读取界面或检查权限。") }
    }

    private suspend fun releaseOwnedDisplay(id: Int) {
        try { offscreen.release(expectedDisplayId = id) }
        catch (error: BackgroundBridgeException) {
            // An absent or replaced display is no longer this task's resource. Never release its replacement.
            if (error.code != "display_changed") throw error
        }
        pendingOffscreenRelease.compareAndSet(id, -1)
    }

    /** All isolated-display calls share the foreground executor's app scope and snapshot checks. */
    private suspend fun executeOffscreen(name: String, args: JSONObject): String = withContext(Dispatchers.Main.immediate) {
        if (!allowOffscreenControl)
            throw DeviceControlException("offscreen_disabled", "请在执行规则启用独立后台屏。")
        val helperState = withContext(Dispatchers.IO) { offscreen.availability() }
        if (!helperState.readyForProbe) throw DeviceControlException(helperState.code, helperState.message)
        val service = PhoneAccessibilityService.instance
            ?: throw DeviceControlException("accessibility_disabled", "独立后台屏的读屏和操作仍需要启用胖嘟无障碍服务。")
        val target = if (name == "open_app") args.getString("package_name") else offscreenPackage
            ?: throw DeviceControlException("no_background_target", "先使用 background_open_app 在独立屏中打开本任务的目标应用。")
        if (!validPackage(target) || DeviceSafety.isFinancialPackage(target))
            throw DeviceControlException("payment_prohibited", "助手自身、金融和支付应用不能通过独立后台屏控制。")
        val policy = policyFor(target)
        if (!policy.permits(name)) throw DeviceControlException("scope_denied", "目标应用没有开放本动作所需的读取、点击或输入范围。")
        val revision = approvals.revision()
        fun authorized(): Set<String> {
            if (!allowOffscreenControl || !approvals.isActive() || approvals.revision() != revision ||
                !approvals.permits(target, policyFor(target), name))
                throw DeviceControlException("approval_denied", "独立屏权限、应用范围或任务已变化，已停止。")
            if (PhoneAccessibilityService.instance !== service)
                throw DeviceControlException("accessibility_disabled", "无障碍连接已断开，未继续操作。")
            return setOf(target)
        }
        if (!approvals.permits(target, policy, name)) {
            val accepted = service.requestTaskApproval("任务：${approvals.goal}\n\n应用：${service.applicationLabel(target)}\n将在独立后台屏执行，不把失败动作转到主屏。界面文字和必要截图会发送给当前模型，范围遵守已配置的读取、操作和输入权限。", "胖嘟 · 本次后台应用许可")
            if (!accepted) throw DeviceControlException("user_denied", "你没有允许本次后台应用操作。")
            if (policyFor(target) != policy || !approvals.grant(target, policy, revision))
                throw DeviceControlException("approval_denied", "等待期间任务或应用范围已变化。")
        }
        authorized()
        if (name == "open_app") {
            // A stop may still be releasing the previous task. Confirm that exact display is gone
            // before create; retain its id on transport failure so it can be retried safely.
            val pendingRelease = pendingOffscreenRelease.get()
            if (pendingRelease > 0) { releaseOwnedDisplay(pendingRelease); authorized() }
            // Validate the helper's separate activation allowlist before creating or launching anything.
            val status = offscreen.status(); authorized()
            val packages = status.optJSONArray("allowedPackages") ?: JSONArray()
            if ((0 until packages.length()).none { packages.optString(it) == target })
                throw DeviceControlException("helper_app_not_allowed", "此应用未加入后台助手的激活范围；需要重新激活并选择该应用。")
            if (!status.optBoolean("focusIsolationSupported"))
                throw DeviceControlException("unsupported_focus_isolation", "当前系统不支持经核验的焦点隔离，未切换主屏幕。")
            val oldDisplay = offscreenDisplayId
            if (oldDisplay > 0) { offscreen.release(expectedDisplayId = oldDisplay); authorized() }
            offscreenDisplayId = -1; offscreenPackage = null
            // Always record an accepted create so cancellation can release it in endTask().
            // No launch or mutation is performed inside this short cleanup-critical section.
            val id = withContext(NonCancellable) {
                offscreen.create().getInt("displayId").also { createdId ->
                    require(createdId > 0) { "后台助手未返回独立显示器。" }
                    offscreenDisplayId = createdId; offscreenPackage = target
                }
            }
            authorized()
            val opened = offscreen.launch(target, expectedDisplayId = id, beforeDispatch = { authorized() }); authorized()
            service.invalidateSnapshot()
            val screen = service.readStableScreen(::authorized, expectedPackage = target, displayId = id)
            authorized()
            return@withContext JSONObject().put("ok", true).put("route", "offscreen_virtual_display")
                .put("display_id", id).put("action_accepted", opened.optBoolean("launchAccepted"))
                .put("verified", screen.optString("package_name") == target).put("screen_after", screen)
                .put("after_snapshot_id", screen.getString("snapshot_id")).put("screen_observed", true)
                .put("message", "已在独立后台屏打开目标并读取界面；主屏没有被用作备用路线。") .toString()
        }
        val id = offscreenDisplayId
        if (id <= 0) throw DeviceControlException("no_background_target", "本任务没有有效的独立后台屏。")
        val status = offscreen.status(); authorized()
        if (status.optInt("displayId", -1) != id || status.optString("targetPackage") != target)
            throw DeviceControlException("background_target_changed", "后台显示或目标应用已经变化，请重新打开并读取；未使用主屏。")
        service.targetPackage(name, args, authorized(), expectedPackage = target, displayId = id)
        when (name) {
            "read_screen" -> service.readStableScreen(::authorized, expectedPackage = target, displayId = id)
                .put("route", "offscreen_virtual_display").toString()
            "capture_screen" -> {
                val captured = service.captureScreen(::authorized, expectedPackage = target, displayId = id)
                authorized(); pendingImagePackage = target; pendingImage = captured.dataUrl
                captured.metadata.put("route", "offscreen_virtual_display").toString()
            }
            else -> {
                val description = service.describeAction(name, args, authorized())
                if (policy.confirmSensitive && service.needsActionConfirmation(name, args, authorized()) &&
                    !service.requestTaskApproval(description + "\n\n此敏感动作需要你确认。", "胖嘟 · 核对后台动作"))
                    throw DeviceControlException("user_denied", "你没有允许本次敏感动作。")
                authorized()
                if (name == "go_back") {
                    // Back must never use AccessibilityService.performGlobalAction on display 0.
                    service.targetPackage(name, args, authorized(), expectedPackage = target, displayId = id)
                    val result = offscreen.back(expectedDisplayId = id, beforeDispatch = { authorized() }); authorized(); service.invalidateSnapshot()
                    val after = service.readStableScreen(::authorized, expectedPackage = target, displayId = id)
                    result.put("route", "offscreen_virtual_display").put("screen_after", after)
                        .put("after_snapshot_id", after.getString("snapshot_id")).put("screen_observed", true).toString()
                } else {
                    val result = service.performTaskAction(name, args, ::authorized, displayId = id)
                    authorized()
                    val after = offscreen.status(expectedDisplayId = id); authorized()
                    if (after.optString("primaryTopPackage") != status.optString("primaryTopPackage")) {
                        cancelTask()
                        throw DeviceControlException("primary_changed", "操作期间主屏应用发生变化，已停止并释放独立屏；可能来自应用跳转或手动切换，未继续操作。")
                    }
                    result.put("route", "offscreen_virtual_display").put("primary_unchanged", true).toString()
                }
            }
        }
    }

    private suspend fun diagnosticDetails(existing: JSONObject?, expected: String?): JSONObject {
        val details = existing ?: JSONObject()
        val service = PhoneAccessibilityService.instance
        details.put("accessibility_connected", service != null).put("background_only", backgroundOnly).put("task_active", taskActive)
        if (!details.has("foreground_package") && service != null) {
            val metadata = withContext(Dispatchers.Main.immediate) { runCatching { service.foregroundMetadata() }.getOrNull() }
            metadata?.keys()?.forEach { key -> details.put(key, metadata.get(key)) }
        }
        if (!details.has("expected_package")) details.put("expected_package", expected ?: JSONObject.NULL)
        val policies = configuredPolicies
        for ((packageKey, policyKey) in listOf("foreground_package" to "foreground_policy", "expected_package" to "expected_policy")) {
            val pkg = details.opt(packageKey) as? String
            if (!pkg.isNullOrBlank()) details.put(policyKey, PhoneControlDiagnostics.policyDetails(policies[pkg], pkg))
        }
        return details
    }

    private fun tool(name: String, description: String, properties: Map<String, JSONObject>, required: List<String> = properties.keys.toList()): ToolSpec = ToolSpec(name, description,
        JSONObject().put("type", "object").put("properties", JSONObject(properties)).put("required", JSONArray(required)).put("additionalProperties", false))
    private fun string(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun coordinate() = JSONObject().put("type", "number").put("minimum", 0).put("maximum", 1000)
    private fun nodeProperties() = mapOf("snapshot_id" to string("Exact latest snapshot_id."), "node_id" to string("Exact node_id in that snapshot."))
    private fun globalProperties() = mapOf("snapshot_id" to string("Exact latest snapshot_id."), "package_name" to string("Expected foreground package."))
    private fun visualProperties() = mapOf("snapshot_id" to string("Exact latest capture_screen snapshot_id."), "x" to coordinate(), "y" to coordinate(), "target_description" to string("Describe target and intended action in Chinese; no payments."))
    companion object {
        // Tickets and sessions are process-local. All DeviceTools instances use the same preferences.
        private val phoneRuleLock = Any()
        private var foregroundRevision = 0L
        private var offscreenRevision = 0L
        private val PACKAGE_PATTERN = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
        private val MUTATIONS = setOf("open_app", "click_node", "input_text", "scroll_node", "go_back", "go_home", "click_point", "swipe_screen")
        private val BACKGROUND_TOOLS = setOf("get_volume", "set_volume", "get_flashlight", "set_flashlight")
        private val OFFSCREEN_TOOLS = (MUTATIONS - "go_home" + setOf("read_screen", "capture_screen")).map { "background_$it" }.toSet()
        private val ALL_TOOLS = MUTATIONS + BACKGROUND_TOOLS + OFFSCREEN_TOOLS + setOf("get_device_info", "list_apps", "read_screen", "capture_screen")
        private fun failure(code: String, message: String) = JSONObject().put("ok", false).put("code", code).put("message", message).toString()
    }
}

internal class DeviceControlException(val code: String, message: String, val details: JSONObject? = null) : Exception(message)
