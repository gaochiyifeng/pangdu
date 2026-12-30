package cn.pocket.assistant.shopping

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * T09-05 & T09-06: Local SQLite store for product price history and takeout comparison history.
 */
class PriceHistoryDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "pangdu_price_history.db", null, 1) {
    data class PriceRecord(
        val platform: String,
        val itemId: String,
        val title: String,
        val priceCents: Long,
        val couponCents: Long,
        val finalCents: Long,
        val time: Long
    )

    data class TakeoutRecord(
        val platform: String,
        val shop: String,
        val dish: String,
        val finalCents: Long,
        val time: Long
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS price_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                platform TEXT NOT NULL,
                item_id TEXT NOT NULL,
                title TEXT NOT NULL,
                price_cents INTEGER NOT NULL,
                coupon_cents INTEGER NOT NULL,
                final_cents INTEGER NOT NULL,
                time INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS takeout_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                platform TEXT NOT NULL,
                shop TEXT NOT NULL,
                dish TEXT NOT NULL,
                final_cents INTEGER NOT NULL,
                time INTEGER NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun recordProductPrice(record: PriceRecord) {
        val cv = ContentValues().apply {
            put("platform", record.platform)
            put("item_id", record.itemId)
            put("title", record.title)
            put("price_cents", record.priceCents)
            put("coupon_cents", record.couponCents)
            put("final_cents", record.finalCents)
            put("time", record.time)
        }
        writableDatabase.insert("price_history", null, cv)
    }

    fun recentProductHistory(platform: String, itemId: String, limit: Int = 5): List<PriceRecord> {
        val list = mutableListOf<PriceRecord>()
        readableDatabase.query(
            "price_history", null, "platform = ? AND item_id = ?", arrayOf(platform, itemId),
            null, null, "time DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    PriceRecord(
                        platform = c.getString(c.getColumnIndexOrThrow("platform")),
                        itemId = c.getString(c.getColumnIndexOrThrow("item_id")),
                        title = c.getString(c.getColumnIndexOrThrow("title")),
                        priceCents = c.getLong(c.getColumnIndexOrThrow("price_cents")),
                        couponCents = c.getLong(c.getColumnIndexOrThrow("coupon_cents")),
                        finalCents = c.getLong(c.getColumnIndexOrThrow("final_cents")),
                        time = c.getLong(c.getColumnIndexOrThrow("time"))
                    )
                )
            }
        }
        return list
    }

    fun lowestFinalCents(platform: String, itemId: String): Long? {
        readableDatabase.rawQuery(
            "SELECT MIN(final_cents) FROM price_history WHERE platform = ? AND item_id = ?",
            arrayOf(platform, itemId)
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return null
    }

    fun recordTakeout(record: TakeoutRecord) {
        val cv = ContentValues().apply {
            put("platform", record.platform)
            put("shop", record.shop)
            put("dish", record.dish)
            put("final_cents", record.finalCents)
            put("time", record.time)
        }
        writableDatabase.insert("takeout_history", null, cv)
    }

    fun lastShopComparisonFootnote(shop: String): String? {
        val list = mutableListOf<TakeoutRecord>()
        readableDatabase.query(
            "takeout_history", null, "shop = ?", arrayOf(shop),
            null, null, "time DESC", "3"
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TakeoutRecord(
                        platform = c.getString(c.getColumnIndexOrThrow("platform")),
                        shop = c.getString(c.getColumnIndexOrThrow("shop")),
                        dish = c.getString(c.getColumnIndexOrThrow("dish")),
                        finalCents = c.getLong(c.getColumnIndexOrThrow("final_cents")),
                        time = c.getLong(c.getColumnIndexOrThrow("time"))
                    )
                )
            }
        }
        if (list.size < 2) return null
        val minRec = list.minByOrNull { it.finalCents } ?: return null
        val maxRec = list.maxByOrNull { it.finalCents } ?: return null
        val diffYuan = (maxRec.finalCents - minRec.finalCents) / 100.0
        if (diffYuan <= 0.0) return null
        return String.format("上次在%s点这家便宜 %.1f 元", minRec.platform, diffYuan)
    }
}

/**
 * T09-06: Takeout three-platform final price calculator & card builder.
 * 到手价 = 商品价 + 打包费 + 配送费 - 满减 - 可用红包
 * 满减按“商品价 + 打包费”是否达到门槛取能用的最大一档。
 */
object TakeoutPriceCalculator {
    data class FullReductionTier(val thresholdCents: Long, val discountCents: Long)

