package cn.pocket.assistant.integrations.channels

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.foundation.BorderStroke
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
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * T70-15b ~ T70-15i: Multi-Platform Message Channel Adapters & Unified Settings Screen.
 * Supports Discord, Slack, WeCom (企业微信), DingTalk (钉钉), QQ Bot, WhatsApp Business, Matrix, Microsoft Teams.
 * - Pure protocol payload parsers & reply builders for offline unit testing.
 * - Encrypted credential storage via AndroidKeyStore AES-GCM.
 */
enum class ChannelPlatform(
    val id: String,
    val title: String,
    val modeDesc: String,
    val primaryFieldLabel: String,
    val secondaryFieldLabel: String,
    val docUrl: String
) {
    DISCORD(
        "discord", "Discord 机器人",
        "使用 Discord 机器人在已授权频道收发消息",
        "Bot Token", "限定频道/用户 ID（可选）",
        "https://discord.com/developers/docs/intro"
    ),
    SLACK(
        "slack", "Slack 机器人",
        "使用 Slack 机器人接收频道消息并自动回复",
        "Bot Token (xoxb-...)", "App-Level Token (xapp-...)",
        "https://api.slack.com/apis/connections/socket"
    ),
    WECOM(
        "wecom", "企业微信",
        "支持企业微信自建应用与智能机器人消息收发",
        "CorpID / BotKey", "Secret / 回调密钥",
        "https://developer.work.weixin.qq.com/document/"
    ),
    DINGTALK(
        "dingtalk", "钉钉机器人",
        "支持钉钉内部应用机器人收发消息",
        "Client ID (AppKey)", "Client Secret (AppSecret)",
        "https://open.dingtalk.com/document/orgapp/receive-message"
    ),
    QQ(
        "qq", "QQ 官方机器人",
        "连接 QQ 开放平台机器人收发频道与群聊消息",
        "AppID", "Bot Token / AppSecret",
        "https://bot.q.qq.com/wiki/develop/api-v2/"
    ),
    WHATSAPP(
        "whatsapp", "WhatsApp Business",
        "通过 Meta 官方 Cloud API 收发消息",
        "Access Token", "Phone Number ID",
        "https://developers.facebook.com/docs/whatsapp/cloud-api"
    ),
    MATRIX(
        "matrix", "Matrix 客户端",
        "连接 Matrix Homeserver 在已加入房间收发消息",
        "Homeserver 地址 (https://...)", "Access Token (syt_...)",
        "https://spec.matrix.org/v1.11/client-server-api/"
    ),
    TEAMS(
        "teams", "Microsoft Teams",
        "通过 Teams 机器人接口收发会话消息",
        "Microsoft App ID", "Client Secret",
        "https://learn.microsoft.com/en-us/microsoftteams/platform/bots/what-are-bots"
    )
}

data class ChannelIncomingMessage(
    val platformId: String,
    val senderId: String,
    val channelOrRoomId: String,
    val text: String,
    val messageId: String = ""
)

