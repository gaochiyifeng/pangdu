package cn.pocket.assistant.pet

import kotlin.random.Random

enum class PetPose(val label: String) {
    IDLE("轻轻呼吸"), OBSERVE("看看周围"), WAVE("和你打招呼"), WALK("散步中"), SIT("坐着陪你"), REST("趴着休息")
}

/** One autonomous behaviour clock, shared by native previews, overlays and live wallpaper. */
class PetBehavior(private val random: Random = Random.Default) {
    var pose = PetPose.IDLE; private set
    var time = 0f; private set
    private var remaining = 3f
    private var lastPose = PetPose.IDLE
    private var greeted = false
    private var pacing = PetPacing()
    private var betweenActions = false
    val walking get() = pose == PetPose.WALK

    fun step(seconds: Float, enabled: Boolean, dragged: Boolean = false, pacing: PetPacing = PetPacing()) {
        this.pacing = pacing
        val dt = seconds.coerceIn(0f, .1f)
        if (!enabled && !dragged) return
        time += dt
        if (dragged) { pose = PetPose.WALK; remaining = 2f; betweenActions = false; return }
        remaining -= dt
        if (remaining > 0) return
        if (!greeted) { greeted = true; choose(PetPose.WAVE); return }
        if (!betweenActions && pose != PetPose.IDLE) {
            lastPose = pose; pose = PetPose.IDLE; betweenActions = true
            remaining = pacing.intervalSeconds.coerceIn(1f, 60f); return
        }
        betweenActions = false
        val options = when (pose) {
            PetPose.REST -> listOf(PetPose.OBSERVE, PetPose.SIT)
            PetPose.SIT -> listOf(PetPose.IDLE, PetPose.REST, PetPose.WALK)
            PetPose.WALK -> listOf(PetPose.IDLE, PetPose.OBSERVE, PetPose.SIT)
            else -> listOf(PetPose.WALK, PetPose.OBSERVE, PetPose.SIT, PetPose.REST)
        }.filter { it != lastPose && (it != PetPose.WALK || pacing.activity > 0f) }
        val activeChoice = pacing.activity.coerceIn(0f, 1f)
        val next = if (PetPose.WALK in options && random.nextFloat() < activeChoice * .7f) PetPose.WALK
            else options.filter { it != PetPose.WALK }.let { calm -> calm.ifEmpty { options }.random(random) }
        choose(next)
    }

    fun react() { choose(PetPose.OBSERVE, 2.5f) }
    fun show(pose: PetPose) { choose(pose, 5f) }
    private fun choose(next: PetPose, duration: Float? = null) {
        lastPose = pose; pose = next
        remaining = duration ?: (when (next) {
            PetPose.WALK -> random.nextInt(5, 10).toFloat()
            PetPose.SIT -> random.nextInt(7, 13).toFloat()
            PetPose.REST -> random.nextInt(12, 22).toFloat()
            PetPose.WAVE, PetPose.OBSERVE -> random.nextInt(3, 5).toFloat()
            PetPose.IDLE -> random.nextInt(3, 7).toFloat()
        } * (pacing.actionSeconds.coerceIn(2f, 30f) / 8f))
    }
}
