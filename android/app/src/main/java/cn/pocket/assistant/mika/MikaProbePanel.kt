package cn.pocket.assistant.mika

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.AssistantViewModel
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.device.PhoneAccessibilityService
import cn.pocket.assistant.mika.core.MikaControlRuntime
import com.wangzan101.mika.core.access.AppAccessDenied
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Runs the production phone chain without asking a model or changing any saved permission. */
@Composable
fun MikaProbePanel(vm: AssistantViewModel, packageName: String) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val controller = remember(context) { PangduPhoneController.get(context) }
    val active = remember(packageName) { AtomicBoolean(false) }
    var running by remember(packageName) { mutableStateOf(false) }
    var summary by remember(packageName) { mutableStateOf("") }
    var raw by remember(packageName) { mutableStateOf("") }
    var expanded by remember(packageName) { mutableStateOf(false) }
    var job by remember(packageName) { mutableStateOf<Job?>(null) }
    var runtime by remember(packageName) { mutableStateOf<PangduPhoneRuntime?>(null) }
    var session by remember(packageName) { mutableStateOf<PangduPhoneSession?>(null) }
    var authorization by remember(packageName) { mutableStateOf<PangduPhoneAuthorization?>(null) }

    fun stop() {
        active.set(false)
        authorization?.close()
        runtime?.cancel()
        session?.close()
        job?.cancel()
    }
    DisposableEffect(packageName) { onDispose { stop() } }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("独立后台屏验证", style = MaterialTheme.typography.titleSmall)
        Text("实际打开所选应用并读回界面；不调用模型，不切换为主屏操作。", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (running) return@Button
                active.set(true)
                running = true
                summary = "正在检查后台助手与应用权限…"
                raw = ""; expanded = false
                val target = packageName
                job = scope.launch {
                    val records = JSONArray()
                    var ownedSession: PangduPhoneSession? = null
                    var ownedRuntime: PangduPhoneRuntime? = null
                    var ownedAuthorization: PangduPhoneAuthorization? = null
                    try {
                        check(target.isNotBlank()) { "请先选择应用。" }
                        check(vm.device.allowOffscreenControl) { "请先在权限设置中启用独立后台屏。" }
                        check(controller.state.value.ready) { "后台助手未就绪，请先完成无线调试配对并开启无障碍。" }
                        val installed = withContext(Dispatchers.IO) { vm.device.listLaunchableApps().map { it.packageName }.toSet() }
                        val taskId = "mika-probe-${UUID.randomUUID()}"
                        val auth = PangduPhoneAuthorization(
                            goal = "在独立后台屏打开 $target 并读取界面，禁止主屏操作。",
                            policyFor = vm.device::policyFor,
                            installedPackages = { installed },
                            request = { request ->
                                currentCoroutineContext().ensureActive()
                                if (request.kind == PangduPhoneAuthorization.Kind.FOREGROUND) false
                                else withContext(Dispatchers.Main.immediate) {
                                    PhoneAccessibilityService.instance?.requestTaskApproval(request.message, request.title, owner = taskId) == true
                                }
                            },
                            taskActive = { active.get() && vm.device.allowOffscreenControl },
                            ownPackage = context.packageName,
                        )
                        authorization = auth; ownedAuthorization = auth
                        val backgroundOnlyGate = PhoneActionGate { operation, pkg, arguments ->
                            if (operation == PhoneOperation.FOREGROUND)
                                throw AppAccessDenied("app_access_foreground_probe_denied", pkg)
                            auth.gate.check(operation, pkg, arguments)
                        }
                        // No dispatcher switch between resource creation and assigning ownership.
                        val openedSession = controller.openSession(taskId, auth.appAccess, backgroundOnlyGate)
                        ownedSession = openedSession; session = openedSession
                        val engine = PangduPhoneRuntime(taskId, taskId, "后台打开并验证 $target", context.packageName,
                            auth.wrap(openedSession.screen), visionEnabled = false, callbacks = object : MikaControlRuntime.Callbacks {
                                override suspend fun checkpoint() {
                                    currentCoroutineContext().ensureActive()
                                    if (!active.get()) throw CancellationException("验证已停止")
                                    check(vm.device.allowOffscreenControl) { "后台屏权限已关闭，验证停止。" }
                                }
                            })
                        ownedRuntime = engine; runtime = engine
                        suspend fun call(name: String, args: JSONObject, step: Int): JSONObject {
                            val call = ToolCall("probe-$step", name, args.toString())
                            auth.prepare(call)
                            val result = engine.execute(call, step)
                            val json = JSONObject(result.json)
                            records.put(JSONObject().put("tool", name).put("result", json))
                            raw = records.toString(2)
                            if (result.outcome != null || result.stopped) error("执行器要求停止或用户接管，未继续操作。")
                            if (json.optString("error") == "app_access_foreground_probe_denied")
                                error("此应用需要主屏处理；后台验证已停止，没有在主屏继续操作。")
                            auth.pendingRequest?.let { pending ->
                                if (pending.kind == PangduPhoneAuthorization.Kind.FOREGROUND) error("此步骤需要主屏，后台验证已停止。")
                                val allowed = auth.resolvePending()
                                error(if (allowed) "已取得本次许可；原操作可能已部分执行，请重新验证。" else "未获得本次应用许可。")
                            }
                            if (!json.optBoolean("ok", false)) error(auth.lastDenial?.message
                                ?: json.optString("message").ifBlank { json.optString("error", "系统未确认操作。") })
                            return json
                        }
                        summary = "正在后台打开所选应用…"
                        val launched = call("phone_launch_app", JSONObject().put("package", target).put("cold", false), 1)
                        if (launched.optJSONObject("opened")?.optBoolean("onUserScreen") == true)
                            error("系统把目标页面放到了主屏；未在主屏继续操作，后台验证未通过。")
                        summary = "已发出打开请求，正在读回目标界面…"
                        val observed = call("phone_observe", JSONObject(), 2)
                        summary = MikaProbeReadback.from(target, observed).summary
                    } catch (e: CancellationException) {
                        summary = "验证已停止；此前发出的打开请求可能已生效。"
                    } catch (e: PangduPhoneAuthorization.AuthorizationException) {
                        records.put(JSONObject().put("authorization", JSONObject(e.denial.json())))
                        raw = records.toString(2)
                        summary = "未完成：${e.denial.message}"
                    } catch (e: Exception) {
                        summary = "未完成：${e.message ?: "后台执行器未返回可核验结果。"}"
                    } finally {
                        active.set(false)
                        ownedAuthorization?.close()
                        ownedRuntime?.close()
                        try {
                            withContext(NonCancellable) { ownedSession?.closeAndJoin() }
                        } catch (e: Exception) {
                            summary += "\n任务屏释放尚未确认：${e.message ?: "请检查后台助手状态。"}"
                        } finally {
                            authorization = null; runtime = null; session = null; job = null; running = false
                        }
                    }
                }
            }, enabled = !running && !vm.phoneControlBusy && !vm.device.manualTestActive && packageName.isNotBlank(),
                modifier = Modifier.testTag("mika-probe-start")) { Text("Mika 后台打开并验证") }
            if (running) OutlinedButton(onClick = { summary = "正在停止并释放任务屏…"; stop() },
                modifier = Modifier.testTag("mika-probe-stop")) { Text("停止") }
        }
        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (summary.isNotBlank()) SelectionContainer { Text(summary, style = MaterialTheme.typography.bodySmall) }
        if (raw.isNotBlank()) {
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起原始结果" else "展开原始结果") }
            if (expanded) SelectionContainer {
                Text(raw, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()))
            }
        }
    }
}
