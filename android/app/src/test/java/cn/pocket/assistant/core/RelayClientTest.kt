package cn.pocket.assistant.core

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

class RelayClientTest {
    private lateinit var server: MockWebServer
    private val client = RelayClient(OkHttpClient(), true)
    private fun connection(protocol: Protocol = Protocol.RESPONSES, suffix: String = "/v1/") =
        Connection("test", "vendor", "测试商家", server.url(suffix).toString(), "secret-key", protocol, streaming = false)
    @Before fun setup() { server = MockWebServer(); server.start() }
    @After fun teardown() { server.shutdown() }
    private fun json(body: String, status: Int = 200) = MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)

    @Test fun eachProtocolUsesItsOwnEndpointAndAuthentication() = runBlocking {
        val responses = mapOf(
            Protocol.CHAT_COMPLETIONS to """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""",
            Protocol.RESPONSES to """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""",
            Protocol.ANTHROPIC to """{"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}""",
            Protocol.GEMINI to """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}"""
        )
        responses.forEach { (protocol, response) ->
            server.enqueue(json(response))
            val c = connection(protocol, "/")
            assertEquals("ok", client.complete(c, if (protocol == Protocol.GEMINI) "models/test-model" else "test-model", listOf(Turn("user", "hello"))).text)
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            val path = when (protocol) {
                Protocol.CHAT_COMPLETIONS -> "/v1/chat/completions"
                Protocol.RESPONSES -> "/v1/responses"
                Protocol.ANTHROPIC -> "/v1/messages"
                Protocol.GEMINI -> "/v1beta/models/test-model:generateContent"
            }
            assertEquals(path, request.path)
            when (protocol) {
                Protocol.CHAT_COMPLETIONS, Protocol.RESPONSES -> { assertEquals("Bearer secret-key", request.getHeader("Authorization")); assertNull(request.getHeader("x-api-key")) }
                Protocol.ANTHROPIC -> { assertEquals("secret-key", request.getHeader("x-api-key")); assertEquals("2023-06-01", request.getHeader("anthropic-version")); assertNull(request.getHeader("Authorization")) }
                Protocol.GEMINI -> { assertEquals("secret-key", request.getHeader("x-goog-api-key")); assertNull(request.getHeader("Authorization")) }
            }
            assertFalse(request.path!!.contains("secret-key"))
            assertFalse(JSONObject(request.body.readUtf8()).optBoolean("stream", false))
        }
    }

    @Test fun streamingUsesSseForEveryProtocolAndGeminiStreamingEndpoint() = runBlocking {
        val samples = mapOf(
            Protocol.CHAT_COMPLETIONS to "chat-completions.sse",
            Protocol.RESPONSES to "responses.sse",
            Protocol.ANTHROPIC to "anthropic.sse",
            Protocol.GEMINI to "gemini.sse"
        )
        samples.forEach { (protocol, resource) ->
            val payload = checkNotNull(javaClass.getResource("/sse/$resource")).readText()
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream; charset=utf-8").setBody(payload))
            val deltas = mutableListOf<StreamDelta>()
            val c = connection(protocol, "/").copy(streaming = true)
            val reply = client.complete(c, "test-model", listOf(Turn("user", "hello")), onDelta = { deltas.add(it) })
            assertTrue(reply.text.isNotBlank())
            assertTrue(deltas.any { it is StreamDelta.Text })
            assertTrue(deltas.last() is StreamDelta.Done)
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            val expected = when (protocol) {
                Protocol.CHAT_COMPLETIONS -> "/v1/chat/completions"
                Protocol.RESPONSES -> "/v1/responses"
                Protocol.ANTHROPIC -> "/v1/messages"
                Protocol.GEMINI -> "/v1beta/models/test-model:streamGenerateContent?alt=sse"
            }
            assertEquals(expected, request.path)
            assertEquals("text/event-stream", request.getHeader("Accept"))
            if (protocol != Protocol.GEMINI) assertTrue(JSONObject(request.body.readUtf8()).getBoolean("stream"))
        }
    }

    @Test fun streamingRejectsWrongContentTypeAndEarlyEof() {
        server.enqueue(json("""{"status":"completed","output":[]}"""))
        val wrongType = connection(Protocol.RESPONSES).copy(streaming = true)
        val first = assertThrows(RelayException::class.java) {
            runBlocking { client.complete(wrongType, "test-model", listOf(Turn("user", "hello"))) }
        }
        assertTrue(first.message!!.contains("SSE"))

        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"half\"},\"finish_reason\":null}]}\n\n"))
        val early = connection(Protocol.CHAT_COMPLETIONS).copy(streaming = true)
        val second = assertThrows(RelayException::class.java) {
            runBlocking { client.complete(early, "test-model", listOf(Turn("user", "hello"))) }
        }
        assertTrue(second.message!!.contains("提前结束"))
    }

    @Test fun modelsFollowAnthropicPaginationAndPreserveMerchantIds() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"merchant/custom-model","display_name":"自定义模型"}],"has_more":true,"last_id":"merchant/custom-model"}"""))
        server.enqueue(json("""{"data":[{"id":"merchant/custom-model"},{"id":"second","context_window":200000}],"has_more":false}"""))
        val models = client.listModels(connection(Protocol.ANTHROPIC))
        assertEquals(listOf("merchant/custom-model", "second"), models.map { it.id })
        assertEquals(200000, models[1].contextWindow)
        assertEquals("/v1/models", server.takeRequest().path)
        assertEquals("merchant/custom-model", server.takeRequest().requestUrl!!.queryParameter("after_id"))
    }

    @Test fun geminiModelsUsePageTokenAndDisplayName() = runBlocking {
        server.enqueue(json("""{"models":[{"name":"models/first","displayName":"第一","inputTokenLimit":1000000}],"nextPageToken":"page/2"}"""))
        server.enqueue(json("""{"models":[{"name":"models/second","displayName":"第二"}]}"""))
        val models = client.listModels(connection(Protocol.GEMINI, "/v1beta"))
        assertEquals("models/first", models.first().id)
        assertEquals("第一", models.first().name)
        assertEquals(1000000, models.first().inputTokenLimit)
        assertNull(models.first().contextWindow)
        assertEquals("/v1beta/models", server.takeRequest().path)
        assertEquals("page/2", server.takeRequest().requestUrl!!.queryParameter("pageToken"))
    }

    @Test fun catalogCapabilitiesAreRetainedForTheSelectedModel() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"merchant-model","capabilities":{"vision":true,"tool_calling":true},"supported_reasoning_efforts":["high","ultra"]},{"id":"nested-model","images":true,"tools":false,"metadata":{"capabilities":{"supports_tools":true,"reasoning_levels":["xhigh"]}}}]}"""))
        val c = connection()
        val models = client.listModels(c)
        val model = models.first()
        val resolved = ModelCapabilitiesResolver.resolve(c, model)
        assertEquals(true, resolved.imageInput)
        assertEquals(true, resolved.toolUse)
        assertEquals("ultra", resolved.effortMapping["ultra"])
        val nested = ModelCapabilitiesResolver.resolve(c, models[1])
        assertEquals(true, nested.imageInput)
        assertEquals(false, nested.toolUse)
        assertEquals("xhigh", nested.effortMapping["xhigh"])
    }

    @Test fun catalogToBothOpenAiRequestsPreservesDeclaredMerchantValue() = runBlocking {
        for (protocol in listOf(Protocol.CHAT_COMPLETIONS, Protocol.RESPONSES)) {
            val c = connection(protocol)
            server.enqueue(json("""{"data":[{"id":"gpt-5.5","supportedReasoningEfforts":[{"id":"high","value":"Merchant_HIGH"},{"id":"max","supported":false}]}]}"""))
            val model = client.listModels(c).single()
            server.takeRequest()
            val mapping = ModelCapabilitiesResolver.resolve(c, model).effortMapping
            assertEquals(mapOf("high" to "Merchant_HIGH"), mapping)
            server.enqueue(json(if (protocol == Protocol.RESPONSES)
                """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}"""
                else """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}"""))
            client.complete(c.copy(effortMapping = mapping), model.id, listOf(Turn("user", "hi")), effort = "high")
            val body = JSONObject(server.takeRequest().body.readUtf8())
            if (protocol == Protocol.RESPONSES) {
                assertEquals("Merchant_HIGH", body.getJSONObject("reasoning").getString("effort"))
                assertFalse(body.has("reasoning_effort"))
            } else {
                assertEquals("Merchant_HIGH", body.getString("reasoning_effort"))
                assertFalse(body.has("reasoning"))
            }
        }
    }

    @Test fun topLevelClaudeEffortAndThinkingReachSeparateFields() = runBlocking {
        val c = connection(Protocol.ANTHROPIC)
        server.enqueue(json("""{"data":[{"id":"alias","effort":{"supported":true,"high":{"supported":true},"max":{"supported":false}},"thinking":{"types":{"adaptive":{"supported":true}}}}]}"""))
        val model = client.listModels(c).single()
        server.takeRequest()
        val caps = ModelCapabilitiesResolver.resolve(c, model)
        assertEquals(mapOf("high" to "high"), caps.effortMapping)
        assertEquals(listOf("adaptive"), caps.thinkingModes)
        val configured = c.copy(effortMapping = caps.effortMapping, anthropicThinking = "adaptive")
        assertNull(AnthropicThinking.validate(configured, model, "high"))
        server.enqueue(json("""{"stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}"""))
        client.complete(configured, model.id, listOf(Turn("user", "hi")), effort = "high")
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("high", body.getJSONObject("output_config").getString("effort"))
        assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
        assertFalse(body.getJSONObject("thinking").has("budget_tokens"))
    }

    @Test fun geminiCatalogPreservesLevelCaseAndNumericBudgetWithoutSendingBoth() = runBlocking {
        val c = connection(Protocol.GEMINI, "/v1beta/")
        server.enqueue(json("""{"models":[{"name":"models/alpha","thinkingConfig":{"supportedThinkingLevels":["HIGH"],"thinkingBudgets":[0,2048,-2]}}]}"""))
        val model = client.listModels(c).single()
        server.takeRequest()
        val caps = ModelCapabilitiesResolver.resolve(c, model)
        assertEquals(mapOf("high" to "level:HIGH", "budget:0" to "budget:0", "budget:2048" to "budget:2048"), caps.effortMapping)
        for (id in listOf("high", "budget:0", "budget:2048")) {
            server.enqueue(json("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}"""))
            client.complete(c.copy(effortMapping = caps.effortMapping), model.id, listOf(Turn("user", "hi")), effort = id)
            val body = JSONObject(server.takeRequest().body.readUtf8())
            val thinking = body.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
            assertEquals(1, thinking.length())
            if (id == "high") assertEquals("HIGH", thinking.getString("thinkingLevel"))
            else assertEquals(id.substringAfter(':').toInt(), thinking.get("thinkingBudget"))
        }
    }

    @Test fun duplicateRowsDoNotLosePermissionsDisplayOrOutputLimits() = runBlocking {
        val c = connection(Protocol.ANTHROPIC)
        server.enqueue(json("""{"data":[{"id":"claude-opus-4-6","display_name":"受限","max_output_tokens":3072,"capabilities":{"tools":false,"effort":{"supported":false}}}],"has_more":true,"last_id":"first"}"""))
        server.enqueue(json("""{"data":[{"id":"claude-opus-4-6","capabilities":{"tools":true,"supportsVision":true,"effort":{"supported":true,"max":{"supported":true}}}}]}"""))
        val model = client.listModels(c).single()
        assertEquals("受限", model.name)
        assertEquals(3072, model.outputTokenLimit)
        val caps = ModelCapabilitiesResolver.resolve(c, model)
        assertEquals(false, caps.toolUse)
        assertEquals(true, caps.imageInput)
        assertTrue(caps.effortMapping.isEmpty())
    }

    @Test fun imageRequestUsesStructuredInputAndNeverAnExternalFetch() = runBlocking {
        server.enqueue(json("""{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"一个按钮"}]}]}"""))
        val image = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"
        val reply = client.complete(connection(), "merchant-model", listOf(Turn("user", "查看截图", imageDataUrl = image)))
        assertEquals("一个按钮", reply.text)
        val request = JSONObject(server.takeRequest().body.readUtf8())
        val content = request.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        assertEquals("input_image", content.getJSONObject(1).getString("type"))
        assertEquals(image, content.getJSONObject(1).getString("image_url"))
        assertEquals(1, server.requestCount)
    }

    @Test fun repeatedPaginationFailsWithoutAcceptingPartialList() {
        repeat(2) { server.enqueue(json("""{"data":[{"id":"a"}],"has_more":true,"last_id":"a"}""")) }
        val error = assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection()) } }
        assertTrue(error.message!!.contains("重复"))
        assertEquals(2, server.requestCount)
    }

    @Test fun redirectsAndCrossOriginModelPathsCannotForwardCredentials() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://other.example/models"))
        val redirect = assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection()) } }
        assertEquals(302, redirect.statusCode)
        val crossOrigin = connection().copy(modelsPath = "https://other.example/models")
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(crossOrigin) } }
        assertEquals(1, server.requestCount)
    }

    @Test fun pathNormalizationRetainsCustomPrefixAndDoesNotDuplicateVersion() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"a"}]}"""))
        client.listModels(connection(suffix = "/gateway/v1"))
        assertEquals("/gateway/v1/models", server.takeRequest().path)
        server.enqueue(json("""{"data":[{"id":"a"}]}"""))
        client.listModels(connection(suffix = "/gateway/v1/").copy(modelsPath = "/catalog/models"))
        assertEquals("/catalog/models", server.takeRequest().path)
        server.enqueue(json("""{"data":[{"id":"a"}]}"""))
        client.listModels(connection(suffix = "/gateway/v1///"))
        assertEquals("/gateway/v1/models", server.takeRequest().path)
    }

    @Test fun publicClientRequiresHttpsAndQueryKeysAreRejected() {
        assertThrows(RelayException::class.java) { RelayClient().baseUrl(connection()) }
        listOf("https://relay.invalid/v1https://api.openai.com/v1", "https://relay.invalid/HTTP://other.invalid/v1").forEach { input ->
            val error = assertThrows(RelayException::class.java) { client.baseUrl(connection().copy(baseUrl = input)) }
            assertEquals(DUPLICATE_URL_MESSAGE, error.message)
        }
        assertEquals("/merchant/https-models/", client.baseUrl(connection().copy(baseUrl = "https://relay.invalid/merchant/https-models")).encodedPath)
        assertThrows(RelayException::class.java) { client.baseUrl(connection().copy(baseUrl = server.url("/v1?key=secret").toString())) }
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection().copy(modelsPath = "models?api_key=secret")) } }
        assertThrows(RelayException::class.java) { client.baseUrl(connection().copy(baseUrl = "https://user:password@merchant.example/v1")) }
        assertThrows(RelayException::class.java) { client.baseUrl(connection().copy(baseUrl = "https://merchant.example/v1#fragment")) }
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection().copy(modelsPath = "models#fragment")) } }
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection().copy(modelsPath = "//another.example/models")) } }
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection().copy(modelsPath = "models?API_KEY=secret")) } }
        assertEquals(0, server.requestCount)
    }

    @Test fun safeModelListQueryParametersAreRetainedAcrossPages() = runBlocking {
        server.enqueue(json("""{"data":[{"id":"a"}],"has_more":true,"last_id":"a"}"""))
        server.enqueue(json("""{"data":[{"id":"b"}],"has_more":false}"""))
        client.listModels(connection().copy(modelsPath = "models?limit=50"))
        assertEquals("50", server.takeRequest().requestUrl!!.queryParameter("limit"))
        val second = server.takeRequest()
        assertEquals("50", second.requestUrl!!.queryParameter("limit"))
        assertEquals("a", second.requestUrl!!.queryParameter("after_id"))
        assertNull(second.requestUrl!!.queryParameter("client_version"))
    }

    @Test fun errorNeverEchoesKeyOrUntrustedResponseBodyAndDoesNotRetry() {
        server.enqueue(json("""{"error":{"message":"secret-key should never appear"}}""", 401))
        val error = assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection()) } }
        assertEquals(401, error.statusCode)
        assertFalse(error.message!!.contains("secret-key"))
        assertFalse(error.message!!.contains("should never appear"))
        assertEquals(1, server.requestCount)
    }

    @Test fun malformedModelPayloadIsRejected() {
        server.enqueue(json("""{"data":[{"display_name":"No id"}]}"""))
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection()) } }
        server.enqueue(json("""{"data":[]}"""))
        assertThrows(RelayException::class.java) { runBlocking { client.listModels(connection()) } }
    }

    @Test fun cancellingCoroutineCancelsNetworkCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch { client.listModels(connection()) }
        // Let the coroutine enter the suspend network call without blocking this runBlocking event loop.
        kotlinx.coroutines.yield()
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }
}
