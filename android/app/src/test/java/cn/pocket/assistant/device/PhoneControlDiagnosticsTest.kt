package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test

class PhoneControlDiagnosticsTest {
    private val assistant = "cn.pocket.assistant"
    private val settings = "com.android.settings"
    private val remote = "com.example.remote"

    @Test fun returningToAssistantReportsActualAndExpectedWithoutClaimingRevocation() {
        val issue = requireNotNull(PhoneControlDiagnostics.foregroundIssue(assistant, settings, assistant, setOf(settings)))
        assertEquals("assistant_private", issue.code)
        assertEquals(assistant, issue.details.getString("foreground_package"))
        assertEquals(settings, issue.details.getString("expected_package"))
        assertEquals("open_app", issue.details.getString("next_step"))
        assertEquals(settings, issue.details.getJSONObject("recovery").getJSONObject("arguments").getString("package_name"))
        assertFalse(issue.message.contains("已撤销"))
        assertFalse(issue.details.has("nodes"))
    }

    @Test fun anotherAllowedForegroundAppDoesNotSilentlyReplaceExpectedTarget() {
        val issue = requireNotNull(PhoneControlDiagnostics.foregroundIssue(remote, settings, assistant, setOf(settings, remote)))
        assertEquals("foreground_changed", issue.code)
        assertEquals("open_app", issue.details.getString("next_step"))
        assertFalse(issue.details.has("nodes"))
    }

    @Test fun anUnconfiguredForegroundDuringTransitionIsWindowChangeNotRevocation() {
        val issue = requireNotNull(PhoneControlDiagnostics.foregroundIssue("com.android.launcher3", settings, assistant, setOf(settings)))
        assertEquals("foreground_changed", issue.code)
        assertEquals("com.android.launcher3", issue.details.getString("foreground_package"))
        assertFalse(issue.message.contains("授权已撤销"))
    }

    @Test fun noExpectedTargetNeverInventsAnAppToOpen() {
        val issue = requireNotNull(PhoneControlDiagnostics.foregroundIssue(assistant, null, assistant, setOf(settings)))
        assertEquals("list_apps", issue.details.getString("next_step"))
        assertTrue(issue.details.isNull("expected_package"))
        assertFalse(issue.details.getJSONObject("recovery").has("arguments"))
    }

    @Test fun matchingPackageStillRequiresCurrentReadAuthorization() {
        val issue = requireNotNull(PhoneControlDiagnostics.foregroundIssue(settings, settings, assistant, emptySet()))
        assertEquals("app_not_allowed", issue.code)
        assertEquals("check_app_policy", issue.details.getString("next_step"))
        assertNull(PhoneControlDiagnostics.foregroundIssue(settings, settings, assistant, setOf(settings)))
    }

    @Test fun emptyWindowAndPaymentWindowAreDistinctAndNeverAuthorizedByTarget() {
        val missing = requireNotNull(PhoneControlDiagnostics.foregroundIssue(null, settings, assistant, setOf(settings)))
        assertEquals("no_window", missing.code)
        assertTrue(missing.details.isNull("foreground_package"))
        val payment = requireNotNull(PhoneControlDiagnostics.foregroundIssue("com.example.wallet", settings, assistant, setOf(settings)))
        assertEquals("payment_prohibited", payment.code)
        assertEquals("stop", payment.details.getString("next_step"))
    }

    @Test fun displayedScopesReflectReadAndActDependenciesAndMissingConfiguration() {
        val readOff = AppControlPolicy(AppDecision.ALLOW, read = false, act = true, write = true)
        val disabled = PhoneControlDiagnostics.policyDetails(readOff, settings)
        assertTrue(disabled.getBoolean("act_selected"))
        assertFalse(disabled.getBoolean("can_read"))
        assertFalse(disabled.getBoolean("can_act"))
        assertFalse(disabled.getBoolean("can_write"))
        assertEquals("读取未开 · 操作未开 · 输入未开", PhoneControlDiagnostics.scopeSummary(readOff))
        val readOnly = PhoneControlDiagnostics.policyDetails(AppControlPolicy(AppDecision.ALLOW, true, false, true), settings)
        assertTrue(readOnly.getBoolean("can_read"))
        assertFalse(readOnly.getBoolean("can_write"))
        assertFalse(PhoneControlDiagnostics.policyDetails(null, settings).getBoolean("configured"))
    }

    @Test fun deniedAndFinancialPoliciesHaveNoEffectiveCapabilities() {
        for ((policy, pkg) in listOf(AppControlPolicy(AppDecision.DENY, true, true, true) to settings,
                AppControlPolicy(AppDecision.ALLOW, true, true, true) to "com.example.wallet")) {
            val details = PhoneControlDiagnostics.policyDetails(policy, pkg)
            assertFalse(details.getBoolean("can_read"))
            assertFalse(details.getBoolean("can_act"))
            assertFalse(details.getBoolean("can_write"))
        }
    }
}
