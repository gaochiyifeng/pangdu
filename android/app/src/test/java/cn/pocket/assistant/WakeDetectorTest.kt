package cn.pocket.assistant

import cn.pocket.assistant.voice.WakeDetector
import org.junit.Assert.*
import org.junit.Test

class WakeDetectorTest {
    @Test fun doubleNameInOneSegmentReturnsCommand() { assertEquals("打开空调", WakeDetector({ "胖嘟" }).accept("胖嘟 胖嘟，打开空调", 1000)) }
    @Test fun twoCompleteSegmentsWithinWindowWake() { val d = WakeDetector({ "胖嘟" }); assertNull(d.accept("胖嘟", 100)); assertEquals("", d.accept("胖嘟", 2000)) }
    @Test fun lateSecondNameDoesNotWake() { val d = WakeDetector({ "胖嘟" }); d.accept("胖嘟", 100); assertNull(d.accept("胖嘟", 8000)) }
    @Test fun unrelatedSpeechNeverWakes() { assertNull(WakeDetector({ "胖嘟" }).accept("打开空调", 1000)) }
    @Test fun eachPairConsumedOnce() { val d = WakeDetector({ "胖嘟" }); assertEquals("", d.accept("胖嘟胖嘟", 100)); assertNull(d.accept("胖嘟", 200)) }
}
