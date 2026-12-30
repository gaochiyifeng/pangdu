package cn.pocket.assistant.pet

import kotlin.math.abs

/**
 * Pure Kotlin physics engine for desktop pet (T20-06).
 * No Android dependencies; testable on standard JVM.
 */
class PetPhysics(
    val screenWidth: Float = 1080f,
    val screenHeight: Float = 2400f,
    val navBarHeight: Float = 120f,
    val gravity: Float = 1400f,           // dp/s²
    val bounceRestitution: Float = 0.35f,  // 落地弹性系数
    val minBounceVelocity: Float = 80f,   // 低于此速度停止弹跳
    val edgeRestitution: Float = 0.5f,    // 碰到左右边缘弹性
    val springStiffness: Float = 600f,    // 拖拽跟手弹簧刚度
    val springDamping: Float = 40f        // 阻尼
) {
    var x: Float = screenWidth / 2f
    var y: Float = screenHeight - navBarHeight - 150f
    var vx: Float = 0f
    var vy: Float = 0f

    var petWidth: Float = 120f
    var petHeight: Float = 120f

    var isGrabbed: Boolean = false
    var isFalling: Boolean = false
    var isPeeking: Boolean = false
    var bounceCount: Int = 0

    val groundY: Float get() = screenHeight - navBarHeight - petHeight

    fun grab(touchX: Float, touchY: Float) {
        isGrabbed = true
        isFalling = false
        isPeeking = false
        x = touchX - petWidth / 2f
        y = touchY - petHeight / 2f
        vx = 0f
        vy = 0f
        bounceCount = 0
    }

    fun release(flingVx: Float = 0f, flingVy: Float = 0f) {
        isGrabbed = false
        vx = flingVx.coerceIn(-3000f, 3000f)
        vy = flingVy.coerceIn(-3000f, 3000f)

        // T20-06: 贴边：松手时离左右边 24dp 以内，就吸附到边上播 peek
        if (x <= 24f) {
            x = 0f
            vx = 0f
            vy = 0f
            isPeeking = true
            isFalling = false
            return
        } else if (x + petWidth >= screenWidth - 24f) {
            x = screenWidth - petWidth
            vx = 0f
            vy = 0f
            isPeeking = true
            isFalling = false
            return
        }

        isFalling = y < groundY
    }

    fun step(dt: Float) {
        if (isGrabbed || isPeeking) return

        if (y < groundY || vy < 0f) {
            isFalling = true
            vy += gravity * dt
            x += vx * dt
            y += vy * dt

            // 水平摩擦力衰减 4%/s
            vx *= (1f - 0.04f * dt)

            // 碰到左右边缘反弹
            if (x < 0f) {
                x = 0f
                vx = -vx * edgeRestitution
            } else if (x + petWidth > screenWidth) {
                x = screenWidth - petWidth
                vx = -vx * edgeRestitution
            }

            // 落地判断
            if (y >= groundY) {
                y = groundY
                if (abs(vy) > minBounceVelocity) {
                    vy = -vy * bounceRestitution
                    bounceCount++
                } else {
                    vy = 0f
                    vx = 0f
                    isFalling = false
                }
            }
        } else {
            y = groundY
            vy = 0f
            isFalling = false
        }
    }
}
