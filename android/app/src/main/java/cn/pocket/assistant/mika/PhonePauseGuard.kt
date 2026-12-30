package cn.pocket.assistant.mika

import com.wangzan101.mika.core.access.AppAccessDenied
import cn.pocket.assistant.mika.core.MikaControlRuntime
import org.json.JSONObject

/** Recheck immediately before native dispatch, including waits inside a single Mika action. */
object PhonePauseGuard {
    fun wrap(
        delegate: PhoneActionGate,
        isPaused: () -> Boolean,
        currentEpoch: () -> Long,
        observedEpoch: () -> Long,
        actionEpoch: () -> Long = observedEpoch,
    ): PhoneActionGate = PhoneActionGate { operation, packageName, arguments ->
        val current = currentEpoch()
        if (operation != PhoneOperation.READ &&
            (isPaused() || current != observedEpoch() || current != actionEpoch()))
            throw AppAccessDenied("app_access_resume_requires_observation", packageName)
        // Permission checks must still run after resume and for reads; pause is never a grant.
        delegate.check(operation, packageName, arguments)
    }

    /** Only a full observation explicitly requested by the model can unlock writes after resume.
     * The host additionally checks that its action epoch is unchanged and the task is not paused.
     */
    fun isFreshObservation(tool: String, result: MikaControlRuntime.Result): Boolean {
        if (tool != "phone_observe" || result.stopped || result.outcome != null) return false
        val json = runCatching { JSONObject(result.json) }.getOrNull() ?: return false
        if (!json.optBoolean("ok", false)) return false
        val screen = json.optJSONObject("screen") ?: json
        if (screen.optString("snapshotId").isBlank() || screen.optBoolean("screenChangedDuringRead") ||
            screen.optBoolean("protected") || screen.optString("captureError").isNotBlank() ||
            screen.optJSONObject("opened")?.optBoolean("onUserScreen") == true) return false
        val elements = screen.optJSONArray("elements") ?: return false
        val readable = (!screen.has("readable") || screen.optBoolean("readable")) && elements.length() > 0
        // A fresh empty task display still allows the model to explicitly launch an app next;
        // native dispatch independently rejects coordinates when there is no identified app.
        val emptyTaskDisplay = screen.optString("currentApp").isBlank() && elements.length() == 0 &&
            screen.optBoolean("readable", true)
        // Custom-drawn apps may be controlled through the image actually returned to the model.
        return readable || emptyTaskDisplay || result.images.any { it.isNotEmpty() }
    }
}
