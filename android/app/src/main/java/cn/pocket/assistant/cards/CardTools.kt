package cn.pocket.assistant.cards

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** Local `show_card` tool (T09-01): renders a structured result card, executes nothing by itself. */
object CardTools {
    const val NAME = "show_card"

    fun spec() = ToolSpec(
        NAME,
        "在聊天里显示一张结构化结果卡片（比价、查券、记账、路线、清单，快递请用 parcel_list）。仅用于展示结果，本身不执行任何手机操作；卡片按钮由用户点击触发。卡片内容会被本机校验，非法链接或按钮类型会被拒绝。",
        JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("card", JSONObject().put("type", "string")
                .put("description", "卡片 JSON 字符串，含 type/title/columns/rows/items/actions/footnote 等字段")))
            .put("required", JSONArray(listOf("card")))
            .put("additionalProperties", false)
    )

    /** Returns the normalized card JSON on success; throws CardParseException on bad input. */
    fun execute(call: ToolCall): String {
        val raw = JSONObject(call.arguments).optString("card", "")
        val card = CardParser.parse(raw)
        if (card.type == CardType.PARCELS) throw CardParseException("请使用本机取件工具 parcel_list")
        // Re-serialize from the validated model so only whitelisted fields/schemes reach storage.
        return serialize(card)
    }

    /** Serializes a validated card to JSON. Shared by locally-generated cards (parcels, ledger...). */
    fun serialize(card: Card): String = card.toJson().toString()

    private fun Card.toJson(): JSONObject = JSONObject().apply {
        put("type", type.id)
        put("title", title)
        if (subtitle.isNotBlank()) put("subtitle", subtitle)
        if (columns.isNotEmpty()) put("columns", JSONArray(columns))
        if (rows.isNotEmpty()) put("rows", JSONArray(rows.map { row ->
            JSONObject().apply {
                put("cells", JSONArray(row.cells))
                if (row.highlight) put("highlight", true)
                if (row.actions.isNotEmpty()) put("actions", JSONArray(row.actions.map { it.toJson() }))
            }
        }))
        if (items.isNotEmpty()) put("items", JSONArray(items.map { item ->
            JSONObject().apply {
                put("title", item.title)
                if (item.subtitle.isNotBlank()) put("subtitle", item.subtitle)
                if (item.badge.isNotBlank()) put("badge", item.badge)
                if (item.actions.isNotEmpty()) put("actions", JSONArray(item.actions.map { it.toJson() }))
            }
        }))
        if (actions.isNotEmpty()) put("actions", JSONArray(actions.map { it.toJson() }))
        if (footnote.isNotBlank()) put("footnote", footnote)
    }

    private fun CardAction.toJson() = JSONObject()
        .put("label", label).put("kind", kind.id).put("value", value)
}
