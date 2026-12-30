package cn.pocket.assistant.cards

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Structured result card returned by the model through the local `show_card` tool (T09-01). */

enum class CardType(val id: String) {
    COMPARE("compare"), COUPONS("coupons"), PARCELS("parcels"),
    LEDGER("ledger"), ROUTE("route"), LIST("list");

    companion object {
        fun fromId(id: String): CardType? = entries.firstOrNull { it.id == id }
    }
}

/** Only these five button kinds are allowed. Anything else is a parse error. */
enum class ActionKind(val id: String) {
    OPEN_URI("open_uri"), AGENT("agent"), REPLY("reply"), REMIND("remind"), MARK("mark");

    companion object {
        fun fromId(id: String): ActionKind? = entries.firstOrNull { it.id == id }
    }
}

data class CardAction(val label: String, val kind: ActionKind, val value: String)

data class CardRow(
    val cells: List<String>,
    val highlight: Boolean = false,
    val actions: List<CardAction> = emptyList()
)

data class CardItem(
    val title: String,
    val subtitle: String = "",
    val badge: String = "",
    val actions: List<CardAction> = emptyList()
)

data class Card(
    val type: CardType,
    val title: String,
    val subtitle: String = "",
    val columns: List<String> = emptyList(),
    val rows: List<CardRow> = emptyList(),
    val items: List<CardItem> = emptyList(),
    val actions: List<CardAction> = emptyList(),
    val footnote: String = ""
)

class CardParseException(message: String) : Exception(message)

object CardParser {

    /**
     * URI schemes a card is allowed to open. Model output and scraped page content are untrusted,
     * so an open_uri button pointing at any other scheme rejects the whole card.
     */
    val ALLOWED_URI_SCHEMES = setOf(
        "https",
        "imeituan", "meituanwaimai", "eleme", "taobao",
        "openapp.jdmobile", "pinduoduo", "amapuri", "androidamap"
    )

    fun isAllowedUri(value: String): Boolean {
        val scheme = runCatching { URI(value.trim()).scheme?.lowercase() }.getOrNull() ?: return false
        if (scheme !in ALLOWED_URI_SCHEMES) return false
        // https links must carry an explicit host; opaque "https:anything" is not a real link.
        if (scheme == "https") {
            val host = runCatching { URI(value.trim()).host }.getOrNull()
            if (host.isNullOrBlank()) return false
        }
        return true
    }

    fun parse(json: String): Card {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw CardParseException("卡片不是合法 JSON：${e.message}")
        }

        val typeId = root.optString("type", "")
        val type = CardType.fromId(typeId)
            ?: throw CardParseException("未知卡片类型：$typeId")
        val title = root.optString("title", "").trim()
            .ifBlank { throw CardParseException("卡片缺少标题") }

        val columns = root.optJSONArray("columns").toStringList()

        val rows = root.optJSONArray("rows")?.let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.optJSONObject(i) ?: throw CardParseException("第 $i 行不是对象")
                CardRow(
                    cells = obj.optJSONArray("cells").toStringList(),
                    highlight = obj.optBoolean("highlight", false),
                    actions = obj.optJSONArray("actions").toActions()
                )
            }
        }.orEmpty()

        val items = root.optJSONArray("items")?.let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.optJSONObject(i) ?: throw CardParseException("第 $i 项不是对象")
                CardItem(
                    title = obj.optString("title", "").trim(),
                    subtitle = obj.optString("subtitle", "").trim(),
                    badge = obj.optString("badge", "").trim(),
                    actions = obj.optJSONArray("actions").toActions()
                )
            }
        }.orEmpty()

        return Card(
            type = type,
            title = title,
            subtitle = root.optString("subtitle", "").trim(),
            columns = columns,
            rows = rows,
            items = items,
            actions = root.optJSONArray("actions").toActions(),
            footnote = root.optString("footnote", "").trim()
        )
    }

    private fun JSONArray?.toActions(): List<CardAction> {
        if (this == null) return emptyList()
        return (0 until length()).map { i ->
            val obj = optJSONObject(i) ?: throw CardParseException("第 $i 个按钮不是对象")
            val label = obj.optString("label", "").trim()
                .ifBlank { throw CardParseException("按钮缺少文字") }
            val kindId = obj.optString("kind", "")
            val kind = ActionKind.fromId(kindId)
                ?: throw CardParseException("未知按钮类型：$kindId")
            val value = obj.optString("value", "").trim()
            if (kind == ActionKind.OPEN_URI && !isAllowedUri(value)) {
                throw CardParseException("按钮链接不在允许的白名单内：$value")
            }
            if (kind != ActionKind.OPEN_URI && value.isBlank()) {
                throw CardParseException("按钮 $kindId 缺少 value")
            }
            CardAction(label, kind, value)
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).map { opt(it).toString() }
    }
}
