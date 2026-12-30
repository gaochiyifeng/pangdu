/* Adapted from Mika WechatApi/WechatChannel (Apache-2.0), commit 188ffe4205d860775b0e8cf6d1ecec9465fe33e8.
 * Protocol checked against Tencent/openclaw-weixin (MIT), commit 874637a0dbc24050f72d1385add4fc6170a2d726.
 * Changes: org.json, bounded parsing, trusted origins, owner-only replay guard. See licenses/WEIXIN_SOURCES.md. */
package cn.pocket.assistant.integrations.weixin

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.security.SecureRandom

internal data class WeixinAccount(val token: String, val baseUrl: String, val botId: String, val ownerId: String) {
    override fun toString() = "WeixinAccount(credentials=[redacted])"
}
internal data class WeixinQr(val key: String, val content: String) {
    override fun toString() = "WeixinQr([redacted])"
}
internal data class WeixinLoginStatus(val status: String, val account: WeixinAccount? = null, val redirectHost: String? = null)
internal data class WeixinMessage(val id: String, val senderId: String, val text: String, val contextToken: String,
                                 val createdAt: Long, val recipientId: String? = null) {
    override fun toString() = "WeixinMessage(id=$id, content=[redacted])"
}
internal data class WeixinUpdates(val messages: List<WeixinMessage>, val cursor: String, val timeoutMs: Long)
internal class WeixinApiException(val code: Int, message: String) : java.io.IOException(message)

internal object WeixinProtocol {
    const val BASE_URL = "https://ilinkai.weixin.qq.com"
    const val VERSION = "0.0.6"
    const val MAX_TEXT = 12_000
    fun versionCode(version: String): String {
        val p = version.split('.').map { it.toIntOrNull() ?: 0 }
        return (((p.getOrElse(0) { 0 } and 255) shl 16) or ((p.getOrElse(1) { 0 } and 255) shl 8) or (p.getOrElse(2) { 0 } and 255)).toString()
    }
    fun randomUin(): String = Base64.getEncoder().encodeToString((SecureRandom().nextInt().toLong() and 0xffffffffL).toString().toByteArray(Charsets.UTF_8))
    fun baseInfo() = JSONObject().put("channel_version", VERSION).put("bot_agent", "Pangdu/0.006")
    fun trustedBase(value: String, testOrigin: String? = null): String {
        val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("微信服务地址无效。")
        val test = testOrigin?.toHttpUrlOrNull()
        val localTest = test != null && url.scheme == test.scheme && url.host == test.host && url.port == test.port
        require((localTest || (url.isHttps && url.port == 443 && (url.host == "weixin.qq.com" || url.host.endsWith(".weixin.qq.com")))) &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null && url.encodedPath == "/") { "微信返回了未信任的服务地址，未提交任何凭据。" }
        return url.toString().trimEnd('/')
    }
    fun checkError(json: JSONObject) {
        for (key in listOf("ret", "errcode")) {
            if (json.has(key) && !json.isNull(key)) {
                val number = json.get(key) as? Number ?: throw WeixinApiException(-1, "微信返回码格式无效。")
                val code = number.toInt()
                if (number.toDouble() != code.toDouble()) throw WeixinApiException(-1, "微信返回码格式无效。")
                if (code != 0) throw WeixinApiException(code, when (code) {
                    -14 -> "微信会话已失效，请重新扫码绑定；已停止接收。"
                    else -> "微信接口未接受请求（代码 $code），请检查绑定或稍后重试。"
                })
            }
        }
    }
    fun qr(json: JSONObject): WeixinQr {
        checkError(json)
        return WeixinQr(field(json, "qrcode", 4096), field(json, "qrcode_img_content", 8192))
    }
    fun login(json: JSONObject, testOrigin: String? = null): WeixinLoginStatus {
        checkError(json)
        val status = field(json, "status", 80)
        val account = if (status == "confirmed") WeixinAccount(field(json, "bot_token", 4096),
            trustedBase(json.optString("baseurl").ifBlank { BASE_URL }, testOrigin), field(json, "ilink_bot_id", 300), field(json, "ilink_user_id", 300)) else null
        val redirect = if (status == "scaned_but_redirect") field(json, "redirect_host", 253).also { trustedBase("https://$it", testOrigin) } else null
        return WeixinLoginStatus(status, account, redirect)
    }
    fun updates(json: JSONObject): WeixinUpdates {
        checkError(json)
        val list = json.optJSONArray("msgs") ?: JSONArray()
        require(list.length() <= 256) { "微信单批消息过多，已停止处理。" }
        val messages = (0 until list.length()).mapNotNull { i ->
            val msg = list.optJSONObject(i) ?: return@mapNotNull null
            if (msg.opt("message_type")?.toString() != "1" || msg.opt("message_state")?.toString() != "2") return@mapNotNull null
            val id = when (val raw = msg.opt("message_id")) {
                is String -> raw
                is Number -> raw.toString().takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
                else -> return@mapNotNull null
            }
            val sender = msg.opt("from_user_id") as? String ?: return@mapNotNull null
            // Some responses omit to_user_id. An explicit recipient must be the bound bot.
            val recipient = if (msg.has("to_user_id"))
                msg.opt("to_user_id") as? String ?: return@mapNotNull null else null
            if (msg.has("group_id") && msg.opt("group_id") != "") return@mapNotNull null
            val items = msg.optJSONArray("item_list") ?: return@mapNotNull null
            // Never silently strip a file, image or malformed condition out of a command.
            val fragments = (0 until items.length()).map { j ->
                val item = items.optJSONObject(j) ?: return@mapNotNull null
                if (item.opt("type")?.toString() != "1") return@mapNotNull null
                item.optJSONObject("text_item")?.opt("text") as? String ?: return@mapNotNull null
            }
            val context = msg.opt("context_token") as? String ?: return@mapNotNull null
            val at = msg.opt("create_time_ms")?.toString()?.toLongOrNull() ?: return@mapNotNull null
            WeixinMessage(id, sender, fragments.joinToString("\n").trim(), context, at, recipient)
                .takeIf(WeixinGate::wellFormed)
        }
        val cursor = json.optString("get_updates_buf")
        require(cursor.length <= 65536) { "微信消息游标过长。" }
        return WeixinUpdates(messages, cursor, json.optLong("longpolling_timeout_ms", 35000).coerceIn(5000, 60000))
    }
    fun send(account: WeixinAccount, message: WeixinMessage, text: String, clientId: String): JSONObject {
        require(message.senderId == account.ownerId && message.contextToken.isNotBlank()) { "仅可回复已绑定账号的原会话。" }
        require(text.isNotBlank() && text.length <= MAX_TEXT && clientId.length in 1..180)
        return JSONObject().put("base_info", baseInfo()).put("msg", JSONObject()
            .put("from_user_id", "").put("to_user_id", message.senderId).put("client_id", clientId)
            .put("message_type", 2).put("message_state", 2).put("context_token", message.contextToken)
            .put("item_list", JSONArray().put(JSONObject().put("type", 1).put("text_item", JSONObject().put("text", text)))))
    }
    private fun field(json: JSONObject, name: String, max: Int): String = json.getString(name).also {
        require(it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)) { "微信响应缺少有效的 $name。" }
    }
}

