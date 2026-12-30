package cn.pocket.assistant.integrations.telegram

import org.json.JSONObject
import java.net.URLEncoder

/**
 * T70-15a：Telegram 官方 Bot API 的最小封装。
 * 收消息用 getUpdates 长轮询，发消息用 sendMessage；不使用任何私有接口。
 * 解析部分做成纯函数，便于在没有真实 token 的情况下用样例 JSON 做单元测试。
 */
data class TelegramMessage(
    val updateId: Long,
    val chatId: Long,
    val fromId: Long,
    val fromName: String,
    val text: String,
    val chatType: String = "private"
)

data class TelegramUpdate(val updateId: Long, val message: TelegramMessage?)

object TelegramApi {
    const val BASE = "https://api.telegram.org"

    fun getUpdatesUrl(token: String, offset: Long, timeoutSeconds: Int = 25): String =
        "$BASE/bot$token/getUpdates?timeout=$timeoutSeconds&allowed_updates=%5B%22message%22%5D" +
            if (offset > 0) "&offset=$offset" else ""

    fun sendMessageUrl(token: String): String = "$BASE/bot$token/sendMessage"

    fun sendBody(chatId: Long, text: String): String =
        "chat_id=$chatId&text=" + URLEncoder.encode(text.take(4096), "UTF-8") +
            "&disable_web_page_preview=true"

    /** getMe 返回的机器人用户名，用来给会话命名、也用来确认 token 有效。 */
    fun parseBotUsername(body: String): String? = runCatching {
        val root = JSONObject(body)
        if (!root.optBoolean("ok")) return null
        root.optJSONObject("result")?.optString("username")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun parseUpdateBatch(body: String): List<TelegramUpdate> = runCatching {
        val root = JSONObject(body)
        if (!root.optBoolean("ok")) return emptyList()
        val arr = root.optJSONArray("result") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val update = arr.optJSONObject(i) ?: return@mapNotNull null
            val updateId = update.optLong("update_id", -1L).takeIf { it >= 0 } ?: return@mapNotNull null
            val message = update.optJSONObject("message")
            val chat = message?.optJSONObject("chat")
            val from = message?.optJSONObject("from")
            val text = message?.optString("text", "").orEmpty()
            val parsedMessage = if (chat == null || from == null || text.isBlank()) null else TelegramMessage(
                updateId = updateId,
                chatId = chat.optLong("id"),
                fromId = from.optLong("id"),
                fromName = (from.optString("first_name") + " " + from.optString("last_name")).trim()
                    .ifBlank { from.optString("username", "Telegram 用户") },
                text = text,
                chatType = chat.optString("type", "")
            )
            TelegramUpdate(updateId, parsedMessage)
        }
    }.getOrDefault(emptyList())

    fun parseUpdates(body: String): List<TelegramMessage> = parseUpdateBatch(body).mapNotNull { it.message }

    fun parseSent(body: String): Boolean = runCatching { JSONObject(body).optBoolean("ok") }.getOrDefault(false)

    fun isPersonalChat(message: TelegramMessage): Boolean =
        message.chatType == "private" && message.chatId > 0 && message.fromId > 0 && message.chatId == message.fromId

    fun hasPersonalBinding(chatId: Long, userId: Long): Boolean = chatId > 0 && userId > 0 && chatId == userId

    fun pollingOffset(lastUpdateId: Long): Long = (lastUpdateId + 1).coerceAtLeast(0L)

    fun isNewUpdate(lastUpdateId: Long, updateId: Long): Boolean = updateId >= 0 && updateId > lastUpdateId

    /** A missing/legacy binding is deny-all. Authorization requires both the private chat and sender IDs. */
    fun shouldHandle(message: TelegramMessage, allowedChatId: Long, allowedUserId: Long): Boolean =
        !message.text.startsWith("/") && isPersonalChat(message) &&
            hasPersonalBinding(allowedChatId, allowedUserId) &&
            message.chatId == allowedChatId && message.fromId == allowedUserId
}
