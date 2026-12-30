package cn.pocket.assistant.core

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DUPLICATE_URL_MESSAGE = "地址中包含多个网址，请只填写一个 HTTPS 基础地址。"
private val schemeMarker = Regex("https?://", RegexOption.IGNORE_CASE)

internal fun hasDuplicateBaseUrl(value: String): Boolean =
    schemeMarker.findAll(value).drop(1).any()

class RelayClient internal constructor(client: OkHttpClient?, private val allowInsecureForTests: Boolean) {
    constructor() : this(null, false)

    private val http by lazy { (client?.newBuilder() ?: OkHttpClient.Builder())
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS).build() }

    suspend fun complete(
        connection: Connection,
        modelId: String,
        messages: List<Turn>,
        tools: List<ToolSpec> = emptyList(),
        effort: String = "auto",
        onDelta: (StreamDelta) -> Unit = {}
    ): Reply {
        val base = baseUrl(connection)
        val endpoint = when (connection.protocol) {
            Protocol.CHAT_COMPLETIONS -> base.newBuilder().addPathSegments("chat/completions").build()
            Protocol.RESPONSES -> base.newBuilder().addPathSegment("responses").build()
            Protocol.ANTHROPIC -> base.newBuilder().addPathSegment("messages").build()
            Protocol.GEMINI -> {
                val id = modelId.removePrefix("models/")
                if (id.isBlank() || id.any { it == '/' || it == '?' || it == '#' || it == ':' }) throw RelayException("Gemini 模型 ID 格式无效")
                base.newBuilder().addPathSegment("models")
                    .addPathSegment(if (connection.streaming) "$id:streamGenerateContent" else "$id:generateContent")
                    .apply { if (connection.streaming) addQueryParameter("alt", "sse") }
                    .build()
            }
        }
        // Screenshot validation, Base64 handling and JSON encoding must not block the chat UI.
        val request = withContext(Dispatchers.Default) {
            val encoded = ProtocolCodec.request(connection, modelId, messages, tools, effort, stream = connection.streaming).toString()
            if (encoded.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) throw RelayException("请求内容过大，请清理旧截图或新建会话后重试")
            authenticated(connection, endpoint)
                .header("Accept", if (connection.streaming) "text/event-stream" else "application/json")
                .post(encoded.toRequestBody(JSON)).build()
        }
        if (connection.streaming) return executeStreaming(request, connection, modelId, onDelta)
        val response = execute(request)
        return withContext(Dispatchers.Default) { ProtocolCodec.reply(connection, modelId, response) }
    }

    suspend fun listModels(connection: Connection): List<ModelInfo> {
        val base = baseUrl(connection)
        val path = connection.modelsPath.trim().ifEmpty { "models" }
        val initial = base.resolve(path) ?: throw RelayException("模型列表路径无效")
        validateUrl(initial)
        if (!sameOrigin(base, initial)) throw RelayException("模型列表必须与当前 API 使用同一来源，避免密钥发送到其他站点")
        var url = initial
        val result = linkedMapOf<String, ModelInfo>()
        val seenCursors = mutableSetOf<String>()
        repeat(50) {
            val page = execute(authenticated(connection, url).get().build())
            if (page.has("error")) throw RelayException("上游模型列表返回错误，请检查 API Key 和分组权限")
            val rows = page.optJSONArray("data") ?: page.optJSONArray("models")
                ?: throw RelayException("模型列表应包含 data 或 models 数组，请检查模型列表路径与接口协议")
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: throw RelayException("模型列表条目不是对象")
                val id = row.stringOrNull("id") ?: row.stringOrNull("name") ?: throw RelayException("模型列表条目缺少 ID")
                if (result.size >= 10_000 && id !in result) throw RelayException("上游模型数量超出本版本限制")
                val previous = result[id]
                val display = row.stringOrNull("display_name") ?: row.stringOrNull("displayName") ?: previous?.name ?: id
                // Paged catalogues can repeat a model as a partial row. Keep the original
                // declarations instead of making an absent field re-enable a profile.
                val metadata = previous?.let { JSONObject(it.metadata) } ?: JSONObject()
                for (key in MODEL_METADATA_KEYS) {
                    if (row.has(key)) mergeField(metadata, key, row.get(key))
                }
                val limits = ModelContextLimits.read(metadata)
                val stored = metadata.toString().replace(connection.apiKey, "[已隐藏]")
                if (stored.length > 65_536) throw RelayException("上游单个模型的能力描述过长，请联系商家检查模型列表")
                result[id] = ModelInfo(id, display.replace(connection.apiKey, "[已隐藏]"), limits.total, stored,
                    limits.input, limits.output, System.currentTimeMillis())
            }
            val geminiCursor = page.stringOrNull("nextPageToken")
            val hasMore = page.optBoolean("has_more", false)
            if (geminiCursor == null && !hasMore) {
                if (result.isEmpty()) throw RelayException("上游未返回可用模型，请确认 API Key 分组和模型授权")
                return result.values.toList()
            }
            val cursorKey: String
            val cursor: String
            if (geminiCursor != null) {
                cursorKey = "pageToken"
                cursor = geminiCursor
            } else {
                cursorKey = "after_id"
                cursor = page.stringOrNull("last_id") ?: throw RelayException("模型分页缺少 last_id；未保存不完整列表")
            }
            if (!seenCursors.add("$cursorKey:$cursor")) throw RelayException("上游模型分页重复；未保存不完整列表")
            url = initial.newBuilder().setQueryParameter(cursorKey, cursor).build()
        }
        throw RelayException("上游模型列表超过 50 页；未保存不完整列表")
    }

    internal fun baseUrl(c: Connection): HttpUrl {
        if (c.apiKey.isBlank() || c.apiKey.any { it == '\r' || it == '\n' }) throw RelayException("请填写有效的 API Key")
        if (hasDuplicateBaseUrl(c.baseUrl)) throw RelayException(DUPLICATE_URL_MESSAGE)
        val parsed = c.baseUrl.trim().toHttpUrlOrNull() ?: throw RelayException("API 地址无效，请填写完整 HTTPS 地址")
        validateUrl(parsed)
        if (parsed.query != null) throw RelayException("API 基础地址不能包含查询参数，请将密钥填入 API Key 字段")
        val builder = parsed.newBuilder()
        if (parsed.encodedPath == "/") builder.addPathSegment(if (c.protocol == Protocol.GEMINI) "v1beta" else "v1")
        // Treat a supplied non-root path as the exact API prefix, including merchant-specific prefixes.
        builder.encodedPath(builder.build().encodedPath.trimEnd('/') + "/")
        return builder.build()
    }

    private fun validateUrl(url: HttpUrl) {
        if (url.scheme != "https" && !(allowInsecureForTests && url.scheme == "http")) throw RelayException("API 地址必须使用 HTTPS")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) throw RelayException("API 地址不能包含用户名、密码或片段")
        if (url.queryParameterNames.any { it.lowercase() in setOf("key", "api_key", "apikey", "api-key", "token", "access_token") }) throw RelayException("请勿把密钥放入 URL 查询参数")
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean = a.scheme == b.scheme && a.host == b.host && a.port == b.port

    private fun authenticated(c: Connection, url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        try {
            when (c.protocol) {
                Protocol.CHAT_COMPLETIONS, Protocol.RESPONSES -> builder.header("Authorization", "Bearer ${c.apiKey}")
                Protocol.ANTHROPIC -> builder.header("x-api-key", c.apiKey).header("anthropic-version", c.anthropicVersion)
                Protocol.GEMINI -> builder.header("x-goog-api-key", c.apiKey)
            }
        } catch (_: IllegalArgumentException) { throw RelayException("API Key 或协议版本包含无效的请求头字符") }
        return builder
    }

    private suspend fun execute(request: Request): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(RelayException("网络连接失败或请求超时，请检查地址、网络和证书后重试"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val json = response.use {
                        if (it.code in 300..399) throw RelayException("上游返回重定向；为避免密钥跨站发送，请填写最终 API 地址", it.code)
                        if (!it.isSuccessful) throw httpError(it.code)
                        val body = it.body ?: throw RelayException("上游响应没有内容")
                        if (body.contentLength() > MAX_BODY_BYTES) throw RelayException("上游响应过大，请缩小请求")
                        val source = body.source()
                        source.request(MAX_BODY_BYTES + 1)
                        if (source.buffer.size > MAX_BODY_BYTES) throw RelayException("上游响应过大，请缩小请求")
                        try { JSONObject(source.readUtf8()) } catch (_: JSONException) { throw RelayException("上游返回的内容不是 JSON 对象，请检查 API 地址和协议") }
                    }
                    if (continuation.isActive) continuation.resume(json)
                } catch (e: Exception) {
                    val safe = if (e is RelayException) e else RelayException("读取上游响应失败，请检查网络和请求协议")
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        })
    }

    private suspend fun executeStreaming(
        request: Request,
        connection: Connection,
        modelId: String,
        onDelta: (StreamDelta) -> Unit
    ): Reply = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(RelayException("网络连接失败或流式请求超时，请检查地址、网络和证书后重试"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val reply = response.use {
                        if (it.code in 300..399) throw RelayException("上游返回重定向；为避免密钥跨站发送，请填写最终 API 地址", it.code)
                        if (!it.isSuccessful) throw httpError(it.code)
                        val body = it.body ?: throw RelayException("上游流式响应没有内容")
                        if (body.contentLength() > MAX_BODY_BYTES) throw RelayException("上游流式响应过大，请缩小请求")
                        val contentType = body.contentType()?.toString().orEmpty().lowercase()
                        if (!contentType.startsWith("text/event-stream")) throw RelayException("上游没有返回 SSE 流，请关闭流式输出或检查接口协议")
                        val codec = StreamingCodec(connection, modelId)
                        val reader = SseReader(body.source())
                        var received = 0L
                        while (true) {
                            if (!continuation.isActive) throw IOException("cancelled")
                            val event = reader.next() ?: break
                            received += event.data.toByteArray(Charsets.UTF_8).size
                            if (received > MAX_BODY_BYTES) throw RelayException("上游流式响应过大，请缩小请求")
                            codec.accept(event).forEach(onDelta)
                        }
                        val finished = codec.finish()
                        finished.deltas.forEach(onDelta)
                        finished.reply
                    }
                    if (continuation.isActive) continuation.resume(reply)
                } catch (e: Exception) {
                    val safe = if (e is RelayException) e else RelayException("读取上游流式响应失败，未执行本轮工具")
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        })
    }

    private fun httpError(code: Int): RelayException = RelayException(when (code) {
        400, 422 -> "HTTP $code：上游拒绝请求参数，请核对模型、协议、推理映射和 token 上限"
        401 -> "HTTP 401：API Key 无效或已过期"
        403 -> "HTTP 403：当前 API Key 无权使用此接口或模型"
        404 -> "HTTP 404：接口或模型不存在，请检查 API 路径和协议"
        408, 504 -> "HTTP $code：上游请求超时，请稍后手动重试"
        429 -> "HTTP 429：额度不足或请求过于频繁，请检查商家额度后重试"
        in 500..599 -> "HTTP $code：上游服务异常，请稍后手动重试"
        else -> "HTTP $code：上游请求失败，请检查商家配置"
    }, code)

    private fun JSONObject.stringOrNull(key: String): String? = optString(key).takeIf { it.isNotBlank() && it != "null" }

    private fun mergeField(target: JSONObject, key: String, value: Any, depth: Int = 0) {
        val prior = target.opt(key)
        when {
            prior is JSONObject && value is JSONObject && depth < 6 -> {
                for (child in value.keys()) mergeField(prior, child, value.get(child), depth + 1)
            }
            prior == false || (prior is JSONObject && prior.opt("supported") == false && value != false) -> Unit
            else -> target.put(key, value)
        }
    }

    private companion object {
        val MODEL_METADATA_KEYS = ModelCapabilitiesResolver.catalogKeys + setOf(
            "owned_by", "description", "context_window", "context_length", "max_input_tokens", "max_tokens",
            "max_output_tokens", "line", "inputTokenLimit", "outputTokenLimit", "supportedGenerationMethods", "created",
            "contextWindow", "contextLength", "input_token_limit", "maxInputTokens", "output_token_limit", "maxOutputTokens"
        )
        const val MAX_BODY_BYTES = 8L * 1024 * 1024
        const val MAX_REQUEST_BYTES = 16 * 1024 * 1024
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
