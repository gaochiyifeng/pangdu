package cn.pocket.assistant.ledger

/**
 * T09-04: keyword rules for auto-categorising a payment. The rule table is plain data so it can be
 * edited later without touching parsing code; a user-corrected merchant wins over keywords.
 */
object LedgerCategory {
    const val OTHER = "其他"
    const val DEAL_SAVING = "比价节省"

    val RULES: List<Pair<String, List<String>>> = listOf(
        "餐饮" to listOf("餐", "饭", "咖啡", "奶茶", "美团", "饿了么", "麦当劳", "肯德基", "星巴克", "瑞幸", "火锅", "面馆", "烧烤", "早点", "食堂"),
        "交通" to listOf("滴滴", "地铁", "公交", "加油", "停车", "高铁", "火车", "打车", "出租车", "航空", "机票"),
        "购物" to listOf("淘宝", "天猫", "京东", "拼多多", "超市", "便利店", "商城", "百货", "商场", "盒马"),
        "生活" to listOf("电费", "水费", "燃气", "话费", "物业", "宽带", "快递"),
        "娱乐" to listOf("电影", "游戏", "视频", "会员", "演出", "KTV", "健身"),
        "医疗" to listOf("药", "医院", "诊所", "体检")
    )

    fun of(merchant: String, learned: Map<String, String> = emptyMap()): String {
        learned[merchant]?.let { return it }
        val hit = RULES.firstOrNull { (_, words) -> words.any { merchant.contains(it, ignoreCase = true) } }
        return hit?.first ?: OTHER
    }

    fun all(): List<String> = RULES.map { it.first } + OTHER
}
