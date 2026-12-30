package cn.pocket.assistant.affiliate

import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A read-only probe request used by the "测试连接" button (T09-02). */
data class Probe(
    val url: String,
    val params: Map<String, String>
) {
    fun toUrl(): String {
        if (params.isEmpty()) return url
        val query = params.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }
        return if (url.contains('?')) "$url&$query" else "$url?$query"
    }
}

data class ProbeOutcome(val ok: Boolean, val message: String)

/**
 * T09-02: builds the simplest read-only call for each platform and explains the platform's own
 * error code in Chinese. Pure functions so the request shape and response handling are unit-testable
 * without the network (see AffiliateProbeTest with MockWebServer).
 */
object AffiliateProbes {

    fun build(platform: AffiliatePlatform, creds: Map<String, String>, nowMillis: Long = System.currentTimeMillis()): Probe? {
        fun need(key: String): String? = creds[key]?.trim()?.takeIf { it.isNotEmpty() }
        return when (platform) {
            AffiliatePlatform.TAOBAO -> {
                val appKey = need("appKey") ?: return null
                val secret = need("appSecret") ?: return null
                val adzone = need("pid")?.substringAfterLast('_') ?: return null
                val params = linkedMapOf(
                    "method" to "taobao.tbk.dg.material.optional",
                    "app_key" to appKey,
                    "timestamp" to shanghaiTime(nowMillis),
                    "format" to "json",
                    "v" to "2.0",
                    "sign_method" to "md5",
                    "simplify" to "true",
                    "q" to "牙刷",
                    "adzone_id" to adzone
                )
                params["sign"] = TopSigner.sign(params, secret)
                Probe("https://gw.api.taobao.com/router/rest", params)
            }
            AffiliatePlatform.JD -> {
                val appKey = need("appKey") ?: return null
                val secret = need("appSecret") ?: return null
                val params = linkedMapOf(
                    "method" to "jd.union.open.goods.query",
                    "app_key" to appKey,
                    "timestamp" to shanghaiTime(nowMillis),
                    "format" to "json",
                    "v" to "1.0",
                    "sign_method" to "md5",
                    "param_json" to """{"goodsReqDTO":{"keyword":"牙刷","pageSize":1}}"""
                )
                params["sign"] = JdUnionSigner.sign(params, secret)
                Probe("https://api.jd.com/routerjson", params)
            }
            AffiliatePlatform.PDD -> {
                val clientId = need("clientId") ?: return null
                val secret = need("clientSecret") ?: return null
                val params = linkedMapOf(
                    "type" to "pdd.ddk.goods.search",
                    "client_id" to clientId,
                    "timestamp" to (nowMillis / 1000).toString(),
                    "data_type" to "JSON",
                    "keyword" to "牙刷",
                    "page_size" to "1"
                )
                need("pid")?.let { params["pid"] = it }
                params["sign"] = PddSigner.sign(params, secret)
                Probe("https://gw-api.pinduoduo.com/api/router", params)
            }
            AffiliatePlatform.MEITUAN -> {
                val appKey = need("appKey") ?: return null
                val mediaId = need("mediaId") ?: return null
                // Read-only coupon list auth check; no order is created.
                Probe(
                    "https://media.meituan.com/cps/openapi/coupon/list",
                    linkedMapOf("appKey" to appKey, "mediaId" to mediaId, "page" to "1", "size" to "1")
                )
            }
            AffiliatePlatform.AMAP -> {
                val key = need("key") ?: return null
                Probe("https://restapi.amap.com/v3/geocode/geo", linkedMapOf("key" to key, "address" to "北京市"))
            }
            AffiliatePlatform.QWEATHER -> {
                val key = need("key") ?: return null
                val host = need("host") ?: return null
                Probe(
                    "https://$host/v7/weather/now",
                    linkedMapOf("key" to key, "location" to "101010100")
                )
            }
        }
    }

