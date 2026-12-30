package cn.pocket.assistant.background

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackgroundHandoffRulesTest {
    private val app = BackgroundHandoffRules.AppIdentity(10209, "cn.pocket.assistant", "/data/app/verified/base.apk", "a".repeat(64))
    private val nonce = "n".repeat(43)
    private val code = "/data/local/tmp/pangdu-background-10209/helper.jar"
    private fun config() = JSONObject().put("version", 2).put("appUid", app.uid).put("appPackage", app.packageName)
        .put("appApk", app.apk).put("appApkSha256", app.apkSha256).put("token", "t".repeat(43)).put("helperJar", code).put("handoffNonce", nonce)
    private fun claim() = BackgroundHandoffRules.Claim(2000, 617, 2000, 617, app.apk, code, nonce, true)

    @Test fun exactActivatedInstallationAndShellProcessCanBeConsideredForHandoff() {
        assertNull(BackgroundHandoffRules.reject(config(), app, claim()))
        assertTrue(BackgroundHandoffRules.binderIdentityMatches(intArrayOf(2000, 617), claim()))
    }
    @Test fun ordinaryApplicationCannotImpersonateShellInExtras() {
        assertEquals("caller_not_shell", BackgroundHandoffRules.reject(config(), app, claim().copy(callerUid = 10300)))
    }
    @Test fun rootCallerIsNotAcceptedAsShell() {
        assertEquals("caller_not_shell", BackgroundHandoffRules.reject(config(), app, claim().copy(callerUid = 0, reportedUid = 0)))
    }
    @Test fun forgedReportedProcessIsRejected() {
        assertEquals("caller_identity_mismatch", BackgroundHandoffRules.reject(config(), app, claim().copy(reportedPid = 618)))
        assertEquals("caller_identity_mismatch", BackgroundHandoffRules.reject(config(), app, claim().copy(reportedUid = 1000)))
    }
    @Test fun binderFromAnotherProcessCannotRideAnOtherwiseValidHandoff() {
        assertFalse(BackgroundHandoffRules.binderIdentityMatches(intArrayOf(2000, 618), claim()))
        assertFalse(BackgroundHandoffRules.binderIdentityMatches(intArrayOf(1000, 617), claim()))
        assertFalse(BackgroundHandoffRules.binderIdentityMatches(null, claim()))
    }
    @Test fun changedOrReinstalledApkRequiresExplicitActivation() {
        assertEquals("app_install_changed", BackgroundHandoffRules.reject(config(), app.copy(apk = "/data/app/new/base.apk"), claim()))
        assertEquals("app_code_changed", BackgroundHandoffRules.reject(config(), app.copy(apkSha256 = "b".repeat(64)), claim()))
    }
    @Test fun replacementPackageOrUidIsRejected() {
        assertEquals("app_uid_mismatch", BackgroundHandoffRules.reject(config(), app.copy(uid = 10210), claim()))
        assertEquals("app_install_changed", BackgroundHandoffRules.reject(config(), app.copy(packageName = "com.example.other"), claim()))
    }
    @Test fun helperMustUseThePinnedPrivateCodePath() {
        assertEquals("helper_path_mismatch", BackgroundHandoffRules.reject(config().put("helperJar", "/data/local/tmp/other.jar"), app, claim()))
        assertEquals("helper_code_mismatch", BackgroundHandoffRules.reject(config(), app, claim().copy(helperCode = "$code:/other.jar")))
    }
    @Test fun missingBinderIsRejectedBeforeRemoteIdentityCall() {
        assertEquals("missing_binder", BackgroundHandoffRules.reject(config(), app, claim().copy(hasBinder = false)))
    }
    @Test fun consumedNonceCannotBeReplayedAfterRotation() {
        val rotated = config().put("handoffNonce", "r".repeat(43))
        assertEquals("nonce_rejected", BackgroundHandoffRules.reject(rotated, app, claim()))
        assertNull(BackgroundHandoffRules.reject(rotated, app, claim().copy(nonce = "r".repeat(43))))
    }
    @Test fun malformedOrMissingSecretsAndOldActivationAreRejected() {
        assertEquals("activation_version", BackgroundHandoffRules.reject(config().put("version", 1), app, claim()))
        assertEquals("invalid_activation", BackgroundHandoffRules.reject(config().put("token", "short"), app, claim()))
        assertEquals("nonce_rejected", BackgroundHandoffRules.reject(config(), app, claim().copy(nonce = null)))
        assertEquals("nonce_rejected", BackgroundHandoffRules.reject(config().put("handoffNonce", "short"), app, claim().copy(nonce = "short")))
    }
}
