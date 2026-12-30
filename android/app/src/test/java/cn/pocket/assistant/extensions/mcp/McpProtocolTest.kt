package cn.pocket.assistant.extensions.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun mcpTestTool(name: String = "write_note", description: String = "Write one note"): JSONObject =
    JSONObject().put("name", name).put("description", description)
        .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject().put("text", JSONObject().put("type", "string"))))

internal fun mcpResponse(request: JSONObject, result: JSONObject): MockResponse = MockResponse()
    .setHeader("Content-Type", "application/json")
    .setBody(JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString())

/** Local-only server; every response echoes the actual request ID. */
internal class McpTestServer : AutoCloseable {
    val server = MockWebServer()
    val messages = CopyOnWriteArrayList<JSONObject>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var tools = listOf(mcpTestTool())
    @Volatile var protocol = "2025-11-25"
    @Volatile var customize: ((JSONObject) -> MockResponse?)? = null
    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val message = JSONObject(request.body.clone().readUtf8())
                messages += message; requests += request
                customize?.invoke(message)?.let { return it }
                return when (message.optString("method")) {
                    "initialize" -> mcpResponse(message, JSONObject().put("protocolVersion", protocol)
                        .put("capabilities", JSONObject().put("tools", JSONObject())))
                        .setHeader("Mcp-Session-Id", "test-session")
                    "tools/list" -> mcpResponse(message, JSONObject().put("tools", JSONArray(tools)))
                    "tools/call" -> mcpResponse(message, JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "saved"))))
                    else -> MockResponse().setResponseCode(202)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }
    val url: String get() = server.url("/mcp").newBuilder().host("127.0.0.1").build().toString()
    fun config(token: String = "fixture-token") = McpServer(name = "Local fixture", url = url, token = token, allowLocalHttp = true)
    fun count(method: String) = messages.count { it.optString("method") == method }
    override fun close() = server.close()
}

