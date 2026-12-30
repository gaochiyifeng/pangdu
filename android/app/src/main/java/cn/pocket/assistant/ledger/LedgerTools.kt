package cn.pocket.assistant.ledger

import cn.pocket.assistant.cards.CardTools
import cn.pocket.assistant.core.ToolSpec
import org.json.JSONObject

/** `ledger_summary` tool (T09-04): answers "这个月花了多少" with a `ledger` card. */
object LedgerTools {
    const val NAME = "ledger_summary"

    fun spec() = ToolSpec(
        NAME,
        "统计本机记账数据（只含用户授权的微信/支付宝支付通知），返回分类占比与上期对比的 ledger 卡片。" +
            "range 可选 today / week / month / all，默认 month。",
        JSONObject().put("type", "object").put(
            "properties", JSONObject().put(
                "range", JSONObject().put("type", "string")
                    .put("enum", org.json.JSONArray(listOf("today", "week", "month", "all")))
                    .put("description", "统计区间，默认 month")
            )
        ).put("additionalProperties", false)
    )

    fun handles(name: String) = name == NAME

    fun buildCardJson(range: String, now: Long, collector: LedgerCollector): Pair<String, Int> {
        val result = collector.summary(range, now)
        val card = LedgerSummary.card(result, LedgerSummary.labelOf(range))
        return CardTools.serialize(card) to result.count
    }
}
