package cn.pocket.assistant.affiliate

/**
 * T09-02: the six third-party platforms the user can connect with their own keys.
 * Every field name follows the official console wording; no default key is ever shipped.
 */
data class AffiliateField(
    val key: String,
    val label: String,
    val secret: Boolean = false,
    val hint: String = ""
)

enum class AffiliatePlatform(
    val id: String,
    val title: String,
    val purpose: String,
    val fallback: String,
    val docsUrl: String,
    val howTo: List<String>,
    val fields: List<AffiliateField>
) {
    TAOBAO(
        "taobao", "淘宝联盟",
        "淘宝、天猫商品查券，淘宝闪购（饿了么）外卖红包", "淘宝只读屏",
        "https://open.taobao.com/doc.htm",
        listOf(
            "用淘宝账号登录淘宝联盟 pub.alimama.com，完成媒体备案。",
            "在「推广管理 → 推广位」新建推广位，记下形如 mm_123_456_789 的 PID。",
            "到 open.taobao.com 控制台创建应用，拿到 AppKey 与 AppSecret（AppSecret 只显示一次）。",
            "把三项填进下面，点「测试连接」会调一次物料搜索（关键词：牙刷）。"
        ),
        listOf(
            AffiliateField("appKey", "AppKey"),
            AffiliateField("appSecret", "AppSecret", secret = true),
            AffiliateField("pid", "推广位 PID", hint = "mm_xxx_xxx_xxx")
        )
    ),
    JD(
        "jd", "京东联盟",
        "京东商品查券", "京东只读屏",
        "https://union.jd.com/openplatform",
        listOf(
            "用京东账号登录 union.jd.com，完成实名与媒体备案。",
            "在「推广管理 → 推广位管理」创建推广位，记下推广位 ID 与联盟 ID（unionId）。",
            "在「开放平台 → 应用管理」创建应用，拿到 AppKey 与 AppSecret。",
            "点「测试连接」会调一次关键词商品查询（关键词：牙刷）。"
        ),
        listOf(
            AffiliateField("appKey", "AppKey"),
            AffiliateField("appSecret", "AppSecret", secret = true),
            AffiliateField("unionId", "联盟 ID（unionId）"),
            AffiliateField("positionId", "推广位 ID")
        )
    ),
    PDD(
        "pdd", "多多进宝",
        "拼多多商品查券", "拼多多只读屏",
        "https://jinbao.pinduoduo.com/open.html",
        listOf(
            "用拼多多账号登录 jinbao.pinduoduo.com，完成推广者认证。",
            "在「推广管理 → 推广位」创建推广位，记下 PID。",
            "在「开发者中心 → 应用管理」创建应用，拿到 client_id 与 client_secret。",
            "点「测试连接」会调一次商品搜索（关键词：牙刷）。"
        ),
        listOf(
            AffiliateField("clientId", "client_id"),
            AffiliateField("clientSecret", "client_secret", secret = true),
            AffiliateField("pid", "推广位 PID")
        )
    ),
    MEITUAN(
        "meituan", "美团联盟",
        "美团外卖券", "外卖不查券，只读屏",
        "https://union.meituan.com",
        listOf(
            "用美团账号登录 union.meituan.com，完成媒体入驻。",
            "在「推广管理」创建推广位，记下媒体 ID 与推广位 ID。",
            "在「开发者中心」申请应用，拿到 AppKey 与 AppSecret。",
            "点「测试连接」会校验一次券列表接口的鉴权（不产生订单）。"
        ),
        listOf(
            AffiliateField("appKey", "AppKey"),
            AffiliateField("appSecret", "AppSecret", secret = true),
            AffiliateField("mediaId", "媒体 ID"),
            AffiliateField("positionId", "推广位 ID")
        )
    ),
    AMAP(
        "amap", "高德开放平台",
        "路线、公交、地理编码", "出行助手只给「在高德打开」",
        "https://lbs.amap.com/api/webservice/create-project-and-key",
        listOf(
            "登录 lbs.amap.com 控制台，完成开发者认证。",
            "「应用管理 → 我的应用 → 创建新应用」，类型选「出行」。",
            "为应用添加 Key，服务平台选「Web 服务」，把 Key 填进来。",
            "点「测试连接」会解析一次「北京市」。"
        ),
        listOf(AffiliateField("key", "Web 服务 Key", secret = true))
    ),
    QWEATHER(
        "qweather", "和风天气",
        "天气", "不显示天气",
        "https://dev.qweather.com/docs/configuration/api-host/",
        listOf(
            "登录 console.qweather.com，创建项目并生成 API Key（推荐用 API Host）。",
            "在「设置 → API Host」复制你的专属域名，形如 abcxyz.re.qweatherapi.com。",
            "把 Key 和 API Host 一起填进来，点「测试连接」会查一次北京实时天气。"
        ),
        listOf(
            AffiliateField("key", "API Key", secret = true),
            AffiliateField("host", "API Host", hint = "abcxyz.re.qweatherapi.com")
        )
    );

    val credentialKeys: List<String> get() = fields.map { it.key }

    companion object {
        fun fromId(id: String): AffiliatePlatform? = entries.firstOrNull { it.id == id }
    }
}