    data class TakeoutQuote(
        val platform: String,
        val itemPriceCents: Long?,
        val packingFeeCents: Long = 0L,
        val deliveryFeeCents: Long = 0L,
        val discountTexts: List<String> = emptyList(),
        val availableRedPacketCents: Long = 0L,
        val deepLinkUri: String = ""
    ) {
        val appliedDiscountCents: Long
            get() {
                val base = (itemPriceCents ?: return 0L) + packingFeeCents
                val tiers = discountTexts.flatMap { parseFullReductions(it) }
                return tiers.filter { base >= it.thresholdCents }.maxOfOrNull { it.discountCents } ?: 0L
            }

        val finalPriceCents: Long?
            get() {
                val item = itemPriceCents ?: return null
                val raw = item + packingFeeCents + deliveryFeeCents - appliedDiscountCents - availableRedPacketCents
                return raw.coerceAtLeast(0L)
            }
    }

    private val FULL_REDUCTION_REGEX = Regex("""满\s*(\d+(?:\.\d+)?)\s*减\s*(\d+(?:\.\d+)?)""")

    fun parseFullReductions(text: String): List<FullReductionTier> {
        return FULL_REDUCTION_REGEX.findAll(text).mapNotNull { m ->
            val th = (m.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null) * 100
            val disc = (m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null) * 100
            FullReductionTier(Math.round(th), Math.round(disc))
        }.toList()
    }

    fun formatYuan(cents: Long?): String {
        if (cents == null) return "—"
        return java.math.BigDecimal.valueOf(cents, 2).toPlainString()
    }

    fun buildCompareCardJson(
        shop: String,
        dish: String,
        quotes: List<TakeoutQuote>,
        historyFootnote: String? = null
    ): String {
        val priced = quotes.filter { it.finalPriceCents != null && it.platform.isNotBlank() }
        val minFinal = if (priced.map { it.platform }.distinct().size >= 2) {
            priced.mapNotNull { it.finalPriceCents }.minOrNull()
        } else null
        val rows = JSONArray()
        for (q in quotes) {
            val isCheapest = minFinal != null && q.platform.isNotBlank() && q.finalPriceCents == minFinal
            val cells = JSONArray().apply {
                put(q.platform)
                put(formatYuan(q.itemPriceCents))
                put(formatYuan(q.deliveryFeeCents + q.packingFeeCents))
                put(if (q.appliedDiscountCents > 0) "-${formatYuan(q.appliedDiscountCents)}" else "—")
                put(if (q.availableRedPacketCents > 0) "-${formatYuan(q.availableRedPacketCents)}" else "—")
                put(formatYuan(q.finalPriceCents))
            }
            rows.put(JSONObject().apply {
                put("cells", cells)
                put("highlight", isCheapest)
            })
        }
        val footnote = buildString {
            append("仅按已填金额估算，未核实规格、来源和时效。价格以结算页为准。")
            if (!historyFootnote.isNullOrBlank()) {
                append(" · ").append(historyFootnote)
            }
        }
        return JSONObject().apply {
            put("type", "compare")
            put("title", "$shop $dish 费用估算")
            put("subtitle", "商品价 + 打包配送 − 满减 − 红包")
            put("columns", JSONArray(listOf("平台", "商品价", "配/包", "满减", "红包", "到手价")))
            put("rows", rows)
            put("footnote", footnote)
        }.toString()
    }
}

/**
 * T09-06 & T09-09~12: Declarative Screen-Reading Script Parser & Node Tree Evaluator.
 * Enforces payment/order stop_words so it NEVER taps checkout/pay buttons.
 */
data class ShopScriptSpec(
    val platform: String,
    val packageName: String,
    val openUri: String,
    val fallback: String,
    val steps: List<JSONObject>,
    val stopWords: Set<String>
) {
    fun hitsStopWord(screenTexts: Iterable<String>): String? {
        for (t in screenTexts) {
            for (sw in stopWords) {
                if (t.contains(sw)) return sw
            }
        }
        return null
    }

    fun extractFieldsFromTexts(screenTexts: List<String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val readStep = steps.firstOrNull { it.optString("do") == "read" }?.optJSONObject("fields") ?: return result
        val keys = readStep.keys()
        while (keys.hasNext()) {
            val fieldName = keys.next()
            val rule = readStep.getString(fieldName)
            when {
                rule == "item_price" -> {
                    val priceRegex = Regex("""[¥￥]\s*(\d+(?:\.\d{1,2})?)""")
                    val found = screenTexts.firstNotNullOfOrNull { priceRegex.find(it)?.groupValues?.get(1) }
                    if (found != null) result[fieldName] = found
                }
                rule.startsWith("text_after:") -> {
                    val prefix = rule.removePrefix("text_after:")
                    val regex = Regex("""${Regex.escape(prefix)}[：:\s]*[¥￥]?\s*(\d+(?:\.\d{1,2})?)""")
                    val found = screenTexts.firstNotNullOfOrNull { regex.find(it)?.groupValues?.get(1) }
                    if (found != null) result[fieldName] = found
                }
                rule.startsWith("texts_matching:") -> {
                    val pattern = rule.removePrefix("texts_matching:")
                    val regex = Regex(pattern)
                    val matches = screenTexts.flatMap { t -> regex.findAll(t).map { it.value }.toList() }
                    if (matches.isNotEmpty()) result[fieldName] = matches.joinToString(",")
                }
            }
        }
        return result
    }

    companion object {
        val MANDATORY_STOP_WORDS = setOf("提交订单", "去支付", "立即支付", "确认支付", "确认订单", "立即下单", "立即购买", "缴费", "立即充值")

        fun parse(jsonStr: String): ShopScriptSpec {
            val root = JSONObject(jsonStr)
            val openObj = root.optJSONObject("open") ?: JSONObject()
            val stepsArr = root.optJSONArray("steps") ?: JSONArray()
            val stopArr = root.optJSONArray("stop_words") ?: JSONArray()
            val stops = MANDATORY_STOP_WORDS.toMutableSet()
            for (i in 0 until stopArr.length()) {
                stops.add(stopArr.getString(i))
            }
            return ShopScriptSpec(
                platform = root.getString("platform"),
                packageName = root.getString("package"),
                openUri = openObj.optString("uri", ""),
                fallback = openObj.optString("fallback", "launch_and_search"),
                steps = (0 until stepsArr.length()).map { stepsArr.getJSONObject(it) },
                stopWords = stops
            )
        }
    }
}

