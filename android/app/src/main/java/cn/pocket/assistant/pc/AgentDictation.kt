package cn.pocket.assistant.pc

import cn.pocket.assistant.voice.DictationController
import cn.pocket.assistant.voice.DictationRecognizer
import cn.pocket.assistant.voice.DictationSession
import cn.pocket.assistant.voice.DictationTarget
import cn.pocket.assistant.voice.DictationUiState

/** A live attachment is required even for hosted reconnections to the same computer and agent. */
internal fun agentDictationTarget(
    pcId: String?, visit: String?, agent: String?, editable: Boolean
): DictationTarget? {
    if (!editable || pcId.isNullOrBlank() || visit.isNullOrBlank() || agent.isNullOrBlank()) return null
    return DictationTarget(visit, pcId, agent, false)
}

/** Deliberately has no way to invoke send(), connect(), or terminal input. */
internal fun agentDictationController(
    recognizer: DictationRecognizer,
    target: () -> DictationTarget?,
    currentDraft: () -> String,
    replaceDraft: (String) -> Unit,
    notice: (String) -> Unit,
    changed: (DictationUiState) -> Unit
): DictationController = DictationController(
    recognizer,
    target = { target() ?: DictationTarget(null, null, null, false) },
    blocked = { if (target() == null) "当前会话暂时无法听写" else null },
    append = { original, speech ->
        if (original != target()) false
        else {
            val merged = DictationSession.append(currentDraft(), speech)
            if (merged.length > 16_000) {
                notice("加入听写后将超过 16000 字，原草稿已保留。")
                false
            } else {
                replaceDraft(merged)
                true
            }
        }
    },
    notice = notice, changed = changed
)
