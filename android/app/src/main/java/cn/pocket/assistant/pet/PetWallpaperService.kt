package cn.pocket.assistant.pet

import android.content.SharedPreferences
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.GestureDetector
import android.view.SurfaceHolder
import kotlin.math.*

/** Draws behind launcher icons using Android's real wallpaper layer, never fabricated app occlusion. */
class PetWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = CompanionEngine()

    inner class CompanionEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener {
        private val handler = Handler(Looper.getMainLooper())
        private val prefs = PetPreferences(this@PetWallpaperService)
        private val painter = PetLivePainter(this@PetWallpaperService)
        private val behavior = PetBehavior()
        private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var visible = false
        private var available = false
        private var last = 0L
        private var screenWidth = 1; private var screenHeight = 1
        private var x = Float.NaN
        private var direction = -1
        private var petBounds = RectF()
        private val drawFrame = Runnable { draw() }
        private fun acceptsTouch(event: MotionEvent) = PetLaunchPolicy.canInteractWithWallpaper(
            prefs.surfaceMode, visible, available, isPreview
        ) && petBounds.contains(event.x, event.y)
        private val gestures = GestureDetector(this@PetWallpaperService, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = acceptsTouch(event)
            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                if (!acceptsTouch(event)) return false
                prefs.autonomous = !prefs.autonomous; return true
            }
            override fun onDoubleTap(event: MotionEvent): Boolean {
                if (!acceptsTouch(event)) return false
                runCatching { startActivity(PetController.chatIntent(this@PetWallpaperService)) }; return true
            }
        })

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            prefs.storage.registerOnSharedPreferenceChangeListener(this)
        }
        override fun onVisibilityChanged(isVisible: Boolean) {
            visible = isVisible; last = 0
            handler.removeCallbacks(drawFrame)
            if (isVisible && available) draw()
        }
        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            screenWidth = width.coerceAtLeast(1); screenHeight = height.coerceAtLeast(1); available = true; x = Float.NaN
            backgroundPaint.shader = LinearGradient(0f, 0f, 0f, screenHeight.toFloat(), intArrayOf(Color.rgb(25, 17, 42), Color.rgb(63, 39, 81), Color.rgb(106, 78, 128)), null, Shader.TileMode.CLAMP)
            draw()
        }
        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            available = false; handler.removeCallbacks(drawFrame); super.onSurfaceDestroyed(holder)
        }
        override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
            if (key in setOf("rest_x", "rest_y", "size", "roam_range")) x = Float.NaN
            handler.removeCallbacks(drawFrame)
            if (visible && available) draw()
        }
        override fun onTouchEvent(event: MotionEvent) {
            gestures.onTouchEvent(event)
            super.onTouchEvent(event)
        }
        private fun draw() {
            handler.removeCallbacks(drawFrame)
            if (!available) return
            val now = SystemClock.elapsedRealtime()
            val dt = if (last == 0L) 0f else ((now - last) / 1000f).coerceIn(0f, .1f); last = now
            val showPet = isPreview || prefs.surfaceMode == "wallpaper"
            val enabled = showPet && visible && prefs.autonomous && !prefs.quietNow()
            behavior.step(dt, enabled, pacing = prefs.pacing())
            val density = resources.displayMetrics.density
            val width = (prefs.sizeDp * density).coerceAtMost(screenWidth.toFloat())
            val height = (prefs.sizeDp * 1.5f * density).coerceAtMost(screenHeight.toFloat())
            val maximum = (screenWidth - width).coerceAtLeast(0f)
            val homeX = maximum * prefs.restX
            if (!x.isFinite()) x = homeX
            val radius = maximum * prefs.roamRange
            val left = (homeX - radius).coerceAtLeast(0f); val right = (homeX + radius).coerceAtMost(maximum)
            if (enabled && behavior.walking) {
                x += direction * density * 20f * prefs.speed * dt
                if (x >= right) { x = right; direction = -1 }
                if (x <= left) { x = left; direction = 1 }
            } else if (enabled && behavior.pose in setOf(PetPose.REST, PetPose.SIT)) {
                // Rest where she actually stopped; changing the rest-point sliders relocates her explicitly.
                x = x.coerceIn(left, right)
            }
            val y = (screenHeight - height).coerceAtLeast(0f) * prefs.restY
            petBounds = RectF(x, y, x + width, y + height)
            var canvas: Canvas? = null
            try {
                canvas = surfaceHolder.lockCanvas()
                if (canvas != null) {
                    canvas.drawRect(0f, 0f, screenWidth.toFloat(), screenHeight.toFloat(), backgroundPaint)
                    if (showPet) painter.draw(canvas, petBounds, behavior, direction)
                }
            } catch (_: Exception) { /* Surface may disappear while the launcher changes. */ }
            finally { if (canvas != null) runCatching { surfaceHolder.unlockCanvasAndPost(canvas) } }
            if (visible && available && showPet && prefs.autonomous) handler.postDelayed(drawFrame, if (enabled) 40 else 1000)
        }
        override fun onDestroy() {
            available = false; handler.removeCallbacksAndMessages(null); prefs.storage.unregisterOnSharedPreferenceChangeListener(this)
            super.onDestroy()
        }
    }
}
