package cn.pocket.assistant

import java.net.URLEncoder

internal enum class TravelMode(val label: String, val mode: String) {
    Transit("公交", "transit"), Walking("步行", "walking"), Driving("驾车", "driving")
}

/** Builds only fixed, read-only provider routes. No geocoding, network I/O or location permission. */
internal object TravelLinks {
    const val train = "https://mobile.12306.cn/weixin/wxcore/init"
    const val weatherCities = "https://e.weather.com.cn/city/citysearch.shtml"

    // Public city IDs linked by https://www.weather.com.cn/forecast/index.shtml
    private val cities = mapOf(
        "北京" to "101010100", "上海" to "101020100", "深圳" to "101280601", "杭州" to "101210101",
        "南京" to "101190101", "天津" to "101030100", "成都" to "101270101", "重庆" to "101040100",
        "西安" to "101110101", "广州" to "101280101", "青岛" to "101120201", "武汉" to "101200101",
        "石家庄" to "101090101", "太原" to "101100101", "呼和浩特" to "101080101", "保定" to "101090201",
        "大同" to "101100201", "包头" to "101080201", "承德" to "101090402", "晋中" to "101100401",
        "通辽" to "101080501", "秦皇岛" to "101091101", "哈尔滨" to "101050101", "长春" to "101060101",
        "沈阳" to "101070101", "齐齐哈尔" to "101050201", "吉林" to "101060201", "大连" to "101070201",
        "牡丹江" to "101050301", "延吉" to "101060301", "鞍山" to "101070301", "绥化" to "101050501",
        "白城" to "101060601", "葫芦岛" to "101071401", "南宁" to "101300101", "海口" to "101310101",
        "香港" to "101320101", "澳门" to "101330101", "桂林" to "101300501", "三亚" to "101310201",
        "珠海" to "101280701", "中山" to "101281701", "百色" to "101301001", "万宁" to "101310215",
        "兰州" to "101160101", "西宁" to "101150101", "银川" to "101170101", "乌鲁木齐" to "101130101",
        "延安" to "101110300", "宝鸡" to "101110901", "天水" to "101160901", "吴忠" to "101170301",
        "吐鲁番" to "101130501", "酒泉" to "101160801", "贵阳" to "101260101", "昆明" to "101290101",
        "拉萨" to "101140101", "绵阳" to "101270401", "遵义" to "101260201", "大理" to "101290201",
        "乐山" to "101271401", "六盘水" to "101260801", "丽江" to "101291401", "福州" to "101230101",
        "合肥" to "101220101", "南昌" to "101240101", "济南" to "101120101", "嘉兴" to "101210301",
        "宁波" to "101210401", "苏州" to "101190401", "厦门" to "101230201", "台北" to "101340101",
        "郑州" to "101180101", "长沙" to "101250101", "安阳" to "101180201", "襄阳" to "101200201",
        "湘潭" to "101250201", "株洲" to "101250301", "许昌" to "101180401", "常德" to "101250601",
        "张家界" to "101251101", "孝感" to "101200401", "荆门" to "101201401"
    )

    fun forecast(city: String): String? = cities[city.trim().removeSuffix("市")]?.let {
        "https://www.weather.com.cn/weather/$it.shtml"
    }

    fun valid(name: String): Boolean = name.trim().length in 1..100 && name.none {
        it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }

    private fun param(value: String): String {
        require(valid(value))
        return URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")
    }

    // https://developer.amap.com/api/uri-api/guide/search/search
    fun place(destination: String) = "https://uri.amap.com/search?keyword=" + param(destination) +
        "&view=map&src=pangdu&callnative=1"

    // https://lbsyun.baidu.com/docs/webapi?title=mapadjustment/uri/web
    fun route(origin: String, destination: String, mode: TravelMode, native: Boolean): String {
        require(origin.trim() != destination.trim())
        val root = if (native) "baidumap://map/direction?" else "https://api.map.baidu.com/direction?output=html&"
        return root + "origin=" + param(origin) + "&destination=" + param(destination) +
            "&mode=" + mode.mode + "&src=andr.pangdu.life"
    }
}