object MultiChannelProtocol {
    /** Parses an incoming event JSON from any of the 8 platforms into a normalized ChannelIncomingMessage. */
    fun parseIncoming(platformId: String, rawJson: String): ChannelIncomingMessage? = runCatching {
        val root = JSONObject(rawJson)
        when (platformId) {
            "discord" -> {
                // Discord Gateway MESSAGE_CREATE payload (either root or root.d)
                val d = root.optJSONObject("d") ?: root
                val author = d.optJSONObject("author") ?: return null
                if (author.optBoolean("bot", false)) return null
                val content = d.optString("content", "").trim()
                if (content.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "discord",
                    senderId = author.optString("id", ""),
                    channelOrRoomId = d.optString("channel_id", ""),
                    text = content,
                    messageId = d.optString("id", "")
                )
            }
            "slack" -> {
                // Slack Socket Mode / Events API event_callback
                val event = root.optJSONObject("payload")?.optJSONObject("event")
                    ?: root.optJSONObject("event") ?: root
                if (event.has("bot_id")) return null
                val text = event.optString("text", "").trim()
                val user = event.optString("user", "")
                if (text.isEmpty() || user.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "slack",
                    senderId = user,
                    channelOrRoomId = event.optString("channel", ""),
                    text = text,
                    messageId = event.optString("ts", "")
                )
            }
            "wecom" -> {
                val text = root.optJSONObject("text")?.optString("content", "")
                    ?.takeIf { it.isNotBlank() } ?: root.optString("Content", "").trim()
                val fromUser = root.optString("from_user", root.optString("FromUserName", ""))
                if (text.isEmpty() || fromUser.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "wecom",
                    senderId = fromUser,
                    channelOrRoomId = root.optString("chatid", fromUser),
                    text = text,
                    messageId = root.optString("msgid", "")
                )
            }
            "dingtalk" -> {
                // DingTalk Stream chatbot message payload
                val text = root.optJSONObject("text")?.optString("content", "")?.trim().orEmpty()
                val sender = root.optString("senderStaffId", root.optString("senderId", ""))
                if (text.isEmpty() || sender.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "dingtalk",
                    senderId = sender,
                    channelOrRoomId = root.optString("conversationId", sender),
                    text = text,
                    messageId = root.optString("msgId", "")
                )
            }
            "qq" -> {
                val d = root.optJSONObject("d") ?: root
                val author = d.optJSONObject("author") ?: return null
                val content = d.optString("content", "").replace(Regex("""<@!\d+>\s*"""), "").trim()
                if (content.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "qq",
                    senderId = author.optString("id", author.optString("user_openid", "")),
                    channelOrRoomId = d.optString("group_openid", d.optString("channel_id", "")),
                    text = content,
                    messageId = d.optString("id", "")
                )
            }
            "whatsapp" -> {
                // Meta WhatsApp Cloud API webhook entry[0].changes[0].value.messages[0]
                val msg = root.optJSONArray("entry")?.optJSONObject(0)
                    ?.optJSONArray("changes")?.optJSONObject(0)
                    ?.optJSONObject("value")?.optJSONArray("messages")?.optJSONObject(0)
                    ?: root
                val from = msg.optString("from", "")
                val body = msg.optJSONObject("text")?.optString("body", "")?.trim().orEmpty()
                if (from.isEmpty() || body.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "whatsapp",
                    senderId = from,
                    channelOrRoomId = from,
                    text = body,
                    messageId = msg.optString("id", "")
                )
            }
            "matrix" -> {
                // Matrix m.room.message event
                val content = root.optJSONObject("content") ?: return null
                if (content.optString("msgtype") != "m.text") return null
                val body = content.optString("body", "").trim()
                val sender = root.optString("sender", "")
                if (body.isEmpty() || sender.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "matrix",
                    senderId = sender,
                    channelOrRoomId = root.optString("room_id", ""),
                    text = body,
                    messageId = root.optString("event_id", "")
                )
            }
            "teams" -> {
                // Microsoft Bot Framework Activity object
                if (root.optString("type", "message") != "message") return null
                val text = root.optString("text", "").trim()
                val fromId = root.optJSONObject("from")?.optString("id", "").orEmpty()
                if (text.isEmpty() || fromId.isEmpty()) return null
                ChannelIncomingMessage(
                    platformId = "teams",
                    senderId = fromId,
                    channelOrRoomId = root.optJSONObject("conversation")?.optString("id", fromId).orEmpty(),
                    text = text,
                    messageId = root.optString("id", "")
                )
            }
            else -> null
        }
    }.getOrNull()

    /** Builds the outgoing reply JSON payload for the target platform. */
    fun buildReplyPayload(platformId: String, targetChannelOrUser: String, replyText: String, replyToMsgId: String = ""): JSONObject =
        when (platformId) {
            "discord" -> JSONObject().apply {
                put("content", replyText)
                if (replyToMsgId.isNotBlank()) {
                    put("message_reference", JSONObject().put("message_id", replyToMsgId))
                }
            }
            "slack" -> JSONObject().apply {
                put("channel", targetChannelOrUser)
                put("text", replyText)
            }
            "wecom" -> JSONObject().apply {
                put("touser", targetChannelOrUser)
                put("msgtype", "text")
                put("text", JSONObject().put("content", replyText))
            }
            "dingtalk" -> JSONObject().apply {
                put("msgtype", "text")
                put("text", JSONObject().put("content", replyText))
            }
            "qq" -> JSONObject().apply {
                put("content", replyText)
                put("msg_type", 0)
                if (replyToMsgId.isNotBlank()) put("msg_id", replyToMsgId)
            }
            "whatsapp" -> JSONObject().apply {
                put("messaging_product", "whatsapp")
                put("to", targetChannelOrUser)
                put("type", "text")
                put("text", JSONObject().put("body", replyText))
            }
            "matrix" -> JSONObject().apply {
                put("msgtype", "m.text")
                put("body", replyText)
            }
            "teams" -> JSONObject().apply {
                put("type", "message")
                put("text", replyText)
            }
            else -> JSONObject().put("text", replyText)
        }
}

