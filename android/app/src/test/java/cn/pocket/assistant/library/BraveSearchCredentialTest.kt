package cn.pocket.assistant.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class BraveSearchCredentialTest {
    @Test
    fun credentialCodecRoundTripsOnlyTheBraveKey() {
        val encoded = BraveSearchCredentialCodec.encode("brave-secret")
        assertEquals("brave-secret", BraveSearchCredentialCodec.decode(encoded))
        assertFalse(String(encoded, Charsets.UTF_8).contains("tavily-secret"))
    }

    @Test
    fun searchRequestSendsCredentialOnlyToFixedBraveOrigin() {
        val request = BraveSearchApi.request("weather & forecast", "brave-secret")
        assertEquals("https", request.url.scheme)
        assertEquals("api.search.brave.com", request.url.host)
        assertEquals("weather & forecast", request.url.queryParameter("q"))
        assertEquals("brave-secret", request.header("X-Subscription-Token"))
        assertNull(request.header("Authorization"))
        assertTrue(request.headers.names().contains("X-Subscription-Token"))
    }

    @Test
    fun invalidCredentialsAndRedirectResponsesAreNotReportedAsVerified() {
        assertTrue(BraveSearchApi.validationMessage(BraveSearchResponse(401, emptyList(), false, false)).contains("未接受"))
        assertFalse(BraveSearchApi.validationMessage(BraveSearchResponse(302, emptyList(), false, false)).contains("成功"))
        assertEquals("密钥验证成功。", BraveSearchApi.validationMessage(BraveSearchResponse(200, emptyList(), true, true)))
        assertFalse(BraveSearchApi.validationMessage(BraveSearchResponse(200, emptyList(), true, false)).contains("成功"))
    }

    @Test
    fun parsesCompleteSearchJsonLargerThanTwentyKilobytesAndBoundsModelFields() {
        val description = "摘要".repeat(15_000)
        val json = org.json.JSONObject().put("web", org.json.JSONObject().put("results", org.json.JSONArray().put(
            org.json.JSONObject().put("title", "结果标题").put("url", "https://example.org/article").put("description", description)
        ))).toString()
        assertTrue(json.toByteArray(Charsets.UTF_8).size > 20_000)

        val response = parseBraveSearchResponse(200, json.toResponseBody("application/json".toMediaType()))
        assertTrue(response.validJson)
        assertEquals(1, response.results.size)
        assertEquals("结果标题", response.results.single().title)
        assertEquals("https://example.org/article", response.results.single().url)
        assertEquals(500, response.results.single().description.length)
    }

    @Test
    fun rejectsOversizedResponsesAndDoesNotExposeErrorBodies() {
        val oversized = "x".repeat(2 * 1024 * 1024 + 1).toResponseBody("application/json".toMediaType())
        assertTrue(runCatching { parseBraveSearchResponse(200, oversized) }.isFailure)

        val secretError = "provider-private-error-body".toResponseBody("text/plain".toMediaType())
        val error = parseBraveSearchResponse(401, secretError)
        assertTrue(error.results.isEmpty())
        assertFalse(BraveSearchApi.validationMessage(error).contains("provider-private-error-body"))
    }

    @Test
    fun braveCredentialIsNotForwardedAcrossRedirects() {
        val brave = MockWebServer()
        val other = MockWebServer()
        brave.start()
        other.start()
        try {
            brave.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/capture")))
            val request = BraveSearchApi.request("test", "brave-secret").newBuilder().url(brave.url("/search")).build()
            newBraveSearchHttpClient().newCall(request).execute().use { assertEquals(302, it.code) }
            assertEquals("brave-secret", brave.takeRequest().getHeader("X-Subscription-Token"))
            assertEquals(0, other.requestCount)
        } finally {
            brave.shutdown()
            other.shutdown()
        }
    }
}
