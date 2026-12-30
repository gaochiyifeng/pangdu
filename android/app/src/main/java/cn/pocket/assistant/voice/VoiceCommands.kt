package cn.pocket.assistant.voice

enum class VoiceInterrupt { SPEECH, TASK }

/** Cancellation commands are exact phrases. Audio heard during playback can never approve an action. */
object VoiceCommands {
    /** A repeated partial "停止" can still become "停止播报". Only a final result
     * may cancel execution. Early speech-only interruption remains available. */
    fun recognizedInterrupt(text: String, name: String, partial: Boolean): VoiceInterrupt? =
        interrupt(text, name)?.takeUnless { partial && it == VoiceInterrupt.TASK }

    fun interrupt(text: String, name: String = "胖嘟"): VoiceInterrupt? {
        var value = text.replace(Regex("[\\s，。！？、,.!?]"), "").trim()
        if (name.isNotBlank() && value.startsWith(name)) value = value.removePrefix(name)
        return when (value) {
            "停止任务", "取消任务", "停止执行", "全部停止", "停止" -> VoiceInterrupt.TASK
            "停一下", "停下", "停止播报", "停止播放", "停止说话", "别说了", "不要说了", "安静一下" -> VoiceInterrupt.SPEECH
            else -> null
        }
    }
}