/**
 * T09-07: Travel Assistant (Amap Geocode/Driving/Transit + QWeather + Amap URI Builder).
 */
object TravelAssistant {
    data class WeatherSummary(val text: String, val tempC: String, val windDir: String)
    data class RoutePlanSummary(
        val originName: String,
        val destinationName: String,
        val destLon: Double?,
        val destLat: Double?,
        val drivingMinutes: Int?,
        val drivingDistanceKm: Double?,
        val transitLines: List<String>,
        val weather: WeatherSummary?,
        val taxiEstimates: List<Pair<String, String>> = emptyList()
    )

    fun parseAmapGeocode(jsonStr: String): Pair<Double, Double>? = runCatching {
        val root = JSONObject(jsonStr)
        if (root.optString("status") != "1") return null
        val geocodes = root.optJSONArray("geocodes") ?: return null
        if (geocodes.length() == 0) return null
        val loc = geocodes.getJSONObject(0).optString("location", "")
        val parts = loc.split(",")
        if (parts.size != 2) return null
        Pair(parts[0].toDouble(), parts[1].toDouble())
    }.getOrNull()

    fun parseAmapDriving(jsonStr: String): Pair<Int, Double>? = runCatching {
        val root = JSONObject(jsonStr)
        if (root.optString("status") != "1") return null
        val paths = root.optJSONObject("route")?.optJSONArray("paths") ?: return null
        if (paths.length() == 0) return null
        val first = paths.getJSONObject(0)
        val distMeters = first.optDouble("distance", 0.0)
        val durationSec = first.optDouble("duration", 0.0)
        Pair((durationSec / 60.0).toInt().coerceAtLeast(1), Math.round(distMeters / 100.0) / 10.0)
    }.getOrNull()

    fun parseQWeatherNow(jsonStr: String): WeatherSummary? = runCatching {
        val root = JSONObject(jsonStr)
        if (root.optString("code") != "200") return null
        val now = root.optJSONObject("now") ?: return null
        WeatherSummary(
            text = now.optString("text", ""),
            tempC = now.optString("temp", ""),
            windDir = now.optString("windDir", "")
        )
    }.getOrNull()

    /**
     * Official Amap URI API format:
     * amapuri://route/plan/?dlat=39.9&dlon=116.4&dname=目的地&dev=0&t=0
     */
    fun buildAmapRouteUri(
        destName: String,
        destLat: Double? = null,
        destLon: Double? = null,
        mode: Int = 0 // 0=驾车, 1=公交, 2=步行
    ): String {
        val encodedName = URLEncoder.encode(destName, "UTF-8")
        return if (destLat != null && destLon != null) {
            "amapuri://route/plan/?dlat=$destLat&dlon=$destLon&dname=$encodedName&dev=0&t=$mode"
        } else {
            "amapuri://route/plan/?dname=$encodedName&dev=0&t=$mode"
        }
    }

