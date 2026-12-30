package cn.pocket.assistant

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import cn.pocket.assistant.device.AppDecision
import cn.pocket.assistant.device.DeviceSafety
import cn.pocket.assistant.device.PhoneControlAvailability
import cn.pocket.assistant.mika.PangduPhoneController
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Reading this page never grants permission, starts a test, or changes the execution backend. */
@Composable
internal fun AdvancedSettingsScreen(
    vm: AssistantViewModel,
    open: (String) -> Unit,
    onHelp: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(context) { PangduPhoneController.get(context) }
    val phone by controller.state.collectAsState()
    fun snapshot(): AdvancedSettingsSnapshot {
        val availability = PhoneControlAvailability.read(context)
        return AdvancedSettingsSnapshot(
            timeLimitMinutes = vm.preferences.taskTimeLimitMinutes,
            accessibilityReady = availability.ready,
            controllableApps = vm.device.configuredPolicies.count { (pkg, policy) ->
                policy.decision != AppDecision.DENY && policy.read && policy.act && !DeviceSafety.isFinancialPackage(pkg)
            },
            offscreenAllowed = vm.device.allowOffscreenControl,
            backgroundOnly = vm.device.backgroundOnly
        )
    }
    var current by remember(vm) { mutableStateOf(snapshot()) }
    // App permissions and task limits are preferences. Re-read after returning from system settings
    // and while this page is visible, without reading any app window or running a phone command.
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                current = snapshot()
                delay(1_000)
            }
        }
    }
    AdvancedSettingsContent(
        current.copy(helperConnected = phone.helperConnected,
            accessibilityReady = current.accessibilityReady && phone.accessibilityConnected,
            runningTasks = vm.runningTaskCount, controlBusy = vm.phoneControlBusy),
        open, onHelp
    )
}

internal data class AdvancedSettingsSnapshot(
    val timeLimitMinutes: Int = 0,
    val runningTasks: Int = 0,
    val controlBusy: Boolean = false,
    val helperConnected: Boolean = false,
    val accessibilityReady: Boolean = false,
    val controllableApps: Int = 0,
    val offscreenAllowed: Boolean = false,
    val backgroundOnly: Boolean = false
)

@Composable
internal fun AdvancedSettingsContent(
    state: AdvancedSettingsSnapshot,
    open: (String) -> Unit,
    onHelp: () -> Unit,
    modifier: Modifier = Modifier
) {
    val backgroundReady = state.helperConnected && state.accessibilityReady && state.offscreenAllowed
    val testStatus = when {
        state.controlBusy -> "有手机任务运行中 · 结束后验证"
        state.controllableApps == 0 -> "还没有允许操作的应用"
        !state.accessibilityReady -> "无障碍尚未就绪"
        state.backgroundOnly && !backgroundReady -> "仅后台模式 · 控制通道待配置"
        backgroundReady -> "已允许 ${state.controllableApps} 个应用 · 可开始后台验证"
        else -> "已允许 ${state.controllableApps} 个应用 · 可测前台"
    }
    val testNext = when {
        state.controlBusy -> "查看运行任务" to "task_center"
        state.controllableApps == 0 -> "先授权应用" to "permissions"
        !state.accessibilityReady -> "先开启无障碍" to "permissions"
        state.backgroundOnly && !state.helperConnected -> "先连接后台助手" to "background"
        state.backgroundOnly && !state.offscreenAllowed -> "先允许后台屏" to "permissions"
        else -> "开始验证" to "control_demo"
    }
    val connectionStatus = when {
        !state.helperConnected -> "后台助手未连接"
        !state.accessibilityReady -> "助手已连接 · 无障碍待配置"
        !state.offscreenAllowed -> "通道已连接 · 后台屏未允许"
        else -> "通道已连接 · 应用能力需验证"
    }
    val connectionNext = when {
        !state.helperConnected -> "去配对连接" to "background"
        !state.accessibilityReady -> "去开启无障碍" to "permissions"
        !state.offscreenAllowed -> "去允许后台屏" to "permissions"
        state.controllableApps == 0 -> "先授权应用" to "permissions"
        else -> "验证后台操作" to "control_demo"
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("按需设置，先验证再使用", Modifier.weight(1f), fontSize = 13.sp)
            TextButton(onClick = onHelp, modifier = Modifier.testTag("advanced-help")) { Text("设置指引", fontSize = 12.sp) }
        }
        AdvancedSettingsEntry(
            Icons.Outlined.Schedule, "任务执行规则", "设置最长执行时间，运行中可随时停止。",
            (if (state.timeLimitMinutes == 0) "不限时，由你停止" else "最长 ${state.timeLimitMinutes} 分钟") +
                " · ${state.runningTasks} 个任务运行中",
            "调整时长", "tasks", { open("tasks") }, { open("tasks") }
        )
        AdvancedSettingsEntry(
            Icons.Outlined.FactCheck, "手机控制验证", "实际打开应用并读回结果，不调用模型。",
            testStatus, testNext.first, "control_demo", { open("control_demo") }, { open(testNext.second) }
        )
        AdvancedSettingsEntry(
            Icons.Outlined.Wifi, "后台执行与配对", "连接后台助手，也可在这里配置文件与终端。",
            connectionStatus, connectionNext.first, "background", { open("background") }, { open(connectionNext.second) }
        )
        Text("通道连接成功后，仍需逐个验证目标应用。后台不兼容时会说明原因。",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AdvancedSettingsEntry(
    icon: ImageVector, title: String, description: String, status: String,
    nextLabel: String, tag: String, onOpen: () -> Unit, onNext: () -> Unit
) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("advanced-$tag")) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "打开$title", onClick = onOpen).padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, fontSize = 14.sp)
                    Text(description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(17.dp))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(status, Modifier.weight(1f), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onNext, modifier = Modifier.testTag("advanced-$tag-next"),
                    contentPadding = PaddingValues(horizontal = 5.dp, vertical = 2.dp)) {
                    Text(nextLabel, fontSize = 12.sp)
                }
            }
        }
    }
}
