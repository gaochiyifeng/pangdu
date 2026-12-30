package cn.pocket.assistant.pet

/** Frame-rate-independent motion shared by the overlay and deterministic tests. */
data class PetMotion(var x: Float = 0f, var direction: Int = 1) {
    fun advance(seconds: Float, maximum: Float, speed: Float): Float {
        val max = maximum.coerceAtLeast(0f)
        x = x.coerceIn(0f, max)
        if (max == 0f) return x
        x += direction * speed.coerceAtLeast(0f) * seconds.coerceIn(0f, .1f)
        if (x >= max) { x = max; direction = -1 }
        if (x <= 0) { x = 0f; direction = 1 }
        return x
    }
}
