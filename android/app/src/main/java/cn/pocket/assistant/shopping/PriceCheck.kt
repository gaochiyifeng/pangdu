package cn.pocket.assistant.shopping

import cn.pocket.assistant.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 核算已提供的报价快照。只读，不查平台、不启动购物应用。 */
internal object PriceCheck {
    private const val MAX_ROWS = 8
    private const val MAX_AGE_MINUTES = 15
    private val shopping = mapOf("taobao" to "淘宝/天猫", "jd" to "京东", "pdd" to "拼多多")
    private val delivery = mapOf("meituan" to "美团", "eleme" to "淘宝闪购/饿了么", "jd" to "京东")
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT)

    fun spec(takeout: Boolean): ToolSpec {
        fun field(type: String, description: String) = JSONObject().put("type", type).put("description", description)
        fun amount(description: String) = field("integer", description).put("minimum", 0)
        fun target() = JSONObject().apply {
            if (takeout) {
                put("shop", field("string", "店名及分店"))
                put("dish", field("string", "餐品全名"))
            } else put("product", field("string", "品牌及完整型号"))
            put("spec", field("string", "完整规格，含容量、每包件数、颜色或口味等"))
            put("quantity", field("integer", "购买份数或包数").put("minimum", 1))
        }
        val required = target().keys().asSequence().toList()
        val row = target().apply {
            put("platform", field("string", "平台").put("enum", JSONArray((if (takeout) delivery else shopping).keys.toList())))
            put("source", field("string", "可追溯的来源，如用户截图中的店名和商品编号，勿传个人信息"))
            put("observed_at_ms", amount("原始报价采集时间，Unix 毫秒，不得以核算时间代替"))
            put("expires_at_ms", amount("已知报价或优惠的最早失效时间，Unix 毫秒"))
            put("subtotal_cents", amount("全部份数的优惠前商品小计，分，不含配送和打包"))
            put("delivery_cents", amount("同一收货地的运费或配送费，确认免运才填 0"))
            if (takeout) put("packing_cents", amount("打包费，确认免收才填 0"))
            put("discount_cents", amount("商品优惠合计，确认无优惠填 0，有优惠须同时说明门槛、资格和条件"))
            put("min_spend_cents", amount("商品小计门槛，不含运费和打包，无门槛填 0"))
            put("eligible", field("boolean", "是否满足领取、会员、叠加等其余条件，未知请留空"))
            put("conditions", field("string", "优惠使用条件，含券、红包和叠加限制"))
            put("checkout_cents", amount("若已看到结算页，填含全部费用和优惠的应付总额，仅作交叉核对"))
        }
        val items = JSONObject().put("type", "object").put("properties", row)
            .put("required", JSONArray(required + listOf("platform", "source", "observed_at_ms",
                "subtotal_cents", "delivery_cents", "discount_cents") + if (takeout) listOf("packing_cents") else emptyList()))
            .put("additionalProperties", false)
        val properties = target().put("quotes", field("array", "各平台独立记录的原始报价")
            .put("items", items).put("minItems", 1).put("maxItems", MAX_ROWS))
        val subject = if (takeout) "同店同餐品" else "同款商品"
        return ToolSpec(
            if (takeout) ShoppingTools.TAKEOUT_COMPARE else ShoppingTools.SHOP_COMPARE,
            "按同规格同数量核算${subject}报价。仅用用户录入或实际看到的数据，缺项请补问，禁止猜价或自动购买。金额均为整数分。",
            JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required + "quotes")).put("additionalProperties", false)
        )
    }

    // optLong 会强制转换小数和数字字符串，甚至将缺项当成 0。
    private fun JSONObject.number(key: String): Long? = when (val n = opt(key)) {
        is Long -> n.takeIf { it >= 0 }
        is Int -> n.toLong().takeIf { it >= 0 }
        else -> null
    }

    private fun JSONObject.label(key: String): String? = (opt(key) as? String)?.trim()?.takeIf {
        it.length in 1..120 && it.none(Char::isISOControl) &&
            it.lowercase(Locale.ROOT) !in setOf("未知", "待核实", "不详", "未提供", "不确定", "unknown", "null", "?", "—")
    }

    private data class Target(val name: String?, val shop: String?, val spec: String?, val quantity: Long?) {
        val item get() = listOfNotNull(shop, name).joinToString(" ").ifBlank { "待核实" }
        val variant get() = "${spec ?: "规格待核实"} × ${quantity ?: "?"}"
        fun valid(takeout: Boolean) = name != null && (!takeout || shop != null) && spec != null && quantity != null
    }

    private fun JSONObject.target(takeout: Boolean) = Target(
        label(if (takeout) "dish" else "product"), if (takeout) label("shop") else null,
        label("spec"), number("quantity")?.takeIf { it > 0 }
    )

    private data class Row(val platform: String, val details: List<String>, val status: String, val total: Long? = null)

    fun compare(args: JSONObject, takeout: Boolean, now: Long = System.currentTimeMillis()): JSONObject {
        val target = args.target(takeout)
        val quotes = args.optJSONArray("quotes")
        if (!target.valid(takeout) || quotes == null || quotes.length() !in 1..MAX_ROWS) {
            return JSONObject().put("ok", false).put("code", "missing_quote_details")
                .put("message", "请补充${if (takeout) "分店和餐品" else "品牌型号"}、完整规格、数量及 1 至 $MAX_ROWS 条带来源和时间的报价。")
        }
        val rows = (0 until quotes.length()).map { index ->
            checkRow(quotes.optJSONObject(index) ?: JSONObject(), target, takeout, now)
        }
        val valid = rows.filter { it.total != null }
        val platforms = valid.map { it.platform }.distinct().size
        val best = if (platforms >= 2) valid.mapNotNull { it.total }.minOrNull() else null
        val winners = valid.filter { it.total == best }.map { it.platform }.distinct()
        val cards = JSONArray()
        rows.forEach { row ->
            val highlight = best != null && row.total == best
            // CompareTable 按单元格内容自行扩宽，长字段换行并自带标题，避免跨行错列。
            val cells = listOf(row.platform, yuan(row.total), (listOf(row.status) + row.details).joinToString("\n"))
            cards.put(JSONObject().put("cells", JSONArray(cells)).put("highlight", highlight))
        }
        val subtitle = when {
            best == null -> "可比平台不足两家，暂不排名"
            winners.size > 1 -> "本次报价并列最低 ¥${yuan(best)}"
            else -> "本次报价最低 ${winners.single()} ¥${yuan(best)}"
        }
        val columns = listOf("平台", "应付(元)", "核对结果和报价明细")
        val card = JSONObject().put("type", "compare").put("title", "${target.item} · ${target.variant}")
            .put("subtitle", subtitle).put("columns", JSONArray(columns)).put("rows", cards)
            .put("footnote", "核算于 ${time(now)}，金额单位为元。仅比较当时 $MAX_AGE_MINUTES 分钟内的有效报价，请以结算页为准。")
        return JSONObject().put("ok", true).put("card", card).put("checked_at_ms", now)
            .put("comparable_platforms", platforms).put("lowest_cents", best ?: JSONObject.NULL)
            .put("lowest_platforms", JSONArray(winners)).put("message", subtitle)
    }

    private fun checkRow(q: JSONObject, target: Target, takeout: Boolean, now: Long): Row {
        val actual = q.target(takeout)
        val platformId = q.label("platform")
        val platform = platformId?.let { (if (takeout) delivery else shopping)[it] }
        val source = q.label("source")
        val observed = q.number("observed_at_ms")
        val expiry = q.number("expires_at_ms")
        val subtotal = q.number("subtotal_cents")
        val freight = q.number("delivery_cents")
        val packing = if (takeout) q.number("packing_cents") else 0L
        val coupon = q.number("discount_cents")
        val threshold = q.number("min_spend_cents")
        val eligible = q.opt("eligible") as? Boolean
        val conditions = q.label("conditions")
        val checkout = q.number("checkout_cents")
        val benefit = when (coupon) {
            null -> "待核实"
            0L -> "无优惠"
            else -> "满${yuan(threshold)}减${yuan(coupon)} · ${conditions ?: "条件待核实"}"
        }
        val details = buildList {
            add("${actual.item} · ${actual.variant}")
            add("小计 ${yuan(subtotal)} · 运费 ${yuan(freight)}" + if (takeout) " · 打包 ${yuan(packing)}" else "")
            add("优惠 $benefit")
            if (q.has("checkout_cents")) add("结算页应付 ${yuan(checkout)}")
            add("来源 ${source ?: "待核实"}")
            add("报价 ${time(observed)}")
            if (q.has("expires_at_ms")) add("失效 ${time(expiry)}")
        }
        fun skip(reason: String) = Row(platform ?: "未知平台", details, reason)
        if (platform == null || source == null) return skip("缺平台或来源")
        if (!takeout && source.contains("://")) {
            val ref = ProductLink.parse(source)
            if (ref == null || ref.needsApiResolve || ref.platform.id != platformId) return skip("来源链接待核实")
        }
        if (!actual.valid(takeout)) return skip("商品、规格或数量不全")
        if (actual.name != target.name || actual.shop != target.shop) return skip("商品或门店不同")
        if (actual.spec != target.spec || actual.quantity != target.quantity) return skip("规格或数量不同")
        if (observed == null || observed <= 0 || observed > now) return skip("报价时间待核实")
        if (now - observed > MAX_AGE_MINUTES * 60_000L) return skip("请刷新报价")
        if (q.has("expires_at_ms") && (expiry == null || expiry <= now)) return skip("已过期或失效时间不明")
        if (subtotal == null || subtotal == 0L) return skip("商品小计待核实")
        if (freight == null || packing == null) return skip("附加费用待核实")
        if (coupon == null || coupon > subtotal) return skip("优惠金额待核实")
        if (coupon > 0 && (eligible == null || threshold == null || conditions == null)) return skip("优惠条件待核实")
        val applied = coupon > 0 && eligible == true && threshold != null && subtotal >= threshold
        val discounted = if (applied) subtotal - coupon else subtotal
        if (freight > Long.MAX_VALUE - discounted || packing > Long.MAX_VALUE - discounted - freight) {
            return skip("金额超出范围")
        }
        val total = discounted + freight + packing
        if (q.has("checkout_cents") && checkout != total) return skip("结算金额不符")
        val status = if (checkout == null) "按明细估算" else "与结算金额一致"
        return Row(platform, details, if (coupon > 0 && !applied) "$status · 优惠不适用" else status, total)
    }

    private fun time(value: Long?) = if (value == null) "—"
        else Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()).format(timeFormat)

    private fun yuan(cents: Long?): String = if (cents == null) "—"
        else "${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"
}
