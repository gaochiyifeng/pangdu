package cn.pocket.assistant.affiliate

import java.security.MessageDigest

/**
 * T09-02: one signer per affiliate platform. All three use the same documented shape —
 * sort params by key, drop `sign` and empty values, concat `key+value`, wrap with the secret,
 * MD5, then hex uppercase — but each platform keeps its own class so a platform-specific
 * quirk can be fixed without touching the others.
 *
 * Docs:
 * - 淘宝 TOP: https://open.taobao.com/doc.htm (签名算法 md5(secret+paramStr+secret))
 * - 京东联盟: https://union.jd.com/openplatform (md5(appSecret+paramStr+appSecret)，32 位大写)
 * - 多多进宝: https://jinbao.pinduoduo.com/open.html (md5(client_secret+paramStr+client_secret))
 */
interface AffiliateSigner {
    val platformId: String
    fun sign(params: Map<String, String>, secret: String): String
}

object AffiliateSign {
    /** Sorted `key+value` concatenation, excluding `sign` and empty values. */
    fun canonical(params: Map<String, String>): String =
        params.entries
            .filter { it.key != "sign" && it.value.isNotEmpty() }
            .sortedBy { it.key }
            .joinToString("") { it.key + it.value }

    fun md5Upper(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02X".format(it) }
    }

    /** md5(secret + canonical + secret), uppercase — shared by TOP / JD / PDD. */
    fun secretWrapped(params: Map<String, String>, secret: String): String =
        md5Upper(secret + canonical(params) + secret)
}

object TopSigner : AffiliateSigner {
    override val platformId = AffiliatePlatform.TAOBAO.id

    /** `sign_method=md5` variant: md5(appSecret + sortedParams + appSecret), hex uppercase. */
    override fun sign(params: Map<String, String>, secret: String): String {
        require(secret.isNotBlank()) { "缺少 AppSecret" }
        return AffiliateSign.secretWrapped(params, secret)
    }
}

object JdUnionSigner : AffiliateSigner {
    override val platformId = AffiliatePlatform.JD.id

    /** Includes `param_json` verbatim; the JSON body must be byte-identical to what is sent. */
    override fun sign(params: Map<String, String>, secret: String): String {
        require(secret.isNotBlank()) { "缺少 AppSecret" }
        return AffiliateSign.secretWrapped(params, secret)
    }
}

object PddSigner : AffiliateSigner {
    override val platformId = AffiliatePlatform.PDD.id

    /** Same shape as TOP; 拼多多要求 sign 在参数里传大写十六进制。 */
    override fun sign(params: Map<String, String>, secret: String): String {
        require(secret.isNotBlank()) { "缺少 client_secret" }
        return AffiliateSign.secretWrapped(params, secret)
    }
}

object AffiliateSigners {
    private val all = listOf(TopSigner, JdUnionSigner, PddSigner)
    fun forPlatform(id: String): AffiliateSigner? = all.firstOrNull { it.platformId == id }
}
