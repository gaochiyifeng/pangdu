package cn.pocket.assistant.parcels

import cn.pocket.assistant.cards.Card
import cn.pocket.assistant.cards.CardAction
import cn.pocket.assistant.cards.CardItem
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/** `parcel_list` tool (T09-03): returns a `parcels` card built from locally stored pickups. */
object ParcelTools {
    const val NAME = "parcel_list"

    fun spec() = ToolSpec(
        NAME,
        "列出本机从用户已授权的通知和短信里识别到的待取快递。只读取用户已授权的内容，取件码仅存本机。",
        JSONObject().put("type", "object").put("properties", JSONObject())
            .put("additionalProperties", false)
    )

    fun handles(name: String) = name == NAME

    fun buildCard(parcels: List<Parcel>): Card {
        val items = parcels.map { p ->
            val desc = buildString {
                if (p.station.isNotBlank()) append(p.station)
                if (p.carrier.isNotBlank()) {
                    if (isNotBlank()) append(" · ")
                    append(p.carrier)
                }
            }
            CardItem(
                title = "取件码 ${p.code}",
                subtitle = desc,
                badge = if (p.carrier.isNotBlank()) p.carrier else "",
                actions = listOf(CardAction("已取", cn.pocket.assistant.cards.ActionKind.MARK, p.code))
            )
        }
        return Card(
            type = cn.pocket.assistant.cards.CardType.PARCELS,
            title = "待取快递${if (parcels.isEmpty()) "" else " · ${parcels.size} 件"}",
            subtitle = "来自你已授权的通知和短信，仅存本机",
            items = items,
            footnote = "取件信息可能有误，请以驿站/快递柜实际为准"
        )
    }
}
