package cn.pocket.assistant.home

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class HomeAssistantClientTest {
    private lateinit var server: MockWebServer
    @Before fun setup() { server = MockWebServer(); server.start() }
    @After fun teardown() { server.shutdown() }
    // Test-only interceptor redirects the already validated HTTPS request to an isolated loopback fixture.
    private fun client(): HomeAssistantClient = HomeAssistantClient(HomeConnection("https://ha.invalid/ha/", "test-token-only"),
        OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build())
    private fun response(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
    private fun action() = HomeAction("switch.test", "switch", "turn_on", JSONObject().put("entity_id", "switch.test"))

    @Test fun authenticatesOnHeaderAndUsesServiceEndpointForControl() = runBlocking {
        server.enqueue(response("{\"message\":\"API running.\"}"))
        server.enqueue(response("[]"))
        val c = client(); c.test(); c.control(action())
        val test = server.takeRequest(1, TimeUnit.SECONDS)!!
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/ha/api/", test.path)
        assertEquals("/ha/api/services/switch/turn_on", request.path)
        assertEquals("POST", request.method)
        assertEquals("Bearer test-token-only", request.getHeader("Authorization"))
        assertFalse(request.path!!.contains("test-token"))
        assertEquals("switch.test", JSONObject(request.body.readUtf8()).getString("entity_id"))
    }
    @Test fun refusesRedirectAndNeverForwardsTokenToRedirectTarget() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/stolen")))
        try { client().test(); fail("redirect must fail") } catch (e: HomeRequestException) { assertTrue(e.message!!.contains("重定向")) }
        assertEquals(1, server.requestCount)
    }
    @Test fun mismatchedEntityIsRejectedInsteadOfReportedAsRequestedDevice() = runBlocking {
        server.enqueue(response("""{"entity_id":"switch.other","state":"on","attributes":{}}"""))
        try { client().entity("switch.test"); fail("must reject") } catch (_: IllegalArgumentException) { }
    }
    @Test fun authenticationErrorsNeverEchoResponseBodyOrToken() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("test-token-only secret diagnostic"))
        try { client().test(); fail("must reject") } catch (e: HomeRequestException) {
            assertFalse(e.message!!.contains("test-token")); assertFalse(e.message!!.contains("diagnostic"))
            assertEquals("HOME_AUTHORIZATION_DENIED", e.resultCode)
            assertFalse(e.outcomeUnknown)
        }
    }
    @Test fun forbiddenControlReportsKnownAuthorizationFailureWithoutRetry() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("private upstream diagnostic"))
        try { client().control(action()); fail("must reject") } catch (e: HomeRequestException) {
            assertEquals("HOME_AUTHORIZATION_DENIED", e.resultCode)
            assertFalse(e.outcomeUnknown)
            assertFalse(e.message!!.contains("private"))
        }
        assertEquals(1, server.requestCount)
    }
    @Test fun serverErrorAfterControlIsUnknownAndNeverAutomaticallyRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        try { client().control(action()); fail("must fail") } catch (e: HomeRequestException) {
            assertEquals("OUTCOME_UNKNOWN", e.resultCode)
            assertTrue(e.outcomeUnknown)
        }
        assertEquals(1, server.requestCount)
    }
    @Test fun missingEntityIsDistinctFromAuthorizationFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        try { client().entity("switch.test"); fail("must fail") } catch (e: HomeRequestException) {
            assertEquals("HOME_NOT_FOUND", e.resultCode)
            assertFalse(e.outcomeUnknown)
        }
    }
    @Test fun mutationNetworkFailureIsUnknownAndNeverRetried() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        try { client().control(action()); fail("must fail") } catch (e: HomeRequestException) { assertTrue(e.outcomeUnknown) }
        assertEquals(1, server.requestCount)
    }
    @Test fun revokedAtAtomicSubmissionPreventsAnyMutationRequest() = runBlocking {
        try { client().control(action()) { _ -> throw IllegalStateException("revoked") }; fail("must reject") }
        catch (_: IllegalStateException) { }
        assertEquals(0, server.requestCount)
    }
    @Test fun coroutineCancellationCancelsThePendingHttpCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch { client().test() }
        val request = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
        assertNotNull(request)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, server.requestCount)
    }
    @Test fun oversizedReadResponseIsRejected() = runBlocking {
        server.enqueue(response("x".repeat(2 * 1024 * 1024 + 1)))
        try { client().entities(); fail("must reject") } catch (e: HomeRequestException) { assertTrue(e.message!!.contains("2 MB")) }
    }
}