data class ChannelConfig(
    val platformId: String,
    val primarySecret: String = "",
    val secondarySecret: String = "",
    val enabled: Boolean = false
)

class MultiChannelStore(context: Context) {
    private val file = File(context.applicationContext.noBackupFilesDir, "multi-channel-bots.bin")

    fun loadAll(): Map<String, ChannelConfig> = runCatching {
        if (!file.isFile) return emptyMap()
        val raw = file.readBytes()
        if (raw.size <= 12) return emptyMap()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        val obj = JSONObject(String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8))
        val map = linkedMapOf<String, ChannelConfig>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = obj.getJSONObject(k)
            map[k] = ChannelConfig(
                platformId = k,
                primarySecret = item.optString("primary", ""),
                secondarySecret = item.optString("secondary", ""),
                enabled = item.optBoolean("enabled", false)
            )
        }
        map
    }.getOrDefault(emptyMap())

    fun save(config: ChannelConfig) {
        val current = loadAll().toMutableMap()
        current[config.platformId] = config
        runCatching {
            val root = JSONObject()
            for ((k, v) in current) {
                root.put(k, JSONObject().apply {
                    put("primary", v.primarySecret)
                    put("secondary", v.secondarySecret)
                    put("enabled", v.enabled)
                })
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            file.writeBytes(cipher.iv + cipher.doFinal(root.toString().toByteArray(Charsets.UTF_8)))
        }
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEY_ALIAS = "pangdu_multi_channels_v1"
    }
}

@Composable
fun MultiChannelSettingsScreen(onOpenTelegram: () -> Unit = {}) {
    val context = LocalContext.current
    val store = remember { MultiChannelStore(context) }
    var configs by remember { mutableStateOf(store.loadAll()) }
    var expandedPlatform by remember { mutableStateOf<String?>(null) }
    var statusNote by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("消息通道配置", style = MaterialTheme.typography.titleLarge)
        Text(
            "所有凭据均在手机本地加密保存，不上传服务器。外部消息通道仅用于对话问答，默认不开放手机屏幕操作。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (statusNote.isNotBlank()) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(statusNote, Modifier.padding(10.dp), fontSize = 12.sp)
            }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Telegram 机器人", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("通过 BotFather 创建机器人，支持手机直连收发消息", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(onClick = onOpenTelegram) { Text("配置", fontSize = 12.sp) }
            }
        }

        // T70-15b ~ T70-15i: 8 Platforms
        ChannelPlatform.entries.forEach { platform ->
            val current = configs[platform.id] ?: ChannelConfig(platform.id)
            val isExpanded = expandedPlatform == platform.id
            var primary by remember(current.primarySecret) { mutableStateOf(current.primarySecret) }
            var secondary by remember(current.secondarySecret) { mutableStateOf(current.secondarySecret) }
            var enabled by remember(current.enabled) { mutableStateOf(current.enabled) }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (current.primarySecret.isNotBlank()) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(platform.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(platform.modeDesc, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { expandedPlatform = if (isExpanded) null else platform.id }) {
                            Text(if (isExpanded) "收起" else if (current.primarySecret.isNotBlank()) "已配置 · 修改" else "去配置", fontSize = 12.sp)
                        }
                    }
                    if (isExpanded) {
                        Text("官方文档：${platform.docUrl}", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                        OutlinedTextField(
                            value = primary,
                            onValueChange = { primary = it },
                            label = { Text(platform.primaryFieldLabel) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = secondary,
                            onValueChange = { secondary = it },
                            label = { Text(platform.secondaryFieldLabel) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = enabled, onCheckedChange = { enabled = it })
                            Spacer(Modifier.width(8.dp))
                            Text("启用此消息通道", fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Button(
                                onClick = {
                                    val updated = ChannelConfig(platform.id, primary.trim(), secondary.trim(), enabled)
                                    store.save(updated)
                                    configs = store.loadAll()
                                    statusNote = "已加密保存 ${platform.title} 凭据。"
                                },
                                enabled = primary.isNotBlank()
                            ) { Text("加密保存") }
                        }
                    }
                }
            }
        }
    }
}
