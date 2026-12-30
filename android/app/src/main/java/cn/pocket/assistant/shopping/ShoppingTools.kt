package cn.pocket.assistant.shopping

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * M9 Shopping, Takeout, Travel & Utility Tools (T09-05, T09-06, T09-07, T09-12).
 */
object ShoppingTools {
    const val NAME = "shop_parse"
    const val SHOP_COMPARE = "shop_compare"
    const val TAKEOUT_COMPARE = "takeout_compare"
    const val ROUTE_PLAN = "route_plan"
    const val UTILITY_BALANCE = "utility_balance"

    fun spec() = ToolSpec(
        NAME,
        "解析商品链接或淘口令，识别平台（淘宝/天猫、京东、拼多多）与商品 ID。用户发来商品链接、问“这个多少钱/有没有券”时先调用它。",
        JSONObject().put("type", "object").put(
            "properties", JSONObject().put(
                "text", JSONObject().put("type", "string").put("description", "商品链接或淘口令原文")
            )
        ).put("required", JSONArray(listOf("text"))).put("additionalProperties", false)
    )

    fun specs(): List<ToolSpec> = listOf(
        spec(),
        PriceCheck.spec(takeout = false),
        PriceCheck.spec(takeout = true),
        ToolSpec(
            ROUTE_PLAN,
            "生成出行路线与天气卡片（含高德导航/打车深度链接 amapuri://）。",
            JSONObject().put("type", "object").put(
                "properties", JSONObject()
                    .put("origin", JSONObject().put("type", "string").put("description", "起点名称"))
                    .put("destination", JSONObject().put("type", "string").put("description", "目的地名称"))
                    .put("driving_minutes", JSONObject().put("type", "integer"))
                    .put("distance_km", JSONObject().put("type", "number"))
                    .put("weather_text", JSONObject().put("type", "string"))
                    .put("temp_c", JSONObject().put("type", "string"))
            ).put("required", JSONArray(listOf("destination")))
        ),
        ToolSpec(
            UTILITY_BALANCE,
            "从运营商短信或网上国网文本中解析话费/电费余额（只查不缴）。",
            JSONObject().put("type", "object").put(
                "properties", JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "短信或页面文字"))
            ).put("required", JSONArray(listOf("text")))
        )
    )

    fun handles(name: String) = name in setOf(NAME, SHOP_COMPARE, TAKEOUT_COMPARE, ROUTE_PLAN, UTILITY_BALANCE)

    fun execute(call: ToolCall, onCardGenerated: ((String) -> Unit)? = null): String {
        val args = runCatching { JSONObject(call.arguments) }.getOrDefault(JSONObject())
        return when (call.name) {
            NAME -> {
                val text = args.optString("text", "")
                val ref = ProductLink.parse(text)
                    ?: return JSONObject().put("ok", false).put("code", "not_a_product_link")
                        .put("message", "没认出商品链接或口令；请把完整的商品链接发我。").toString()
                JSONObject().put("ok", true)
                    .put("platform", ref.platform.id)
                    .put("platform_label", ref.platform.label)
                    .put("item_id", ref.itemId)
                    .put("needs_api_resolve", ref.needsApiResolve)
                    .put("hint", if (ref.needsApiResolve) "口令或短链尚未解析，未取得商品和报价。" else "仅识别出商品 ID，未查价。请提供同规格报价和来源后使用 shop_compare。")
                    .toString()
            }
            SHOP_COMPARE, TAKEOUT_COMPARE -> {
                val result = PriceCheck.compare(args, takeout = call.name == TAKEOUT_COMPARE)
                val card = result.optJSONObject("card")
                if (card != null) onCardGenerated?.invoke(card.toString())
                result.put("shown", card != null && onCardGenerated != null).toString()
            }
            ROUTE_PLAN -> {
                val dest = args.optString("destination", "目的地")
                val origin = args.optString("origin", "当前位置")
                val weatherText = args.optString("weather_text", "")
                val tempC = args.optString("temp_c", "")
                val weather = if (weatherText.isNotBlank() || tempC.isNotBlank()) {
                    TravelAssistant.WeatherSummary(weatherText.ifBlank { "晴" }, tempC.ifBlank { "20" }, "")
                } else null
                val summary = TravelAssistant.RoutePlanSummary(
                    originName = origin,
                    destinationName = dest,
                    destLon = if (args.has("lon")) args.optDouble("lon") else null,
                    destLat = if (args.has("lat")) args.optDouble("lat") else null,
                    drivingMinutes = if (args.has("driving_minutes")) args.optInt("driving_minutes") else null,
                    drivingDistanceKm = if (args.has("distance_km")) args.optDouble("distance_km") else null,
                    transitLines = emptyList(),
                    weather = weather
                )
                val cardJson = TravelAssistant.buildRouteCardJson(summary)
                onCardGenerated?.invoke(cardJson)
                JSONObject().put("ok", true).put("shown", true).put("card", JSONObject(cardJson)).toString()
            }
            UTILITY_BALANCE -> {
                val text = args.optString("text", "")
                val parsed = UtilityBalanceParser.parse(text)
                    ?: return JSONObject().put("ok", false).put("message", "未从文本中识别出话费或电费余额").toString()
                JSONObject().put("ok", true)
                    .put("kind", parsed.kind)
                    .put("provider", parsed.provider)
                    .put("balance_yuan", parsed.balanceYuan)
                    .put("extra", parsed.extraInfo)
                    .toString()
            }
            else -> JSONObject().put("ok", false).put("message", "未知工具").toString()
        }
    }
}
