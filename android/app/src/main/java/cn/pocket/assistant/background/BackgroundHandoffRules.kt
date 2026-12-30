package cn.pocket.assistant.background

import org.json.JSONObject
import java.security.MessageDigest

/** Identity checks are pure so forged callers and stale handoffs can be regression tested. */
internal object BackgroundHandoffRules {
    data class AppIdentity(val uid: Int, val packageName: String, val apk: String, val apkSha256: String)
    data class Claim(val callerUid: Int, val callerPid: Int, val reportedUid: Int, val reportedPid: Int,
        val appApk: String?, val helperCode: String?, val nonce: String?, val hasBinder: Boolean)

    fun reject(config: JSONObject, app: AppIdentity, claim: Claim): String? = when {
        config.optInt("version") != 2 -> "activation_version"
        app.uid !in 10_000 until 100_000 || config.optInt("appUid") != app.uid -> "app_uid_mismatch"
        config.optString("appPackage") != app.packageName || config.optString("appApk") != app.apk -> "app_install_changed"
        !config.optString("appApkSha256").matches(Regex("[a-f0-9]{64}")) || !equal(config.optString("appApkSha256"), app.apkSha256) -> "app_code_changed"
        !config.optString("token").matches(Regex("[A-Za-z0-9_-]{43}")) -> "invalid_activation"
        config.optString("helperJar") != "/data/local/tmp/pangdu-background-${app.uid}/helper.jar" -> "helper_path_mismatch"
        claim.callerUid != 2000 || claim.callerPid <= 0 -> "caller_not_shell"
        claim.reportedUid != claim.callerUid || claim.reportedPid != claim.callerPid -> "caller_identity_mismatch"
        claim.appApk != app.apk || claim.helperCode != config.optString("helperJar") -> "helper_code_mismatch"
        !claim.hasBinder -> "missing_binder"
        !config.optString("handoffNonce").matches(Regex("[A-Za-z0-9_-]{43}")) || !equal(config.optString("handoffNonce"), claim.nonce.orEmpty()) -> "nonce_rejected"
        else -> null
    }

    fun binderIdentityMatches(ids: IntArray?, claim: Claim): Boolean =
        ids?.size == 2 && ids[0] == claim.callerUid && ids[1] == claim.callerPid

    fun equal(first: String, second: String): Boolean =
        MessageDigest.isEqual(first.toByteArray(Charsets.UTF_8), second.toByteArray(Charsets.UTF_8))
}
