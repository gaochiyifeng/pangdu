package cn.pocket.assistant.voice

import cn.pocket.assistant.ConversationRoute
import cn.pocket.assistant.SessionHistory
import cn.pocket.assistant.StoredState

internal enum class VoiceMode { WAKE, CALL, LISTEN, CALIBRATE }
internal enum class VoiceDelivery { IGNORE, DRAFT, SUBMIT }
internal enum class VoiceTargetChange { NONE, REARM_WAKE, END }

/** One immutable capture intent. A later setting can withdraw auto-send but cannot grant it
 * retroactively to audio that was recorded as a draft. Only the main thread replaces this. */
internal data class VoiceRequest(val mode: VoiceMode, val target: DictationTarget, val autoSendAtStart: Boolean) {
    val continuous get() = mode == VoiceMode.WAKE || mode == VoiceMode.CALL

    fun canSwitchTo(next: VoiceMode, busy: Boolean): Boolean =
        !busy && mode != VoiceMode.CALL && mode != VoiceMode.CALIBRATE && next != VoiceMode.CALIBRATE

    fun targetChange(current: DictationTarget, busy: Boolean): VoiceTargetChange = when {
        mode == VoiceMode.CALIBRATE || current == target -> VoiceTargetChange.NONE
        mode == VoiceMode.WAKE && !busy -> VoiceTargetChange.REARM_WAKE
        else -> VoiceTargetChange.END
    }

    fun delivery(current: DictationTarget, autoSendNow: Boolean): VoiceDelivery = when {
        current != target || mode == VoiceMode.CALIBRATE -> VoiceDelivery.IGNORE
        mode == VoiceMode.LISTEN && !(autoSendAtStart && autoSendNow) -> VoiceDelivery.DRAFT
        else -> VoiceDelivery.SUBMIT
    }

    /** Recheck the exact live route at submission, independently of recognition callbacks. */
    fun acceptsRoute(state: StoredState, current: DictationTarget): Boolean {
        if (mode == VoiceMode.CALIBRATE || current != target ||
            target.connection != state.selectedConnection || target.model != state.selectedModel ||
            target.conversation != state.activeConversationKey) return false
        val connection = target.connection ?: return false
        val model = target.model ?: return false
        val key = target.conversation ?: return true // sessionKey may create the first conversation.
        return key in state.sessions && key !in state.archivedConversationKeys && key !in state.readOnlyConversationKeys &&
            SessionHistory.route(state, key) == ConversationRoute(connection, model, target.control)
    }
}
