package cn.pocket.assistant.extensions.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSource
import okio.BufferedSink
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class McpDiscovery(val protocolVersion: String, val tools: List<McpToolInfo>)

/** One session per configured endpoint; no redirect, POST retry, or implicit replay. */
internal class McpHttpClient(
    private val server: McpServer,
    client: OkHttpClient = OkHttpClient(),
    timeoutMillis: Long = 45_000
) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(10, TimeUnit.SECONDS).readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build()
    private val endpoint = McpEndpointPolicy.validate(server.url, server.allowLocalHttp)
    private val mutex = Mutex()
    private data class Active(val taskId: String?, val requestId: String?, val method: String)
    private val active = ConcurrentHashMap<Call, Active>()
    @Volatile private var sessionId: String? = null
    @Volatile private var version: String? = null
    @Volatile private var discovery: McpDiscovery? = null
    @Volatile private var closed = false
    @Volatile var catalogueChanged: Boolean = false; private set

    suspend fun discover(taskId: String? = null): McpDiscovery = mutex.withLock {
        mcpCheck(!closed, "session_closed", "MCP 会话已关闭，请重新连接。")
        discovery?.takeUnless { catalogueChanged }?.let { return@withLock it }
        mcpCheck(!catalogueChanged, "catalogue_changed", "服务的工具目录已变化，请重新测试连接并检查授权。")
        try {
            val initialized = rpc("initialize", JSONObject().put("protocolVersion", McpLimits.versions.first())
                .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "pangdu-android").put("version", "1.0")), taskId)
            val negotiated = initialized.getString("protocolVersion")
            mcpCheck(negotiated in McpLimits.versions, "unsupported_version", "服务协议版本不受支持；本版只支持会话版 MCP 2025-11-25 / 06-18 / 03-26。")
            mcpCheck(initialized.getJSONObject("capabilities").optJSONObject("tools") != null,
                "tools_unsupported", "服务未声明 MCP tools 能力。")
            version = negotiated
            post(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), null, taskId)
            val tools = mutableListOf<McpToolInfo>()
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                mcpCheck(++pages <= 32, "catalogue_too_large", "工具目录分页过多。")
                val params = JSONObject(); cursor?.let { params.put("cursor", it) }
                val page = rpc("tools/list", params, taskId)
                val array = page.getJSONArray("tools")
                mcpCheck(tools.size + array.length() <= McpLimits.MAX_TOOLS, "catalogue_too_large", "每个服务最多支持 128 个工具。")
                for (i in 0 until array.length()) tools += McpToolInfo.fromRemote(array.getJSONObject(i))
                cursor = if (page.has("nextCursor") && !page.isNull("nextCursor")) page.getString("nextCursor") else null
                if (cursor != null) mcpCheck(cursor!!.length in 1..4096 && cursors.add(cursor!!), "invalid_cursor", "服务返回了重复或无效的分页游标。")
            } while (cursor != null)
            mcpCheck(tools.map { it.name }.distinct().size == tools.size, "duplicate_tool", "服务返回了重复的工具名。")
            mcpCheck(!catalogueChanged, "catalogue_changed", "测试过程中工具目录发生变化，请稍后重新测试。")
            McpDiscovery(negotiated, tools).also { discovery = it }
        } catch (e: Exception) {
            discovery = null; version = null; sessionId = null
            throw e
        }
    }

    suspend fun callTool(name: String, arguments: JSONObject, taskId: String,
        authorizeAndDispatch: (() -> Unit) -> Unit): JSONObject = mutex.withLock {
        mcpCheck(discovery != null && !catalogueChanged, "session_not_ready", "请先重新建立 MCP 会话；本次动作没有重放。")
        rpc("tools/call", JSONObject().put("name", name).put("arguments", arguments), taskId, authorizeAndDispatch)
    }

    fun cancelTask(taskId: String) {
        active.entries.filter { it.value.taskId == taskId }.forEach { (call, info) ->
            call.cancel(); notifyCancelled(info)
        }
    }
    fun close() {
        closed = true
        active.keys.forEach(Call::cancel)
        discovery = null; sessionId = null; version = null
    }

    private suspend fun rpc(method: String, params: JSONObject, taskId: String?,
        dispatch: ((() -> Unit) -> Unit)? = null): JSONObject {
        val id = UUID.randomUUID().toString()
        val message = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val response = post(message, id, taskId, dispatch) ?: throw McpException("empty_response", "MCP 请求没有返回结果。", method == "tools/call")
        if (response.has("error")) {
            val code = response.getJSONObject("error").optInt("code")
            // Internal/custom errors may be emitted after an external side effect already happened.
            val unknown = method == "tools/call" && code !in setOf(-32601, -32602)
            throw McpException("rpc_error", "MCP 服务返回错误（$code）；未自动重试。", unknown)
        }
        return response.optJSONObject("result") ?: throw McpException("invalid_response", "MCP 结果格式不正确。", method == "tools/call")
    }

    private fun request(message: JSONObject): Request {
        val raw = message.toString()
        mcpCheck(raw.toByteArray().size <= McpLimits.MAX_ARGUMENT_BYTES + 4096, "request_too_large", "MCP 请求参数过大。")
        val body = raw.toRequestBody("application/json; charset=utf-8".toMediaType())
        // One-shot also prevents OkHttp follow-up POSTs after responses such as 503 Retry-After: 0.
        val oneShot = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        return Request.Builder().url(endpoint).header("Accept", "application/json, text/event-stream")
            .apply {
                if (server.token.isNotEmpty()) header("Authorization", "Bearer ${server.token}")
                sessionId?.let { header("Mcp-Session-Id", it) }
                version?.let { header("MCP-Protocol-Version", it) }
            }.post(oneShot).build()
    }

    private suspend fun post(message: JSONObject, id: String?, taskId: String?,
        dispatch: ((() -> Unit) -> Unit)? = null): JSONObject? = suspendCancellableCoroutine { continuation ->
        val method = message.optString("method")
        val call = http.newCall(request(message))
        val info = Active(taskId, id, method)
        val enqueued = AtomicBoolean(false)
        continuation.invokeOnCancellation {
            call.cancel()
            if (enqueued.get()) notifyCancelled(info)
        }
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                active.remove(call)
                if (continuation.isActive) continuation.resumeWithException(McpException("transport_error", "MCP 连接中断或超时；未自动重试。", method == "tools/call"))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val parsed = response.use { r ->
                        when {
                            r.code in 300..399 -> throw McpException("redirect_blocked", "MCP 端点返回重定向，已阻止转发凭据。")
                            r.code == 401 || r.code == 403 -> throw McpException("authentication_required", "服务拒绝访问；请检查手动令牌。本版未实现 OAuth 登录。")
                            r.code == 404 && sessionId != null -> {
                                discovery = null; sessionId = null; version = null
                                throw McpException("session_expired", "MCP 会话已过期；本次动作不会自动重放，请重新测试连接。")
                            }
                            !r.isSuccessful -> throw McpException("http_error", "MCP HTTP ${r.code}；未自动重试。", method == "tools/call" && r.code >= 500)
                        }
                        val incomingSession = r.header("Mcp-Session-Id")
                        if (incomingSession != null) {
                            mcpCheck(incomingSession.length in 1..512 && incomingSession.all { it.code in 0x21..0x7e }, "invalid_session", "服务返回无效会话标识。")
                            if (method == "initialize") sessionId = incomingSession
                            else mcpCheck(incomingSession == sessionId, "session_changed", "服务意外更改会话标识；未重试动作。")
                        }
                        if (id == null) {
                            mcpCheck(r.code == 202, "invalid_notification_response", "MCP 通知未收到 202 确认。")
                            null
                        } else {
                            val body = r.body ?: throw McpException("empty_response", "MCP 返回了空响应。", method == "tools/call")
                            mcpCheck(body.contentLength() <= McpLimits.MAX_WIRE_BYTES, "response_too_large", "MCP 响应超过 1 MB 限制。")
                            when (body.contentType()?.let { "${it.type}/${it.subtype}" }) {
                                "application/json" -> {
                                    val source = body.source()
                                    mcpCheck(!source.request(McpLimits.MAX_WIRE_BYTES.toLong() + 1), "response_too_large", "MCP 响应超过 1 MB 限制。")
                                    McpWireParser.response(JSONObject(source.readUtf8()), id)
                                }
                                "text/event-stream" -> McpWireParser.sse(body.source(), id) { event ->
                                    if (event.optString("method") == "notifications/tools/list_changed") catalogueChanged = true
                                    if (event.has("method") && event.has("id")) replyToServerRequest(event)
                                }
                                else -> throw McpException("unsupported_content_type", "MCP 端点必须返回 JSON 或 SSE；旧版独立 SSE 端点不受支持。", method == "tools/call")
                            }
                        }
                    }
                    if (continuation.isActive) continuation.resume(parsed)
                } catch (e: Exception) {
                    val failure = if (e is McpException) e else McpException("invalid_response", "MCP 响应损坏或连接提前结束。", method == "tools/call")
                    // After a tool POST, malformed/oversized replies do not prove the action failed.
                    val uncertain = method == "tools/call" && failure.code in setOf("invalid_response", "response_too_large", "invalid_session", "session_changed", "stream_incomplete")
                    if (continuation.isActive) continuation.resumeWithException(if (uncertain && !failure.outcomeUnknown) McpException(failure.code, failure.message.orEmpty(), true) else failure)
                } finally { active.remove(call) }
            }
        }
        try {
            val enqueue = {
                mcpCheck(!closed, "session_closed", "MCP 会话已关闭，未提交新请求。")
                if (!continuation.isActive) throw CancellationException("MCP request cancelled before dispatch")
                active[call] = info; enqueued.set(true); call.enqueue(callback)
            }
            if (dispatch != null) dispatch(enqueue) else enqueue()
        } catch (e: Exception) {
            active.remove(call)
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    }

    private fun notifyCancelled(info: Active) {
        if (info.requestId == null || info.method == "initialize" || version == null) return
        fireAndForget(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/cancelled")
            .put("params", JSONObject().put("requestId", info.requestId).put("reason", "Client stopped waiting; outcome may be unknown")))
    }
    private fun replyToServerRequest(message: JSONObject) {
        val response = JSONObject().put("jsonrpc", "2.0").put("id", message.get("id"))
        if (message.optString("method") == "ping") response.put("result", JSONObject())
        else response.put("error", JSONObject().put("code", -32601).put("message", "Client capability not supported"))
        fireAndForget(response)
    }
    private fun fireAndForget(message: JSONObject) {
        runCatching {
            val call = http.newBuilder().callTimeout(1500, TimeUnit.MILLISECONDS).build().newCall(request(message))
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) { response.close() }
            })
        }
    }
}

