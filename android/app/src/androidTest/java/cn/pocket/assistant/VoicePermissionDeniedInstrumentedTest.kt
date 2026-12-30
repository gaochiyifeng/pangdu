package cn.pocket.assistant

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.voice.VoiceService
import cn.pocket.assistant.voice.VoiceState
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class VoicePermissionDeniedInstrumentedTest {
    @Test fun deniedMicCannotStartAnyForegroundRecordingMode() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_DENIED)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertFalse(VoiceService.startCall(context))
            assertFalse(VoiceService.start(context,false))
            assertFalse(VoiceService.start(context,true))
            assertFalse(VoiceService.calibrate(context))
            assertEquals("请先授权麦克风", VoiceState.status)
            assertFalse(VoiceState.active)
        }
    }
}
