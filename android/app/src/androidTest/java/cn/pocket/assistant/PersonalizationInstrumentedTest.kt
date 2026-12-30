package cn.pocket.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PersonalizationInstrumentedTest {
    @Test fun preferencesPersistAndDisplayNameIsIndependentFromWakeWord() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val a = PersonalizationPreferences(context)
        val oldName = a.name; val oldWake = a.wakeName; val oldAliases = a.wakeAliases; val oldColor = a.accentHex; val oldRate = a.speechRate; val oldPitch = a.speechPitch; val oldVoice = a.ttsVoiceName
        val app = AppPreferences(context); val oldRead = app.speakResults
        try {
            a.name = "紫团"; a.accentHex = "#5B2C83"; a.speechRate = .8f; a.speechPitch = 1.2f; a.ttsVoiceName = null
            a.wakeName = "小紫"; a.wakeAliases = listOf("小子")
            app.speakResults = false
            val b = PersonalizationPreferences(context)
            assertEquals("紫团", b.name)
            assertEquals("小紫", AppPreferences(context).wakeName)
            assertEquals(listOf("小子"), b.wakeAliases)
            assertEquals("#5B2C83", b.accentHex)
            assertEquals(.8f, b.speechRate, .001f)
            assertEquals(1.2f, b.speechPitch, .001f)
            assertNull(b.ttsVoiceName)
            assertFalse(AppPreferences(context).speakResults)
        } finally {
            a.name = oldName; a.wakeName = oldWake; a.wakeAliases = oldAliases; a.accentHex = oldColor; a.speechRate = oldRate; a.speechPitch = oldPitch; a.ttsVoiceName = oldVoice; app.speakResults = oldRead
        }
    }
}
