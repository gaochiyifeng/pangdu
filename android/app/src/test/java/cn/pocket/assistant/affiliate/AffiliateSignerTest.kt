package cn.pocket.assistant.affiliate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AffiliateSignerTest {

    // Golden vectors computed from the documented algorithm (md5(secret+paramStr+secret), hex upper)
    // with an independent MD5 implementation, so a refactor can't silently change the byte stream.
    private val topParams = mapOf(
        "app_key" to "12345678",
        "method" to "taobao.tbk.dg.material.optional",
        "timestamp" to "2026-11-17 10:00:00",
        "q" to "牙刷",
        "adzone_id" to "123456",
        "format" to "json",
        "sign_method" to "md5",
        "v" to "2.0"
    )

    @Test
    fun topSignerMatchesDocumentedVector() {
        assertEquals("073B0918912E63969DDBA4C749090728", TopSigner.sign(topParams, "testsecret"))
    }

    @Test
    fun jdSignerMatchesDocumentedVector() {
        val params = mapOf(
            "app_key" to "jdkey",
            "method" to "jd.union.open.goods.query",
            "timestamp" to "2026-11-17 10:00:00",
            "param_json" to """{"goodsReqDTO":{"keyword":"牙刷","pageSize":1}}""",
            "format" to "json",
            "v" to "1.0",
            "sign_method" to "md5"
        )
        assertEquals("0F4CEDB8AF60AE2333877BE1BC7997AC", JdUnionSigner.sign(params, "jdsecret"))
    }

    @Test
    fun pddSignerMatchesDocumentedVector() {
        val params = mapOf(
            "client_id" to "pddclient",
            "type" to "pdd.ddk.goods.search",
            "timestamp" to "1763350000",
            "keyword" to "牙刷",
            "data_type" to "JSON"
        )
        assertEquals("9BCE68579B18497E235B2A3B8C48D805", PddSigner.sign(params, "pddsecret"))
    }

    @Test
    fun canonicalIsOrderIndependentAndSkipsSignAndBlanks() {
        val a = mapOf("b" to "2", "a" to "1", "sign" to "old", "empty" to "")
        val b = mapOf("empty" to "", "a" to "1", "b" to "2", "sign" to "another")
        assertEquals("a1b2", AffiliateSign.canonical(a))
        assertEquals(AffiliateSign.canonical(a), AffiliateSign.canonical(b))
        assertEquals(TopSigner.sign(a, "s"), TopSigner.sign(b, "s"))
    }

    @Test
    fun signatureChangesWithSecretAndIsUppercase32() {
        val sig = TopSigner.sign(topParams, "secret-a")
        assertEquals(32, sig.length)
        assertEquals(sig.uppercase(), sig)
        assertNotEquals(sig, TopSigner.sign(topParams, "secret-b"))
        assertTrue(sig.matches(Regex("[0-9A-F]{32}")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankSecretIsRejected() {
        TopSigner.sign(topParams, "  ")
    }

    @Test
    fun registryResolvesEachPlatform() {
        assertEquals(TopSigner, AffiliateSigners.forPlatform("taobao"))
        assertEquals(JdUnionSigner, AffiliateSigners.forPlatform("jd"))
        assertEquals(PddSigner, AffiliateSigners.forPlatform("pdd"))
        assertEquals(null, AffiliateSigners.forPlatform("amap"))
    }
}
