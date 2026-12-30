package cn.pocket.assistant

import cn.pocket.assistant.voice.*
import org.junit.Assert.*
import org.junit.Test

class VoiceCommandsTest {
    @Test fun namesAndSpacingDoNotBlockAnExplicitInterrupt() {
        assertEquals(VoiceInterrupt.SPEECH, VoiceCommands.interrupt("小紫，停 一下。", "小紫"))
        assertEquals(VoiceInterrupt.TASK, VoiceCommands.interrupt("胖嘟，取消任务"))
    }
    @Test fun approvalAndQuotedCommandsNeverBecomeInterrupts() {
        for (text in listOf("允许本次", "同意本次", "不要停止任务", "他说停止任务", "请问停止播放是什么意思")) assertNull(VoiceCommands.interrupt(text))
    }
    @Test fun speechAndTaskCancellationAreSeparate() {
        assertEquals(VoiceInterrupt.SPEECH, VoiceCommands.interrupt("停止播报"))
        assertEquals(VoiceInterrupt.TASK, VoiceCommands.interrupt("停止执行"))
    }
}
