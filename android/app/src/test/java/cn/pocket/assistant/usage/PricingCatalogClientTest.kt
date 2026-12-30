package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class PricingCatalogClientTest {
    private fun server() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun MockWebServer.localUrl(path: String) = url(path).newBuilder().host("127.0.0.1").build()
    private fun connection(base: String) = Connection("relay", "custom", "Test", base, "fake-private-key", Protocol.RESPONSES)
    private val plaza = """{"code":0,"data":{"groups":[{"id":1,"name":"公开组","rate_multiplier":0.5,"models":[{"name":"example-model","pricing":{"billing_mode":"token","input_price":0.000003,"output_price":0.000015,"cache_read_price":0,"cache_write_price":0,"intervals":[]}}]}]}}"""
    private val reference = """{"example-model":{"input_cost_per_token":0.000003,"output_cost_per_token":0.000015}}"""

    @Test fun upstreamFetchUsesOriginRootAndNeverSendsChatCredentials() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(plaza))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            val result = client.fetchUpstream(connection(server.localUrl("/proxy/v1/").toString()), setOf("example-model"))
            assertEquals(1, result.groups.size)
            val request = server.takeRequest()
            assertEquals("/api/v1/model-plaza", request.path)
            assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("x-api-key")); assertNull(request.getHeader("Cookie"))
            assertFalse(request.toString().contains("fake-private-key"))
        }
    }

    @Test fun referenceUsesPublicEndpointAndRecordsHeaderDateSeparately() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(reference).setHeader("Last-Modified", "Fri, 06 Nov 2026 12:00:00 GMT"))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            val result = client.fetchReference(connection("https://unrelated.test/v1"), setOf("example-model"))
            val rule = result.groups.single().rules.single()
            assertEquals("litellm", rule.sourceKind); assertNotNull(rule.sourceUpdatedAt); assertTrue(rule.importedAt > 0)
            assertTrue(rule.sourceLabel.contains("参考价"))
            val request = server.takeRequest()
            assertEquals("/reference.json", request.path); assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("x-api-key"))
        }
    }

    @Test fun redirectIsNotFollowed() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.localUrl("/other")))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            try { client.fetchUpstream(connection(server.localUrl("/").toString()), setOf("example-model")); fail("redirect") }
            catch (e: PricingCatalogException) { assertTrue(e.message!!.contains("重定向")) }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun unauthorizedBodyIsNotEchoedAndApiKeyIsNotRetriedAsJwt() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("fake-private-key response"))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            try { client.fetchUpstream(connection(server.localUrl("/").toString()), setOf("example-model")); fail("401") }
            catch (e: PricingCatalogException) { assertTrue(e.message!!.contains("面板")); assertFalse(e.message!!.contains("fake-private-key")) }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun declaredOrChunkedOversizeIsRejected() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Length", PricingCatalogParser.MAX_BYTES + 1))
            server.enqueue(MockResponse().setChunkedBody(" ".repeat(PricingCatalogParser.MAX_BYTES + 1), 4096))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            repeat(2) {
                try { client.fetchUpstream(connection(server.localUrl("/").toString()), setOf("example-model")); fail("limit") }
                catch (e: PricingCatalogException) { assertTrue(e.message!!.contains("8 MiB")) }
            }
        }
    }

    @Test fun cancellationStopsAwaitingAStalledRequest() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            val pending = async { client.fetchUpstream(connection(server.localUrl("/").toString()), setOf("example-model")) }
            delay(100)
            pending.cancel()
            try { pending.await(); fail("cancel") } catch (_: CancellationException) { }
            assertTrue(pending.isCancelled)
        }
    }

    @Test fun productionUrlRejectsHttpCredentialsQueryAndFragments() {
        val client = PricingCatalogClient()
        for (url in listOf("http://example.test/v1", "https://u:p@example.test/v1", "https://example.test/v1?key=secret", "https://example.test/v1#key")) {
            try { client.modelPlazaUrl(url); fail("url validation") }
            catch (e: PricingCatalogException) { assertFalse(e.message.orEmpty().contains("secret")) }
        }
        assertEquals("https://example.test:8443/api/v1/model-plaza", client.modelPlazaUrl("https://example.test:8443/nested/v1/responses").toString())
    }

    @Test fun successfulNonPlazaResponseCannotMasqueradeAsSitePrices() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setBody(reference))
            val client = PricingCatalogClient.loopbackForTests(server.localUrl("/"))
            try { client.fetchUpstream(connection(server.localUrl("/").toString()), setOf("example-model")); fail("shape") }
            catch (e: PricingCatalogException) { assertTrue(e.message!!.contains("不是 sub2api")) }
        }
    }
}
