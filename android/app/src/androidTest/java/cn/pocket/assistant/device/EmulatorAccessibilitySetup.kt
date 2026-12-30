package cn.pocket.assistant.device

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Instrumentation force-stops the target process, which can leave an already-authorized
 * accessibility service in Android's crashed-services set. Rebind only that existing grant
 * on a dedicated emulator; never add a grant or change another service's configuration.
 */
internal object EmulatorAccessibilitySetup {
    private val setupMutex = Mutex()

    suspend fun requireService(): PhoneAccessibilityService = setupMutex.withLock {
        assumeTrue("Accessibility fixture requires a dedicated emulator", Build.FINGERPRINT.contains("generic") ||
            Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val component = ComponentName(context, PhoneAccessibilityService::class.java)
        fun enabledList(): String = Settings.Secure.getString(context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        fun isPangdu(value: String): Boolean = ComponentName.unflattenFromString(value) == component
        val original = enabledList()
        val originalEntries = original.split(':').filter { it.isNotEmpty() }
        val authorizedEntry = originalEntries.firstOrNull(::isPangdu)
        assertTrue("Pangdu must already be authorized in emulator accessibility settings; this test cannot grant access.",
            authorizedEntry != null)
        assertEquals("Accessibility must already be enabled; this fixture does not enable a disabled permission.", 1,
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0))

        val existing = PhoneAccessibilityService.instance
        if (existing != null) {
            assertSame("Mika and Pangdu must share the same accessibility binding", existing, ScreenAccessibility.instance.value)
            return@withLock existing
        }

        // UiAutomation's shell entry does not parse shell quotes. Component lists contain no
        // spaces, so validate them and pass the exact value as one Runtime.exec argument.
        // An empty list must use delete; an empty quoted argument would become literal quotes.
        fun validateComponents(value: String) {
            require(value.isEmpty() || value.split(':').all {
                it.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+")) && ComponentName.unflattenFromString(it) != null
            }) { "Unexpected accessibility component format; emulator settings were not changed." }
        }
        suspend fun setSetting(key: String, value: String) = withContext(Dispatchers.IO) {
            when (key) {
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES -> validateComponents(value)
                Settings.Secure.ACCESSIBILITY_ENABLED -> require(value == "0" || value == "1")
                else -> error("Unexpected emulator accessibility setting")
            }
            val deleting = value.isEmpty()
            val command = if (deleting) "settings delete secure $key" else "settings put secure $key $value"
            val descriptor = ui.executeShellCommand(command)
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                // Reading to EOF is required: closing the PFD immediately can leave settings
                // commands unfinished while the next rebind step races ahead.
                val output = stream.bufferedReader().readText().trim()
                check(output.isEmpty() || deleting && output.matches(Regex("Deleted [0-9]+ rows?"))) {
                    "Emulator accessibility setup command failed: ${output.take(800)}"
                }
            }
            val stored = Settings.Secure.getString(context.contentResolver, key).orEmpty()
            check(stored == value) { "Emulator accessibility setting was not stored as requested: $key" }
        }
        validateComponents(original)
        val remaining = originalEntries.filterNot(::isPangdu).joinToString(":")
        var removalAttempted = false
        try {
            removalAttempted = true
            setSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, remaining)
            assertTrue("The existing Pangdu binding was not removed for rebind", enabledList().split(':').none(::isPangdu))
            // Give AccessibilityManager's settings observer time to consume the removal;
            // awaiting shell completion alone does not await the system-server observer.
            val manager = context.getSystemService(AccessibilityManager::class.java)
            val removalObserved = withTimeoutOrNull(5_000) {
                while (manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                    it.resolveInfo.serviceInfo.let { info -> ComponentName(info.packageName, info.name) } == component
                }) delay(30)
                true
            } == true
            assertTrue("Android did not observe accessibility removal before rebind", removalObserved)
        } finally {
            if (removalAttempted) withContext(NonCancellable) {
                // Restore every original grant and preserve entries added during setup, including
                // when a failed system write unexpectedly cleared the remaining service list.
                val current = enabledList().split(':').filter { it.isNotEmpty() }
                val restored = (current + originalEntries).distinctBy { ComponentName.unflattenFromString(it) }
                setSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, restored.joinToString(":"))
                if (Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1)
                    setSetting(Settings.Secure.ACCESSIBILITY_ENABLED, "1")
                val verified = enabledList().split(':').mapNotNull(ComponentName::unflattenFromString).toSet()
                assertTrue("Rebind did not restore Pangdu's original accessibility grant", component in verified)
                assertTrue("Rebind did not restore all originally enabled accessibility services",
                    verified.containsAll(originalEntries.mapNotNull(ComponentName::unflattenFromString)))
                assertEquals("Rebind did not restore the original enabled state", 1,
                    Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0))
            }
        }
        assertTrue("Rebind must retain every other originally enabled service",
            enabledList().split(':').mapNotNull(ComponentName::unflattenFromString)
                .containsAll(originalEntries.filterNot(::isPangdu).mapNotNull(ComponentName::unflattenFromString)))
        val connected = withTimeoutOrNull(10_000) {
            while (PhoneAccessibilityService.instance == null) delay(50)
            requireNotNull(PhoneAccessibilityService.instance)
        } ?: throw AssertionError("Pangdu remains unbound after restoring its existing emulator grant; " +
            "configured=${enabledList().split(':').any(::isPangdu)}, mikaBound=${ScreenAccessibility.instance.value != null}. " +
            "Inspect dumpsys accessibility and service crash logs; no missing permission was newly granted.")
        assertSame("Mika and Pangdu must share the same accessibility binding", connected, ScreenAccessibility.instance.value)
        connected
    }
}