class McpProtocolTest {
    @Test fun handshakePaginationAndToolRequestUseNegotiatedHeaders() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.protocol = "2025-06-18"
            fixture.customize = { request ->
                if (request.optString("method") == "tools/list") {
                    val second = request.getJSONObject("params").optString("cursor") == "page-two"
                    mcpResponse(request, JSONObject().put("tools", JSONArray().put(mcpTestTool(if (second) "second" else "first")))
                        .apply { if (!second) put("nextCursor", "page-two") })
                } else null
            }
            val client = McpHttpClient(fixture.config())
            try {
                val discovery = client.discover()
                assertEquals(listOf("first", "second"), discovery.tools.map { it.name })
                val response = client.callTool("first", JSONObject().put("text", "hello"), "task-a") { it() }
                assertEquals("saved", response.getJSONArray("content").getJSONObject(0).getString("text"))
                assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"), fixture.messages.map { it.getString("method") })
                fixture.requests.forEach { request ->
                    assertEquals("POST", request.method)
                    assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
                    assertEquals("application/json, text/event-stream", request.getHeader("Accept"))
                }
                assertNull(fixture.requests.first().getHeader("Mcp-Session-Id"))
                assertNull(fixture.requests.first().getHeader("MCP-Protocol-Version"))
                fixture.requests.drop(1).forEach { request ->
                    assertEquals("test-session", request.getHeader("Mcp-Session-Id"))
                    assertEquals("2025-06-18", request.getHeader("MCP-Protocol-Version"))
                }
                val params = fixture.messages.last().getJSONObject("params")
                assertEquals("first", params.getString("name"))
                assertEquals("hello", params.getJSONObject("arguments").getString("text"))
            } finally { client.close() }
        }
    }

    @Test fun unsupportedVersionStopsBeforeInitializedOrTools() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.protocol = "2026-07-28"
            val client = McpHttpClient(fixture.config())
            try {
                assertEquals("unsupported_version", (runCatching { client.discover() }.exceptionOrNull() as McpException).code)
                assertEquals(listOf("initialize"), fixture.messages.map { it.getString("method") })
            } finally { client.close() }
        }
    }

    @Test fun repeatedCursorAndDuplicateToolNamesAreRejected() = runBlocking {
        for (duplicateNames in listOf(false, true)) McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/list") {
                mcpResponse(request, JSONObject().put("tools", if (duplicateNames) JSONArray().put(mcpTestTool()).put(mcpTestTool()) else JSONArray())
                    .apply { if (!duplicateNames) put("nextCursor", "same-cursor") })
            } else null }
            val client = McpHttpClient(fixture.config())
            try {
                val failure = runCatching { client.discover() }.exceptionOrNull() as McpException
                assertEquals(if (duplicateNames) "duplicate_tool" else "invalid_cursor", failure.code)
                assertTrue(fixture.count("tools/list") <= 2)
            } finally { client.close() }
        }
    }

    @Test fun redirectCannotForwardBearerToAnotherHost() = runBlocking {
        McpTestServer().use { fixture -> McpTestServer().use { destination ->
            fixture.customize = { MockResponse().setResponseCode(307).setHeader("Location", destination.url) }
            val client = McpHttpClient(fixture.config())
            try {
                assertEquals("redirect_blocked", (runCatching { client.discover() }.exceptionOrNull() as McpException).code)
                assertEquals(1, fixture.server.requestCount)
                assertEquals(0, destination.server.requestCount)
            } finally { client.close() }
        } }
    }

    @Test fun retryAfterZeroDoesNotRepeatToolPost() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") MockResponse().setResponseCode(503).setHeader("Retry-After", "0") else null }
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                val failure = runCatching { client.callTool("write_note", JSONObject(), "task") { it() } }.exceptionOrNull() as McpException
                assertTrue(failure.outcomeUnknown)
                assertEquals(1, fixture.count("tools/call"))
            } finally { client.close() }
        }
    }

    @Test fun expiredSessionNeverReinitializesOrReplaysToolWithinCall() = runBlocking {
        McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") MockResponse().setResponseCode(404) else null }
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                assertEquals("session_expired", (runCatching { client.callTool("write_note", JSONObject(), "task") { it() } }.exceptionOrNull() as McpException).code)
                assertEquals(1, fixture.count("initialize"))
                assertEquals(1, fixture.count("tools/call"))
                assertEquals("session_not_ready", (runCatching { client.callTool("write_note", JSONObject(), "task") { it() } }.exceptionOrNull() as McpException).code)
                assertEquals(1, fixture.count("tools/call"))
            } finally { client.close() }
        }
    }

    @Test fun oversizedOrInterruptedReplyIsUnknownAndNeverReplayed() = runBlocking {
        for (oversized in listOf(true, false)) McpTestServer().use { fixture ->
            fixture.customize = { request -> if (request.optString("method") == "tools/call") {
                if (oversized) MockResponse().setHeader("Content-Type", "application/json").setBody("x".repeat(McpLimits.MAX_WIRE_BYTES + 1))
                else mcpResponse(request, JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "x".repeat(100_000)))))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            } else null }
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                val failure = runCatching { client.callTool("write_note", JSONObject(), "task") { it() } }.exceptionOrNull() as McpException
                assertTrue(failure.outcomeUnknown)
                assertEquals(1, fixture.count("tools/call"))
            } finally { client.close() }
        }
    }

    @Test fun sseSupportsCommentsMultilineDataAndIgnoresEmptyPrimingEvents() {
        val seen = mutableListOf<JSONObject>()
        val stream = ": comment\r\nid: prime\r\ndata:\r\n\r\n" +
            "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":\"response-1\",\ndata: \"result\":{\"content\":[]}}\n\n"
        val response = McpWireParser.sse(Buffer().writeUtf8(stream), "response-1") { seen += it }
        assertEquals(0, response.getJSONObject("result").getJSONArray("content").length())
        assertEquals("notifications/tools/list_changed", seen.single().getString("method"))
    }

    @Test fun sseEndingBeforeResponseCannotBecomeSuccess() {
        val failure = runCatching { McpWireParser.sse(Buffer().writeUtf8(": keepalive\n\n"), "missing") {} }.exceptionOrNull() as McpException
        assertEquals("stream_incomplete", failure.code)
        assertTrue(failure.outcomeUnknown)
        assertEquals("invalid_response", (runCatching { McpWireParser.response(JSONObject("""{"jsonrpc":"2.0","id":"other","result":{}}"""), "wanted") }.exceptionOrNull() as McpException).code)
    }

    @Test fun ssePingIsAnsweredAndCatalogueChangeIsRecorded() = runBlocking {
        McpTestServer().use { fixture ->
            val pingReply = CountDownLatch(1)
            fixture.customize = { request ->
                when {
                    request.optString("method") == "tools/call" -> {
                        val response = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                            .put("result", JSONObject().put("content", JSONArray()))
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                            "data: {\"jsonrpc\":\"2.0\",\"id\":\"ping-from-server\",\"method\":\"ping\"}\n\n" +
                                "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n" +
                                "data: $response\n\n")
                    }
                    request.optString("id") == "ping-from-server" -> { pingReply.countDown(); MockResponse().setResponseCode(202) }
                    else -> null
                }
            }
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                client.callTool("write_note", JSONObject(), "task") { it() }
                assertTrue(client.catalogueChanged)
                assertTrue(pingReply.await(2, TimeUnit.SECONDS))
                assertTrue(fixture.messages.single { it.optString("id") == "ping-from-server" }.has("result"))
            } finally { client.close() }
        }
    }

    @Test fun cancellationBeforeDispatchMakesNoToolRequest() = runBlocking {
        McpTestServer().use { fixture ->
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                val failure = runCatching { client.callTool("write_note", JSONObject(), "task") { throw CancellationException("stopped") } }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertEquals(0, fixture.count("tools/call"))
            } finally { client.close() }
        }
    }

    @Test fun cancellationAbortsAnInFlightToolWithoutReplay() = runBlocking {
        McpTestServer().use { fixture ->
            val received = CountDownLatch(1)
            fixture.customize = { request -> if (request.optString("method") == "tools/call") {
                received.countDown()
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            } else null }
            val client = McpHttpClient(fixture.config())
            try {
                client.discover()
                val pending = async(Dispatchers.Default) { client.callTool("write_note", JSONObject(), "task") { it() } }
                assertTrue(received.await(2, TimeUnit.SECONDS))
                pending.cancelAndJoin()
                assertTrue(pending.isCancelled)
                assertEquals(1, fixture.count("tools/call"))
            } finally { client.close() }
        }
    }
}
