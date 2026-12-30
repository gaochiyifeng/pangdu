package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

/**
 * Zero-click auto-pairing for Pangdu's zero-config E2EE tunnel QR codes!
 * Scanning a desktop QR immediately connects, verifies host ECDSA identity, and pairs with ZERO checkboxes or PC clicks.
 * Legacy OpenSSH QR codes retain their optional password / key controls cleanly.
 */
@Composable
internal fun PairPhonePanel(invite: PcInvite, exit: () -> Unit, accepted: (Computer, String) -> Unit) {
    val pc = invite.computer
    val isTunnel = pc.isTunnel
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    var password by remember(invite) { mutableStateOf("") }
    var hasKey by remember(invite) { mutableStateOf(false) }
    var useKey by remember(invite) { mutableStateOf(false) }
    var checked by remember(invite) { mutableStateOf(isTunnel) }
    var client by remember(invite) { mutableStateOf<PcTerminal?>(null) }
    var requestLogin by remember(invite) { mutableStateOf(false) }
    var keyPrint by remember(invite) { mutableStateOf("") }
    var phoneId by remember(invite) { mutableStateOf("") }
    var message by remember(invite) { mutableStateOf(if (isTunnel) "正在自动加密配对 ${pc.name}…" else "") }
    var expired by remember(invite) { mutableStateOf(false) }
    var autoTriggered by remember(invite) { mutableStateOf(false) }

    fun runPairing() {
        if (client != null || expired) return
        val session = PcTerminal()
        client = session
        message = "正在建立加密通道并自动绑定 ${pc.name}…"
        keyPrint = ""
        phoneId = ""
        val keyLogin = !isTunnel && useKey
        val offerKey = !isTunnel && requestLogin && !keyLogin
        val secret = if (isTunnel || keyLogin) null else password.toByteArray()
        password = ""
        scope.launch {
            try {
                val proof = withContext(Dispatchers.IO) {
                    if (pc.pairedPhone.isNotEmpty()) PairingKey.forEnrollment(pc)
                    PhoneLoginChoice.connect(
                        session, context, pc, secret,
                        if (keyLogin) PhoneKey.get(pc.id) else null,
                        inviteCode = if (isTunnel) invite.code else ""
                    )
                    PairingKey.forEnrollment(pc)
                }
                val blob = if (offerKey) withContext(Dispatchers.IO) { PhoneKey.get(pc.id, true).publicKeyBlob } else null
                phoneId = proof.id
                if (blob != null) keyPrint = Computer.fingerprint(blob)
                message = if (isTunnel) "正在完成免点击自动配对…" else "请在电脑上核对手机编号并批准。"
                withContext(Dispatchers.IO) {
                    if (blob == null) PairingKey.exchange(session, pc, proof, invite.code)
                    else PairingKey.requestLogin(session, pc, proof, invite.code, blob)
                }
                accepted(pc.copy(pairedPhone = proof.id), keyPrint)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                message = when {
                    e is PairingRejected -> if (offerKey && e.reason == PairingRejected.Reason.INVITE_DENIED)
                        e.hint + "若电脑助手版本较旧，请先更新或取消同时申请密钥。" else e.hint
                    e is IdentityReview -> "电脑指纹与配对码不一致，已停止配对。"
                    keyLogin && e.message.orEmpty().contains("Auth fail", true) -> {
                        useKey = false
                        "电脑未接受 SSH 密钥。请输入 Windows 账号密码后重试。"
                    }
                    session.connected -> "已建立连接，未能确认配对结果，请重试。"
                    else -> pcError(e)
                }
                if (session.connected || phoneId.isNotEmpty() || e is IdentityReview || e is PairingKey.PhoneIdentityMissing) {
                    expired = true
                }
            } finally {
                secret?.fill(0)
                withContext(NonCancellable + Dispatchers.IO) { session.close() }
                client = null
            }
        }
    }

    LaunchedEffect(invite) {
        if (!isTunnel) {
            val state = withContext(Dispatchers.IO) { PhoneLoginChoice.inspect(context, pc) }
            hasKey = state.first
            if (password.isBlank() && client == null) useKey = state.second
        } else if (!autoTriggered) {
            autoTriggered = true
            runPairing()
        }
        delay(300_000)
        expired = true
        password = ""
    }

    DisposableEffect(invite) {
        onDispose {
            val session = client
            if (session != null) Thread({ session.close() }, "PangduPairClose").start()
        }
    }

    val busy = client != null
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("连接 ${pc.name}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(
            if (isTunnel) "${pc.host}:${pc.port} · 免配置加密" + (if (pc.relay.isNotBlank()) " · 含跨网中继" else "")
            else "${pc.user} · ${pc.host} · SSH ${pc.port}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (isTunnel) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.4.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(message.ifBlank { "准备就绪" }, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        if (phoneId.isNotEmpty()) {
                            Text("手机编号 ${phoneId.take(12)}", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (!busy && expired) {
                Text("配对码已失效，请在电脑刷新二维码后再扫，或直接用「设备码 + 密码」免同意连接。", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
            if (!busy && !expired) {
                Button(onClick = { runPairing() }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text("重新尝试配对")
                }
            }
        } else {
            SelectionContainer { Text(pc.fingerprint, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp) }
            FilterChip(checked, { checked = !checked }, { Text("电脑指纹一致") }, enabled = !busy)
            if (hasKey) FilterChip(useKey, { useKey = !useKey; password = "" }, { Text("使用已有 SSH 密钥") }, enabled = !busy)
            if (!useKey) {
                OutlinedTextField(
                    password, { password = it }, Modifier.fillMaxWidth(),
                    label = { Text("Windows 登录密码 · 仅本次使用") }, singleLine = true, enabled = !busy && !expired,
                    visualTransformation = PasswordVisualTransformation()
                )
                FilterChip(requestLogin, { requestLogin = !requestLogin }, { Text("同时申请下次用手机密钥登录") }, enabled = !busy && !expired)
            }
            if (keyPrint.isNotBlank()) SelectionContainer { Text("手机公钥指纹  $keyPrint", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            if (phoneId.isNotEmpty()) Text("手机编号  ${phoneId.take(12)}", style = MaterialTheme.typography.titleMedium)
            if (message.isNotBlank()) Text(message)
            Button(
                onClick = { runPairing() },
                modifier = Modifier.fillMaxWidth(),
                enabled = checked && !busy && !expired && (useKey || password.isNotEmpty())
            ) {
                Text(if (busy) "正在配对…" else "请求配对")
            }
        }
        TextButton(onClick = exit) { Text(if (expired) "返回扫码" else "取消") }
    }
}
