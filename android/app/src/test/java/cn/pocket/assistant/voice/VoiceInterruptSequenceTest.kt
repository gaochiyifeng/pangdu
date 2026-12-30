package cn.pocket.assistant.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceInterruptSequenceTest {
    @Test fun repeatedPartialStopCannotTurnSpeechOnlyIntoTaskCancellation() {
        val stream = listOf("停止" to true, "停止" to true, "停止播" to true, "停止播报" to false)
        val commands = stream.mapNotNull { (text, partial) ->
            VoiceCommands.recognizedInterrupt(text, "胖嘟", partial)
        }
        assertEquals(listOf(VoiceInterrupt.SPEECH), commands)
    }

    @Test fun onlyAFinalExplicitTaskCommandMayStopExecution() {
        for (phrase in listOf("停止", "取消任务", "停止执行", "全部停止", "胖嘟，停止任务")) {
            repeat(4) { assertNull(VoiceCommands.recognizedInterrupt(phrase, "胖嘟", partial = true)) }
            assertEquals(VoiceInterrupt.TASK, VoiceCommands.recognizedInterrupt(phrase, "胖嘟", partial = false))
        }
        assertNull(VoiceCommands.recognizedInterrupt("停止播放这个词是什么意思", "胖嘟", partial = false))
        assertEquals(VoiceInterrupt.SPEECH, VoiceCommands.recognizedInterrupt("停一下", "胖嘟", partial = true))
    }
}
