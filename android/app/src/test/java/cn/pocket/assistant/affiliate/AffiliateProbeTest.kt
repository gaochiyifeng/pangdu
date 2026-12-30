package cn.pocket.assistant.affiliate

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AffiliateProbeTest {

    private val taobaoCreds = mapOf("appKey" to "12345678", "appSecret" to "testsecret", "pid" to "mm_1_2_345")
    private val fixedNow = 1794880800000L // 2026-11-17 10:00:00 +08:00

    @Test
    fun buildsSignedTaobaoProbe() {
        val probe = AffiliateProbes.build(AffiliatePlatform.TAOBAO, taobaoCreds, fixedNow)!!
        assertEquals("https://gw.api.taobao.com/router/rest", probe.url)
        assertEquals("taobao.tbk.dg.material.optional", probe.params["method"])
        assertEquals("2026-11-17 10:00:00", probe.params["timestamp"])
        assertEquals("345", probe.params["adzone_id"])
        assertEquals(32, probe.params["sign"]!!.length)
    }

    @Test
    fun buildsJdAndPddProbes() {
        val jd = AffiliateProbes.build(
            AffiliatePlatform.JD,
            mapOf("appKey" to "jdkey", "appSecret" to "jdsecret", "unionId" to "100", "positionId" to "200"),
            fixedNow
        )!!
        assertTrue(jd.params.containsKey("param_json"))
        assertEquals(32, jd.params["sign"]!!.length)

        val pdd = AffiliateProbes.build(
            AffiliatePlatform.PDD,
            mapOf("clientId" to "c", "clientSecret" to "s", "pid" to "p"),
            fixedNow
        )!!
        assertEquals("1794880800", pdd.params["timestamp"])
        assertEquals(32, pdd.params["sign"]!!.length)
    }

    @Test
    fun unsignedPlatformsSkipSignature() {
        val amap = AffiliateProbes.build(AffiliatePlatform.AMAP, mapOf("key" to "k"))!!
        assertNull(amap.params["sign"])
        assertEquals("北京市", amap.params["address"])

        val weather = AffiliateProbes.build(
            AffiliatePlatform.QWEATHER,
            mapOf("key" to "k", "host" to "abc.re.qweatherapi.com")
        )!!
        assertEquals("https://abc.re.qweatherapi.com/v7/weather/now", weather.url)
    }

    @Test
    fun missingFieldsYieldNoProbe() {
        assertNull(AffiliateProbes.build(AffiliatePlatform.TAOBAO, mapOf("appKey" to "only-key")))
        val outcome = AffiliateProbeRunner.probe(AffiliatePlatform.TAOBAO, mapOf("appKey" to "only-key"))
        assertFalse(outcome.ok)
        assertTrue(outcome.message.contains("AppSecret"))
    }

    @Test
    fun interpretsSuccessAndErrorEnvelopes() {
        assertTrue(
            AffiliateProbes.interpret(
                AffiliatePlatform.TAOBAO, 200, """{"tbk_dg_material_optional_response":{"result_list":{}}}"""
            ).ok
        )
        val taoError = AffiliateProbes.interpret(
            AffiliatePlatform.TAOBAO, 200, """{"error_response":{"code":15,"msg":"Remote service error","sub_msg":"签名错误"}}"""
        )
        assertFalse(taoError.ok)
        assertTrue(taoError.message.contains("签名错误"))

        assertTrue(
            AffiliateProbes.interpret(
                AffiliatePlatform.JD, 200, """{"jd_union_open_goods_query_responce":{"code":"0"}}"""
            ).ok
        )
        assertFalse(AffiliateProbes.interpret(AffiliatePlatform.JD, 200, """{"code":"1001","message":"app_key无效"}""").ok)

        assertTrue(
            AffiliateProbes.interpret(
                AffiliatePlatform.PDD, 200, """{"goods_search_response":{"goods_list":[]}}"""
            ).ok
        )
        assertTrue(
            AffiliateProbes.interpret(
                AffiliatePlatform.PDD, 200, """{"error_response":{"error_code":10001,"error_msg":"client_id错误"}}"""
            ).message.contains("client_id错误")
        )

        val amapOk = AffiliateProbes.interpret(
            AffiliatePlatform.AMAP, 200,
            """{"status":"1","geocodes":[{"formatted_address":"北京市"}]}"""
        )
        assertTrue(amapOk.ok)
        assertTrue(amapOk.message.contains("北京市"))
        assertFalse(AffiliateProbes.interpret(AffiliatePlatform.AMAP, 200, """{"status":"0","info":"INVALID_USER_KEY","infocode":"10001"}""").ok)

        val weatherOk = AffiliateProbes.interpret(
            AffiliatePlatform.QWEATHER, 200, """{"code":"200","now":{"temp":"5","text":"晴"}}"""
        )
        assertTrue(weatherOk.ok)
        assertTrue(weatherOk.message.contains("5℃"))
        assertTrue(
            AffiliateProbes.interpret(AffiliatePlatform.QWEATHER, 200, """{"code":"401"}""").message.contains("Key 无效")
        )

        assertFalse(AffiliateProbes.interpret(AffiliatePlatform.AMAP, 500, "oops").ok)
    }

    @Test
    fun executesProbeAgainstServer() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"status":"1","geocodes":[{"formatted_address":"北京市朝阳区"}]}""")
            )
            val probe = Probe(server.url("/geo").toString(), mapOf("key" to "k", "address" to "北京市"))
            val (code, body) = AffiliateProbeRunner.execute(probe)
            assertEquals(200, code)
            assertTrue(body.contains("朝阳"))
            val recorded = server.takeRequest()
            assertTrue(recorded.path!!.contains("address=%E5%8C%97%E4%BA%AC%E5%B8%82"))
        }
    }

    @Test
    fun credentialCodecRoundTripsAndValidates() {
        val raw = AffiliateCredentials.encode(mapOf("taobao" to taobaoCreds))
        val decoded = AffiliateCredentials.decode(raw)
        assertEquals("testsecret", decoded["taobao"]?.get("appSecret"))
        assertTrue(AffiliateCredentials.isReady(AffiliatePlatform.TAOBAO, decoded["taobao"]))
        assertFalse(AffiliateCredentials.isReady(AffiliatePlatform.TAOBAO, mapOf("appKey" to "x")))
        assertEquals(
            listOf("AppSecret", "推广位 PID"),
            AffiliateCredentials.missingFields(AffiliatePlatform.TAOBAO, mapOf("appKey" to "x")).map { it.label }
        )
        assertNotNull(AffiliatePlatform.fromId("amap"))
    }
}
