package cn.pocket.assistant.affiliate

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Executes a probe over the network (T09-02). Kept separate so tests can inject a MockWebServer client. */
object AffiliateProbeRunner {
    val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun execute(probe: Probe, client: OkHttpClient = defaultClient): Pair<Int, String> {
        val request = Request.Builder().url(probe.toUrl()).get().build()
        client.newCall(request).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }

    fun probe(
        platform: AffiliatePlatform,
        creds: Map<String, String>,
        client: OkHttpClient = defaultClient,
        nowMillis: Long = System.currentTimeMillis(),
        limiter: cn.pocket.assistant.privacy.ShopRateLimiter? = null
    ): ProbeOutcome {
        // T09-08: the same hourly cap protects platform accounts from being flagged for刷接口.
        if (limiter != null && !limiter.allow("affiliate:${platform.id}", nowMillis)) {
            return ProbeOutcome(false, "本小时调用已达上限（${limiter.limit} 次），请稍后再试")
        }
        val request = AffiliateProbes.build(platform, creds, nowMillis)
            ?: return ProbeOutcome(
                false,
                "还差这些没填：" + AffiliateCredentials.missingFields(platform, creds).joinToString("、") { it.label }
            )
        return try {
            val (code, body) = execute(request, client)
            AffiliateProbes.interpret(platform, code, body)
        } catch (e: Exception) {
            ProbeOutcome(false, "连不上：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