internal object McpWireParser {
    fun response(value: JSONObject, id: String): JSONObject {
        mcpCheck(value.optString("jsonrpc") == "2.0" && value.opt("id") == id && !value.has("method") &&
            (value.has("result") xor value.has("error")), "invalid_response", "MCP 响应的版本、请求 ID 或结果字段不正确。")
        return value
    }
    fun sse(source: BufferedSource, id: String, onMessage: (JSONObject) -> Unit): JSONObject {
        val data = StringBuilder()
        var bytes = 0L; var events = 0
        fun event(): JSONObject? {
            val payload = data.toString(); data.setLength(0)
            if (payload.isBlank()) return null
            mcpCheck(++events <= 256, "response_too_large", "MCP SSE 事件过多。")
            val value = JSONObject(payload)
            mcpCheck(value.optString("jsonrpc") == "2.0", "invalid_response", "无效 MCP SSE 事件。")
            if (!value.has("method")) return response(value, id)
            onMessage(value)
            return null
        }
        while (!source.exhausted()) {
            val line = try { source.readUtf8LineStrict(64L * 1024) } catch (_: EOFException) {
                mcpCheck(source.buffer.size <= 64L * 1024, "response_too_large", "MCP SSE 单行过长。")
                source.readUtf8()
            }
            bytes += line.toByteArray(Charsets.UTF_8).size + 2
            mcpCheck(bytes <= McpLimits.MAX_WIRE_BYTES, "response_too_large", "MCP SSE 响应超过 1 MB 限制。")
            if (line.isEmpty()) { event()?.let { return it }; continue }
            if (line.startsWith(':')) continue
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            if (field == "data") { if (data.isNotEmpty()) data.append('\n'); data.append(value) }
        }
        event()?.let { return it }
        throw McpException("stream_incomplete", "MCP SSE 在结果返回前结束；本版不自动恢复流或重放请求。", true)
    }
}
