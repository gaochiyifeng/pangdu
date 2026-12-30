package cn.pocket.assistant.shopping

import cn.pocket.assistant.memory.toGrams
import cn.pocket.assistant.memory.calculateJaccardSimilarity
import java.net.URI
import java.util.Locale

/**
 * T09-05：把用户分享/粘贴的商品链接解析成平台与商品 ID。
 * 纯函数，不需要联盟 Key；拿不到 Key 时上层降级为读屏或“打开原链接”。
 */
enum class ShopPlatform(val id: String, val label: String) {
    TAOBAO("taobao", "淘宝/天猫"),
    JD("jd", "京东"),
    PDD("pdd", "拼多多"),
    UNKNOWN("unknown", "未知");

    companion object {
        fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: UNKNOWN
    }
}

data class ProductRef(
    val platform: ShopPlatform,
    val itemId: String,
    /** 原链接；口令类内容解析不出 ID 时保留原文，交给联盟接口解析。 */
    val raw: String,
    val needsApiResolve: Boolean = false
)

object ProductLink {
    private val URL = Regex("""https?://[^\s，。！？、【】《》<>]+""", RegexOption.IGNORE_CASE)
    private val ID = Regex("""[0-9]{5,24}""")
    private val JD_PATH = Regex("""/([0-9]{5,24})\.html""", RegexOption.IGNORE_CASE)
    private val SHORT = Regex("""/([A-Za-z0-9_-]{6,128})/?""")
    // 淘口令仅保留待解析标记，不推断商品或价格。
    private val TAOKOU = Regex("""[￥$]([A-Za-z0-9]{8,14})[￥$]""")

    fun parse(text: String): ProductRef? {
        val input = text.trim()
        if (input.isEmpty()) return null
        val links = URL.findAll(input).take(2).toList()
        if (links.size > 1) return null
        if (links.isEmpty()) {
            TAOKOU.find(input)?.let { return ProductRef(ShopPlatform.TAOBAO, it.groupValues[1], input, needsApiResolve = true) }
        }
        val link = links.firstOrNull()?.value?.trimEnd(')', '）', ',', '.') ?: "https://$input"
        val uri = runCatching { URI(link) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.port != -1) return null
        fun queryId(name: String): String? = uri.rawQuery?.split('&')
            ?.singleOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "")?.takeIf { ID.matches(it) }
        fun short(platform: ShopPlatform) = SHORT.matchEntire(uri.rawPath)?.let {
            ProductRef(platform, it.groupValues[1], input, needsApiResolve = true)
        }
        return when (uri.host?.lowercase(Locale.ROOT)) {
            "item.taobao.com", "detail.tmall.com" -> queryId("id")?.takeIf { uri.rawPath == "/item.htm" }
                ?.let { ProductRef(ShopPlatform.TAOBAO, it, input) }
            "item.jd.com" -> JD_PATH.matchEntire(uri.rawPath)?.let { ProductRef(ShopPlatform.JD, it.groupValues[1], input) }
            "mobile.yangkeduo.com", "mobile.pinduoduo.com" -> queryId("goods_id")?.takeIf { uri.rawPath == "/goods.html" }
                ?.let { ProductRef(ShopPlatform.PDD, it, input) }
            "m.tb.cn", "e.tb.cn" -> short(ShopPlatform.TAOBAO)
            "u.jd.com" -> short(ShopPlatform.JD)
            "p.pinduoduo.com" -> short(ShopPlatform.PDD)
            else -> null
        }
    }
}

/** 标题检索候选，仅含商品价和券，不能用作跨平台实付核价。 */
data class ShopOffer(
    val platform: ShopPlatform,
    val title: String,
    val priceCents: Long,
    val couponCents: Long = 0,
    val sales: Int = 0,
    val url: String = ""
) {
    val finalCents: Long get() = (priceCents - couponCents).coerceAtLeast(0)
}

object ShopCompare {

    /** 标题相似度：字符二元组 Jaccard，任务卡要求 >0.6 才算同款。 */
    fun similarity(a: String, b: String): Float = calculateJaccardSimilarity(toGrams(a), toGrams(b))

    /** 只生成候选，规格、数量、费用和时效由 PriceCheck 单独核对。 */
    fun pickSameItem(anchorTitle: String, offers: List<ShopOffer>, threshold: Float = 0.6f, limit: Int = 3): List<ShopOffer> {
        if (anchorTitle.isBlank() || limit <= 0) return emptyList()
        val same = offers.filter { it.title.isNotBlank() && similarity(anchorTitle, it.title) >= threshold }
        return same.sortedByDescending { it.sales }.take(limit)
    }

    fun cheapest(offers: List<ShopOffer>): ShopOffer? = offers
        .filter { it.priceCents > 0 && it.couponCents in 0L..it.priceCents }
        .minByOrNull { it.finalCents }
}
