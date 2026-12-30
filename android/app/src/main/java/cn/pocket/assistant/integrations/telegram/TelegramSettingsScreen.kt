package cn.pocket.assistant.integrations.telegram

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** T70-15a “设置 → Telegram 消息”：填 BotFather 给的 token，测试连通后启动长轮询。 */
@Composable
fun TelegramSettingsScreen() {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TelegramStore(context) }
    val scope = rememberCoroutineScope()
    val state by TelegramGateway.state.collectAsState()
    val saved = remember { store.load() }
    var token by remember { mutableStateOf(saved?.token.orEmpty()) }
    var botName by remember { mutableStateOf(saved?.username.orEmpty()) }
    var verifiedToken by remember { mutableStateOf(saved?.token.orEmpty()) }
    var boundChatId by remember { mutableLongStateOf(saved?.chatId ?: 0L) }
    var boundUserId by remember { mutableLongStateOf(saved?.userId ?: 0L) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Telegram 消息", style = MaterialTheme.typography.titleMedium)
        Text(
            "用官方 Bot API 接收消息。未绑定前不会回复任何聊天；请先用自己的 Telegram 私聊机器人，再在此处核对账号并显式绑定。消息通道不开放手机控制，也不会替你点任何按钮。",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text("怎么申请", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        listOf(
            "在 Telegram 里搜索 @BotFather，发送 /newbot，按提示起名。",
            "创建完成后 BotFather 会给一串 token，形如 123456789:AA...。",
            "把 token 粘贴到下面，点“验证并保存”，再点“开始接收”。",
            "用你自己的账号私聊机器人，再回到此页核对并绑定。绑定后请再发一条新消息测试。"
        ).forEachIndexed { index, step ->
            Text("${index + 1}. $step", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        OutlinedTextField(
            value = token,
            onValueChange = { token = it.trim(); message = "" },
            label = { Text("Bot token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth()
        )
        if (botName.isNotBlank()) Text("已连接机器人：@$botName", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = token.isNotBlank() && !busy, onClick = {
                busy = true
                scope.launch {
                    val name = withContext(Dispatchers.IO) { TelegramGateway.probe(token) }
                    busy = false
                    if (name == null) {
                        message = "验证失败：token 不对，或手机连不上 api.telegram.org。"
                    } else {
                        val config = store.saveVerifiedBot(token, name)
                        botName = name
                        verifiedToken = token
                        boundChatId = config.chatId; boundUserId = config.userId
                        TelegramGateway.configSaved(context)
                        message = "验证通过，已加密保存在本机。开始接收后需在手机上显式绑定个人私聊。"
                    }
                }
            }) { Text(if (busy) "验证中…" else "验证并保存", fontSize = 12.sp) }

            if (state.phase == TelegramGateway.Phase.STOPPED) {
                Button(enabled = botName.isNotBlank() || token.isNotBlank(), onClick = {
                    if (TelegramGatewayService.start(context)) message = "正在连接…" else message = "系统不允许启动前台服务，请打开胖嘟后重试。"
                }) { Text("开始接收", fontSize = 12.sp) }
            } else {
                OutlinedButton(onClick = { TelegramGatewayService.stop(context); message = "已停止接收" }) {
                    Text("停止接收", fontSize = 12.sp)
                }
            }

            TextButton(onClick = { store.save(null); token = ""; botName = ""; verifiedToken = ""; boundChatId = 0L; boundUserId = 0L; TelegramGatewayService.stop(context); message = "已删除本机 token" }) {
                Text("删除", fontSize = 12.sp)
            }
        }

        val activeChatId = if (token == verifiedToken) state.boundChatId.takeIf { it > 0 } ?: boundChatId else 0L
        val activeUserId = if (token == verifiedToken) state.boundUserId.takeIf { it > 0 } ?: boundUserId else 0L
        if (activeChatId > 0 && activeUserId > 0 && activeChatId == activeUserId) {
            Text("已绑定个人私聊 · chat/user ID $activeChatId", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            OutlinedButton(onClick = {
                if (TelegramGateway.revokePersonalChat(context)) {
                    boundChatId = 0L; boundUserId = 0L; message = "已撤销个人私聊授权；后续消息不会触发模型或回复。"
                } else message = "授权已撤销或配置已删除。"
            }) { Text("撤销个人聊天授权", fontSize = 12.sp) }
        } else {
            val request = state.pendingBinding
            if (request != null) {
                Text("收到未授权的个人私聊：${request.name} · ID ${request.userId}。这条消息未转给模型，也未回复。", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("确认这是你自己的账号后再绑定；绑定后需重新发送一条消息。", fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = {
                    if (TelegramGateway.bindPendingPersonalChat(context, request.chatId, request.userId)) {
                        boundChatId = request.chatId; boundUserId = request.userId
                        message = "个人私聊已绑定。刚才的消息已丢弃，请重新发送。"
                    } else message = "绑定未完成；请确认机器人仍在接收，或重新发起私聊。"
                }) { Text("绑定这个个人私聊", fontSize = 12.sp) }
            } else {
                Text("尚未绑定个人私聊。开始接收后，用自己的账号私聊机器人，再回来核对并绑定。", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .35f), shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("状态：${state.status}", fontSize = 12.sp)
                if (state.lastChat != null && state.pendingBinding == null) Text("最近已授权消息来自：${state.lastChat}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.phase == TelegramGateway.Phase.ERROR) Text(
                    "连接断了会自动重试。Telegram 在部分网络下需要代理。",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.error
                )
            }
        }
        if (message.isNotBlank()) Text(message, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp))
    }
}
