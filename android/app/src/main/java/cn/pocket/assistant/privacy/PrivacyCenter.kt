package cn.pocket.assistant.privacy

import android.content.Context
import java.io.File

/** Process-wide access to the privacy ledger, rate limiter and first-run notice (T09-08). */
class PrivacyCenter(context: Context) {
    private val dir = context.applicationContext.filesDir
    val ledger = PrivacyLedger(File(dir, "privacy-ledger.json"))
    val limiter = ShopRateLimiter()
    val notice = RiskNoticeGate(RiskNoticeGate.FileFlagStore(File(dir, "risk-acknowledged.json")))

    fun record(app: String, what: String, purpose: String) = ledger.record(app, what, purpose)

    fun revoke(app: String) = ledger.revoke(app)

    companion object {
        /** Friendly labels for the packages the app is allowed to read, everything else shows the package id. */
        fun appLabel(packageName: String): String = when (packageName) {
            "com.tencent.mm" -> "微信"
            "com.eg.android.AlipayGphone" -> "支付宝"
            "com.android.mms", "com.google.android.apps.messaging" -> "短信"
            "com.sankuai.meituan" -> "美团"
            "com.taobao.taobao" -> "淘宝"
            "com.jingdong.app.mall" -> "京东"
            "com.xunmeng.pinduoduo" -> "拼多多"
            else -> packageName
        }

        @Volatile
        private var instance: PrivacyCenter? = null
        fun get(context: Context): PrivacyCenter =
            instance ?: synchronized(this) { instance ?: PrivacyCenter(context.applicationContext).also { instance = it } }
    }
}