    fun buildRouteCardJson(plan: RoutePlanSummary): String {
        val items = JSONArray()
        if (plan.weather != null) {
            items.put(JSONObject().put("title", "目的地天气 · ${plan.weather.text} ${plan.weather.tempC}°C").put("subtitle", plan.weather.windDir))
        }
        if (plan.drivingMinutes != null && plan.drivingDistanceKm != null) {
            items.put(JSONObject().put("title", "驾车方案 · 约 ${plan.drivingMinutes} 分钟").put("subtitle", "全程约 ${plan.drivingDistanceKm} 公里"))
        }
        plan.transitLines.take(2).forEachIndexed { i, line ->
            items.put(JSONObject().put("title", "公交/地铁方案 ${i + 1}").put("subtitle", line))
        }
        plan.taxiEstimates.forEach { (carType, price) ->
            items.put(JSONObject().put("title", "打车预估 · $carType").put("subtitle", price))
        }
        if (items.length() == 0) {
            items.put(JSONObject().put("title", "${plan.originName.ifBlank { "当前位置" }} → ${plan.destinationName}").put("subtitle", "未接入高德/和风 Key，可直接打开高德查看路线与叫车"))
        }
        val uri = buildAmapRouteUri(plan.destinationName, plan.destLat, plan.destLon, 0)
        val actions = JSONArray().apply {
            put(JSONObject().put("label", "在高德打开路线/叫车").put("kind", "open_uri").put("value", uri))
        }
        return JSONObject().apply {
            put("type", "route")
            put("title", "前往 ${plan.destinationName} 出行方案")
            put("subtitle", if (plan.originName.isNotBlank()) "从 ${plan.originName} 出发" else "按当前位置规划")
            put("items", items)
            put("actions", actions)
            put("footnote", "路线与打车价以高德地图实时页面为准")
        }.toString()
    }
}

/**
 * T09-09: 10-minute query cache for train/flight tickets (strictly no polling or auto-grabbing).
 */
class TicketQueryCache(private val ttlMs: Long = 10 * 60 * 1000L) {
    private data class Entry(val cardJson: String, val timestampMs: Long)
    private val cache = linkedMapOf<String, Entry>()

    fun get(origin: String, destination: String, date: String, nowMs: Long): String? {
        val key = "${origin.trim()}-${destination.trim()}-${date.trim()}"
        val entry = cache[key] ?: return null
        if (nowMs - entry.timestampMs > ttlMs) {
            cache.remove(key)
            return null
        }
        return entry.cardJson
    }

    fun put(origin: String, destination: String, date: String, cardJson: String, nowMs: Long) {
        val key = "${origin.trim()}-${destination.trim()}-${date.trim()}"
        cache[key] = Entry(cardJson, nowMs)
    }
}

/**
 * T09-12: Carrier Phone Bill & Electricity Balance Parser (只查不缴).
 * Supports China Mobile (10086), China Unicom (10010), China Telecom (10001), and State Grid (网上国网).
 */
object UtilityBalanceParser {
    data class UtilityBalance(
        val kind: String,     // "phone" | "electricity"
        val provider: String, // "中国移动" | "中国联通" | "中国电信" | "国家电网"
        val balanceYuan: Double,
        val extraInfo: String = ""
    )

    private val BALANCE_PATTERNS = listOf(
        Regex("""(?:话费余额|可用余额|当前余额|账户余额|电费余额|剩余金额|余额)[为是：:\s]*(-?\d+(?:\.\d{1,2})?)\s*元"""),
        Regex("""余额[为是：:\s]*[¥￥]?(-?\d+(?:\.\d{1,2})?)"""),
        Regex("""剩余话费[为是：:\s]*(-?\d+(?:\.\d{1,2})?)\s*元""")
    )
    private val KWH_REGEX = Regex("""(?:上月用电|本月累计用电|用电量)[为是：:\s]*(\d+(?:\.\d{1,2})?)\s*(?:度|千瓦时|kWh)""", RegexOption.IGNORE_CASE)

    fun parse(text: String): UtilityBalance? {
        val input = text.trim()
        if (input.isEmpty()) return null
        val amountStr = BALANCE_PATTERNS.firstNotNullOfOrNull { it.find(input)?.groupValues?.get(1) } ?: return null
        val amount = amountStr.toDoubleOrNull() ?: return null

        val provider = when {
            input.contains("中国移动") || input.contains("10086") -> "中国移动"
            input.contains("中国联通") || input.contains("10010") -> "中国联通"
            input.contains("中国电信") || input.contains("10001") || input.contains("天翼") -> "中国电信"
            input.contains("国网") || input.contains("电网") || input.contains("电费") || input.contains("供电") -> "国家电网"
            else -> if (input.contains("电")) "国家电网" else "运营商话费"
        }
        val kind = if (provider == "国家电网" || input.contains("电费")) "electricity" else "phone"
        val kwh = KWH_REGEX.find(input)?.groupValues?.get(1)
        val extra = if (kwh != null) "最近用电量 $kwh 度" else ""
        return UtilityBalance(kind, provider, amount, extra)
    }

    fun smsCommandForCarrier(carrier: String): Pair<String, String> = when {
        carrier.contains("联通") -> "10010" to "102"
        carrier.contains("电信") -> "10001" to "102"
        else -> "10086" to "CXHF"
    }
}
