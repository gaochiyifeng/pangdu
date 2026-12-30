package cn.pocket.assistant.pet

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

class PetLiveView(context: Context) : View(context) {
    val behavior = PetBehavior()
    private val preferences = PetPreferences(context)
    private val painter = PetLivePainter(context)
    private var active = true
    private var autonomous = true
    private var externalClock = false
    private var direction = 1
    private var lastFrame = 0L
    var onPose: ((String) -> Unit)? = null
    private var lastPose = ""

    init { setWillNotDraw(false); contentDescription = "胖嘟动态角色" }
    fun setAutonomous(enabled: Boolean) { autonomous = enabled; postInvalidateOnAnimation() }
    fun setRendering(enabled: Boolean) { active = enabled; lastFrame = 0L; if (enabled) postInvalidateOnAnimation() }
    fun advance(seconds: Float, enabled: Boolean, dragged: Boolean, direction: Int) {
        externalClock = true; this.direction = direction
        behavior.step(seconds, enabled, dragged, preferences.pacing()); postInvalidateOnAnimation()
    }
    fun react() { behavior.react(); postInvalidateOnAnimation() }
    fun show(pose: PetPose) { behavior.show(pose); postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.elapsedRealtime()
        if (!externalClock && active) behavior.step(if (lastFrame == 0L) 0.016f else (now - lastFrame) / 1000f, autonomous, pacing = preferences.pacing())
        lastFrame = now
        painter.draw(canvas, RectF(0f, 0f, width.toFloat(), height.toFloat()), behavior, direction)
        val label = if (!autonomous && !externalClock) "已暂停动作" else behavior.pose.label
        if (label != lastPose) { lastPose = label; onPose?.invoke(label) }
        if (active && !externalClock && autonomous) postInvalidateOnAnimation()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); lastFrame = 0; postInvalidateOnAnimation() }
    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); if (visibility == VISIBLE) { lastFrame = 0; postInvalidateOnAnimation() } }
}