internal data class WeixinRecord(val account: WeixinAccount, val cursor: String = "", val allowPhoneControl: Boolean = false,
    val seen: Map<String, Long> = emptyMap())

/** Persist the returned record before dispatch. No message text or context token is retained. */
internal object WeixinGate {
    const val MAX_SEEN = 512
    private fun identity(value: String, max: Int) =
        value.isNotBlank() && value.length <= max && value.trim() == value && value.none(Char::isISOControl)

    fun wellFormed(message: WeixinMessage): Boolean = with(message) {
        identity(id, 180) && identity(senderId, 300) && (recipientId == null || identity(recipientId, 300)) &&
            identity(contextToken, 8192) && createdAt > 0 && text.isNotBlank() && text.length <= WeixinProtocol.MAX_TEXT &&
            text.none { it.isISOControl() && it !in setOf('\n', '\r', '\t') }
    }

    fun accept(record: WeixinRecord, message: WeixinMessage, now: Long): WeixinRecord? {
        if (!wellFormed(message) || (message.recipientId != null && message.recipientId != record.account.botId)) return null
        if (message.senderId != record.account.ownerId || message.createdAt < now - 120_000 || message.createdAt > now + 30_000) return null
        val recent = record.seen.filterValues { it >= now - 600_000 }
        if (message.id in recent) return null
        check(recent.size < MAX_SEEN) { "微信防重记录已满，已停止接收；请稍后重新开启。" }
        return record.copy(seen = recent + (message.id to now))
    }
}
