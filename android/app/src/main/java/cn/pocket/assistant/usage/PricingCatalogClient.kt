package cn.pocket.assistant.usage

import cn.pocket.assistant.core.Connection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Public catalog GETs only. API keys and panel cookies are never sent to either endpoint. */
class PricingCatalogClient private constructor(
    client: OkHttpClient,
    private val referenceUrl: HttpUrl,
    private val allowLoopbackHttp: Boolean
) {
    constructor() : this(OkHttpClient(), REFERENCE_URL.toHttpUrl(), false)

    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS)
        // A caller-supplied test client must not accidentally attach cookies or interceptors with credentials.
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
        .apply { interceptors().clear(); networkInterceptors().clear() }
        .build()

    suspend fun fetchUpstream(connection: Connection, modelIds: Set<String>): PricingCatalog {
        if (modelIds.isEmpty()) throw PricingCatalogException("请先同步当前连接的模型列表。")
        val url = modelPlazaUrl(connection.baseUrl)
        val fetched = get(url, isReference = false)
        return withContext(Dispatchers.Default) {
            val catalog = PricingCatalogParser.parse(fetched.text, connection, modelIds, "站点公开模型广场", fetched.fetchedAt)
            // A successful endpoint must actually contain the plaza shape, not an unrelated JSON directory.
            val root = try { JSONObject(fetched.text.removePrefix("\uFEFF")) }
                catch (_: Exception) { throw PricingCatalogException("站点返回的内容不是 sub2api 模型广场价格，未导入。") }
            val data = if (root.has("code")) root.optJSONObject("data") else root
            if (data?.optJSONArray("groups") == null) throw PricingCatalogException("站点返回的内容不是 sub2api 模型广场价格，未导入。")
            addSourceDate(catalog, fetched.sourceUpdatedAt).copy(notes = catalog.notes +
                "此次只读取同源公开模型广场，未使用 API Key 登录面板；个人倍率与分组归属仍需你核实。")
        }
    }

    suspend fun fetchUpstreamOrReference(connection: Connection, modelIds: Set<String>, fallback: suspend () -> PricingCatalog?): PricingCatalog =
        try { fetchUpstream(connection, modelIds) }
        catch (e: CancellationException) { throw e }
        catch (e: PricingCatalogException) {
            val reference = fallback() ?: throw e
            reference.copy(sourceLabel = "自动参考价（商家公开价表不可用）", notes = reference.notes +
                "商家未开放可用公开价表，已自动回退缓存/内置参考价；无需填写价格。${e.message}" +
                "未取得当前 Key 的分组、个人倍率或实际售价。")
        }

    suspend fun fetchReference(connection: Connection, modelIds: Set<String>): PricingCatalog {
        if (modelIds.isEmpty()) throw PricingCatalogException("请先同步当前连接的模型列表。")
        val fetched = fetchReferenceSnapshot()
        return withContext(Dispatchers.Default) {
            val catalog = PricingCatalogParser.parse(fetched.text, connection, modelIds, "sub2api 默认价格目录", fetched.fetchedAt)
            addSourceDate(catalog, fetched.sourceUpdatedAt).copy(groups = catalog.groups.map { group -> group.copy(rules = group.rules.map {
                it.copy(sourceUpdatedAt = fetched.sourceUpdatedAt, sourceUrl = REFERENCE_URL)
            }) }, notes = catalog.notes +
                "公开快照仅作目录参考，不是当前中转站的售价或上游实时账单；本次下载没有发送你的 API Key。")
        }
    }

    internal suspend fun fetchReferenceSnapshot(): ReferencePriceSnapshot {
        val fetched = get(referenceUrl, isReference = true)
        return ReferencePriceSnapshot(fetched.text, fetched.fetchedAt, fetched.sourceUpdatedAt)
    }

    internal fun modelPlazaUrl(raw: String): HttpUrl {
        val parsed = raw.trim().toHttpUrlOrNull() ?: throw PricingCatalogException("当前连接的 API 地址无效。")
        val allowedHttp = allowLoopbackHttp && parsed.scheme == "http" && parsed.host in LOOPBACK
        if (parsed.scheme != "https" && !allowedHttp) throw PricingCatalogException("获取价格需要 HTTPS 接口地址。")
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
            throw PricingCatalogException("API 基础地址不能含用户名、密码、查询参数或锚点。")
        }
        // Preserve scheme / host / port only; panel API is not a child of /v1/responses.
        return parsed.newBuilder().encodedPath("/api/v1/model-plaza").query(null).fragment(null).build()
    }

    private data class Fetched(val text: String, val fetchedAt: Long, val sourceUpdatedAt: Long?)

    private suspend fun get(url: HttpUrl, isReference: Boolean): Fetched = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).get().header("Accept", "application/json").build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(PricingCatalogException("价格获取失败，请检查手机网络后重试；也可导入 JSON 文件。"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        when {
                            it.code in 300..399 -> throw PricingCatalogException("价格接口发生重定向，已停止；请确认站点地址或使用文件导入。")
                            it.code == 401 || it.code == 403 -> throw PricingCatalogException("此价格页需要面板登录或尚未公开；API Key 不能代替面板登录，请使用价格文件导入。")
                            it.code == 404 && !isReference -> throw PricingCatalogException("站点未开放 /api/v1/model-plaza，或版本／部署路径不支持；可导入 JSON 或使用目录参考价。")
                            it.code == 429 -> throw PricingCatalogException("价格接口暂时限流，请稍后重试。")
                            !it.isSuccessful -> throw PricingCatalogException("价格接口请求失败（HTTP ${it.code}），未修改已有价格。")
                        }
                        val body = it.body ?: throw PricingCatalogException("价格接口没有返回内容。")
                        val limit = PricingCatalogParser.MAX_BYTES.toLong()
                        if (body.contentLength() > limit || body.source().request(limit + 1)) throw PricingCatalogException("价格响应超过 8 MiB，已停止读取。")
                        val sourceDate = it.header("Last-Modified")?.let { header ->
                            try { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli().takeIf { n -> n in 0..253402300799999L } }
                            catch (_: Exception) { null }
                        }
                        Fetched(body.string(), System.currentTimeMillis(), sourceDate)
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: Exception) {
                    val safe = if (e is PricingCatalogException) e else PricingCatalogException("价格响应无法读取，未修改已有价格。")
                    if (continuation.isActive) continuation.resumeWithException(safe)
                }
            }
        })
    }

    private fun addSourceDate(catalog: PricingCatalog, updated: Long?): PricingCatalog = catalog.copy(
        groups = catalog.groups.map { group -> group.copy(rules = group.rules.map { it.copy(sourceUpdatedAt = updated) }) }
    )

    companion object {
        const val REFERENCE_URL = "https://raw.githubusercontent.com/Wei-Shaw/model-price-repo/main/model_prices_and_context_window.json"
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1")

        internal fun loopbackForTests(base: HttpUrl, client: OkHttpClient = OkHttpClient()): PricingCatalogClient {
            require(base.host in LOOPBACK && base.scheme == "http" && base.encodedPath == "/")
            require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
            return PricingCatalogClient(client, base.resolve("reference.json")!!, true)
        }
    }
}
