package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*

@Composable
internal fun CheckConnectionButton(pc: Computer, useKey: Boolean, password: String, consume: () -> Unit) {
    key(pc) {
        var opened by remember { mutableStateOf(false) }
        TextButton({ opened = true }, Modifier.testTag("pc-check-open")) { Text("检查连接") }
        if (opened) CheckDialog(pc, useKey, password, consume) { opened = false }
    }
}

@Composable
private fun CheckDialog(pc: Computer, useKey: Boolean, password: String, consume: () -> Unit, dismiss: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<PcTerminal?>(null) }
    var result by remember { mutableStateOf<ConnectionCheck.Result?>(null) }
    var checkingLogin by remember { mutableStateOf(false) }
    fun close() {
        val current = active
        active = null
        if (current != null) Thread({ current.close() }, "PangduCheckClose").start()
    }
    fun runCheck(login: Boolean) {
        if (active != null || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (login && (result?.mayLogin != true || (!pc.isTunnel && (pc.user.isEmpty() || (!useKey && password.isEmpty()))) ||
                (pc.isTunnel && pc.pairedPhone.isEmpty()))) return
        val client = PcTerminal()
        checkingLogin = login
        active = client
        result = null
        val secret = if (login && !pc.isTunnel && !useKey) password.toByteArray() else null
        if (secret != null) consume()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val next = withContext(Dispatchers.IO) {
                    client.use {
                        if (login) ConnectionCheck.checkLogin(pc, client, secret, useKey)
                        else ConnectionCheck.checkIdentity(pc, client)
                    }
                }
                if (active === client) result = next
            } finally {
                secret?.fill(0)
                if (active === client) active = null
            }
        }
    }
    DisposableEffect(owner, pc) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { close(); dismiss() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); close() }
    }
    LaunchedEffect(pc) { runCheck(false) }
    val current = result
    val canLogin = current?.mayLogin == true && (if (pc.isTunnel) pc.pairedPhone.isNotBlank() else pc.user.isNotBlank())
    val credential = pc.isTunnel || useKey || password.isNotEmpty()
    AlertDialog(onDismissRequest = { close(); dismiss() }, title = { Text("连接检查") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(pc.name, style = MaterialTheme.typography.titleMedium)
                val endpoint = current?.address ?: pc.host
                Text(if (pc.isTunnel) endpoint + " · 免配置加密" else endpoint + " · SSH " + pc.port,
                    style = MaterialTheme.typography.bodySmall)
                if (current == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (checkingLogin) "正在验证连接和配对…" else "正在核对电脑指纹，不会登录…")
                } else {
                    val good = current.complete || current.mayLogin
                    Text(current.title, Modifier.testTag("pc-check-" + current.state.name),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (good) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    Text(current.detail, style = MaterialTheme.typography.bodyMedium)
                    if (canLogin) {
                        Text(if (pc.isTunnel) "免配置加密通道 · 无需密码，可直接验证直连/中继和配对状态。"
                            else if (!credential) "关闭后填写本次登录密码，或选择手机密钥。"
                            else pc.user + (if (useKey) " · 手机密钥" else " · 本次密码") + "。不会创建会话或发送文件。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            if (canLogin && credential) {
                Button({ runCheck(true) }, Modifier.testTag("pc-check-login")) { Text(if (pc.isTunnel) "验证连接" else "验证登录") }
            } else if (current?.state == ConnectionCheck.State.UNREACHABLE) {
                Button({ runCheck(false) }, Modifier.testTag("pc-check-retry")) { Text("重新检查") }
            }
        },
        dismissButton = {
            TextButton({ close(); dismiss() }, Modifier.testTag("pc-check-close")) {
                Text(if (current == null) "取消" else "关闭")
            }
        })
}
