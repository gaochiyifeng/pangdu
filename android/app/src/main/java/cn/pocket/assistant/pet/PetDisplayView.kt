package cn.pocket.assistant.pet

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout

/** The default is the illustrated character. Imported GLB is an explicit optional display mode. */
class PetDisplayView(context: Context) : FrameLayout(context) {
    private val preferences = PetPreferences(context)
    private val live = if (PetPreferences(context).visualMode != "glb") PetLiveView(context) else null
    private val web = if (live == null) PetWebView(context) else null
    private val threeBehavior = PetBehavior()
    var interceptTouches = false
    var onRenderStatus: ((String) -> Unit)? = null
        set(value) { field = value; web?.onRenderStatus = value }
    var onPose: ((String) -> Unit)? = null
        set(value) { field = value; live?.onPose = value }
    val walking get() = live?.behavior?.walking ?: threeBehavior.walking
    init { addView(live ?: web!!, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
    override fun onInterceptTouchEvent(event: MotionEvent?) = interceptTouches || super.onInterceptTouchEvent(event)
    fun advance(seconds: Float, autonomous: Boolean, dragged: Boolean, direction: Int) {
        if (live != null) live.advance(seconds, autonomous, dragged, direction)
        else { threeBehavior.step(seconds, autonomous, dragged, preferences.pacing()); web?.setMotion(threeBehavior.walking && (autonomous || dragged), direction) }
    }
    fun setPreviewPlaying(playing: Boolean) { live?.setAutonomous(playing); web?.setMotion(playing, 1) }
    fun setRendering(active: Boolean) { live?.setRendering(active); web?.setRendering(active) }
    fun react() { live?.react() }
    fun show(pose: PetPose) { live?.show(pose) }
    fun turn(radians: Float) { web?.turn(radians) }
    fun destroy() { live?.setRendering(false); web?.destroy(); removeAllViews() }
}