    /** Maps each platform's own success/error envelope into a short Chinese message. */
    fun interpret(platform: AffiliatePlatform, httpCode: Int, body: String): ProbeOutcome {
        if (httpCode !in 200..299) return ProbeOutcome(false, "HTTP $httpCode，请检查网络或稍后再试")
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return ProbeOutcome(false, "平台返回的不是 JSON，可能是网关错误页")
        return when (platform) {
            AffiliatePlatform.TAOBAO -> {
                json.optJSONObject("error_response")?.let {
                    return ProbeOutcome(false, "淘宝返回 ${it.optString("code")}：${it.optString("sub_msg").ifBlank { it.optString("msg") }}")
                }
                val ok = json.optJSONObject("tbk_dg_material_optional_response")
                if (ok != null) ProbeOutcome(true, "已接通 · 物料搜索返回正常") else ProbeOutcome(false, "返回里没有预期的物料搜索结果")
            }
            AffiliatePlatform.JD -> {
                json.optJSONObject("jd_union_open_goods_query_responce")?.let {
                    val code = it.optString("code", "")
                    if (code == "0") return ProbeOutcome(true, "已接通 · 商品查询返回正常")
                    return ProbeOutcome(false, "京东返回 $code：${it.optString("message")}")
                }
                if (json.has("code")) ProbeOutcome(false, "京东返回 ${json.optString("code")}：${json.optString("message")}")
                else ProbeOutcome(false, "返回里没有预期的商品查询结果")
            }
            AffiliatePlatform.PDD -> {
                json.optJSONObject("error_response")?.let {
                    return ProbeOutcome(false, "拼多多返回 ${it.optString("error_code")}：${it.optString("error_msg")}")
                }
                if (json.has("goods_search_response")) ProbeOutcome(true, "已接通 · 商品搜索返回正常")
                else ProbeOutcome(false, "返回里没有预期的商品搜索结果")
            }
            AffiliatePlatform.MEITUAN -> {
                // 美团联盟没有公开的统一错误包络，按业务码尽力解释。
                val code = json.optString("code", json.optString("status", ""))
                if (code in setOf("0", "200", "ok", "success")) ProbeOutcome(true, "已接通 · 券列表鉴权通过")
                else if (code.isBlank()) ProbeOutcome(false, "美团返回内容无法识别，请核对 AppKey 与媒体 ID")
                else ProbeOutcome(false, "美团返回 $code：${json.optString("msg", json.optString("message", "鉴权未通过"))}")
            }
            AffiliatePlatform.AMAP -> {
                val status = json.optString("status")
                if (status == "1") {
                    val address = json.optJSONArray("geocodes")?.optJSONObject(0)?.optString("formatted_address").orEmpty()
                    ProbeOutcome(true, "已接通 · 北京市 → ${address.ifBlank { "解析成功" }}")
                } else ProbeOutcome(false, "高德返回 ${json.optString("infocode")}：${json.optString("info")}")
            }
            AffiliatePlatform.QWEATHER -> {
                val code = json.optString("code")
                if (code == "200") {
                    val now = json.optJSONObject("now")
                    ProbeOutcome(true, "已接通 · 北京 ${now?.optString("temp") ?: "?"}℃ ${now?.optString("text").orEmpty()}")
                } else ProbeOutcome(false, "和风返回 $code：${qweatherError(code)}")
            }
        }
    }

    private fun qweatherError(code: String) = when (code) {
        "204" -> "该地区暂无数据"
        "400" -> "请求参数错误"
        "401" -> "API Key 无效或未激活"
        "402" -> "超过每日调用次数"
        "403" -> "没有该接口权限，检查订阅"
        "404" -> "查询的地区不存在"
        "429" -> "请求过于频繁"
        else -> "未知错误，请核对 Key 与 API Host"
    }

    private fun shanghaiTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
            .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
            .format(Date(millis))

    /** "未接入，去设置" hint used by feature entries when a platform has no key yet (T09-02). */
    fun gateHint(platform: AffiliatePlatform): String =
        "${platform.title}未接入，去设置 → 接口接入"
}
