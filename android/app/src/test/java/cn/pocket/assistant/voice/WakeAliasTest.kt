package cn.pocket.assistant.voice

import org.junit.Assert.*
import org.junit.Test

class WakeAliasTest {
    @Test fun homophoneAndPrimaryNameCanFormPair() {
        val detector = WakeDetector({ "胖嘟" }, aliases = { listOf("胖都") })
        assertEquals("打开空调", detector.accept("胖都，胖嘟，打开空调", 100))
    }
    @Test fun aliasesWorkAcrossCompleteSegmentsWithoutDoubleCounting() {
        val detector = WakeDetector({ "胖嘟" }, aliases = { listOf("胖都", "胖都") })
        assertNull(detector.accept("胖都", 100))
        assertEquals("", detector.accept("胖都", 200))
        assertNull(detector.accept("胖都", 300))
    }
    @Test fun resetDiscardsPreviousWakeWhenSettingsChange() {
        val detector = WakeDetector({ "小紫" }, aliases = { listOf("小子") })
        detector.accept("小紫", 100); detector.reset()
        assertNull(detector.accept("小子", 200))
    }
}
