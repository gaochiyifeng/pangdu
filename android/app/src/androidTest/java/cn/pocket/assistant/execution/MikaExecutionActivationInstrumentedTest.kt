package cn.pocket.assistant.execution

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.device.EmulatorAccessibilitySetup
import com.wangzan101.mika.cap.phone.PhoneServices
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real same-APK bootstrap through the existing Mika shell; no second pairing and no grant changes. */
@RunWith(AndroidJUnit4::class)
class MikaExecutionActivationInstrumentedTest {
    @Test fun settingsActivationReusesVerifiedHelperWithoutPairingOrGrantingAiShell(): Unit = runBlocking {
        assumeTrue("Dedicated emulator required", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        EmulatorAccessibilitySetup.requireService()
        val app = instrumentation.targetContext
        val helper = withTimeout(15_000) { PhoneServices.of(app).hub.shell.first { it != null }!! }
        assertEquals(2000, helper.identity()[0])
        val execution = EnhancedExecutionTools.get(app)
        val separatePairingKey = File(app.noBackupFilesDir, "execution-adb-key.bin")
        val keyBefore = separatePairingKey.takeIf { it.exists() }?.readBytes()
        val aiGrantsBefore = listOf("local", "adb", "shizuku", "root").associateWith(execution::aiShellAllowed)
        val fileGrantsBefore = execution.privilegedGrants()
        val rootBefore = execution.backends.state.value.first { it.id == "root" }
        execution.backends.disconnect("adb")
        try {
            execution.adb.activateFromMika()
            val backend = execution.backends.state.value.first { it.id == "adb" }
            assertTrue(backend.connected)
            assertEquals(2000, backend.uid)
            val identity = execution.backends.call("adb", JSONObject().put("operation", "identity"))
            assertEquals(2000, identity.getInt("uid"))
            assertEquals(1, identity.getInt("version"))
            assertEquals("Activation must not authorize model commands", aiGrantsBefore,
                listOf("local", "adb", "shizuku", "root").associateWith(execution::aiShellAllowed))
            assertEquals("Activation must not grant directories", fileGrantsBefore, execution.privilegedGrants())
            assertEquals("Root is a separate backend", rootBefore, execution.backends.state.value.first { it.id == "root" })
            assertArrayEquals("No second ADB identity may be generated", keyBefore,
                separatePairingKey.takeIf { it.exists() }?.readBytes())
            val originalBinder = ExecutionHandoffHub.endpoint
            execution.adb.activateFromMika()
            assertSame("Repeated button press should reuse the live execution endpoint", originalBinder, ExecutionHandoffHub.endpoint)
        } finally {
            execution.backends.disconnect("adb")
        }
    }
}
