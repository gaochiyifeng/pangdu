package cn.pocket.assistant.pet

import android.content.Context
import android.graphics.*
import kotlin.math.*

/**
 * High-resolution 60fps multi-part anatomical puppet rig & pose loader.
 * Loads separated anatomical layers (rig-<id>-<part>.webp) so walking, waving, looking,
 * breathing, ear-bouncing, tail-wagging, and blinking run on a single unified character rig
 * with ZERO discrete image-switching jumps or frame drops.
 */
internal class PetSprites private constructor(
    val bitmap: Bitmap,
    val fullBounds: Rect,
    private val frames: Map<String, Rect>,
    val poseBitmaps: Map<String, Bitmap>,
    val poseBounds: Map<String, Rect>,
    val rigLayers: Map<String, Bitmap>,
    val whiteModel: Bitmap? = null,
    val baseModel: Bitmap? = null,
    val animated: Boolean
) {
    fun frame(name: String): Rect = frames[name] ?: fullBounds
    fun has(name: String): Boolean = frames.containsKey(name) || poseBitmaps.containsKey(name)
    fun bitmapFor(pose: String): Bitmap = poseBitmaps[pose] ?: bitmap
    fun boundsFor(pose: String): Rect = poseBounds[pose] ?: fullBounds

    companion object {
        private val cached = mutableMapOf<String, PetSprites>()
        private val POSE_KEYS = listOf("idle", "look", "walk", "stride", "wave", "sit", "sleep", "peek")
        private val RIG_PARTS = mapOf(
            "sister" to listOf("hair-back", "leg-l", "leg-r", "torso", "arm-l", "arm-r", "head", "blink"),
            "dog" to listOf("tail", "leg-back", "leg-fl", "torso", "leg-fr", "paw-wave", "head", "blink", "ear-l", "ear-r"),
            "classic" to listOf("hair-back", "leg-l", "leg-r", "torso", "arm-r", "head", "blink")
        )

        @Synchronized
        fun get(context: Context, characterId: String = PetPreferences(context).characterId): PetSprites {
            val key = if (characterId in PetPreferences.VALID_CHARACTERS) characterId else "sister"
            cached[key]?.let { return it }

            val loaded = runCatching {
                val poseBitmaps = mutableMapOf<String, Bitmap>()
                val poseBounds = mutableMapOf<String, Rect>()
                val rigLayers = mutableMapOf<String, Bitmap>()

                for (pose in POSE_KEYS) {
                    runCatching {
                        context.assets.open("pets/$key/pose_$pose.webp").use { stream ->
                            BitmapFactory.decodeStream(stream)?.let { bmp ->
                                poseBitmaps[pose] = bmp
                                poseBounds[pose] = opaqueBounds(bmp, Rect(0, 0, bmp.width, bmp.height))
                            }
                        }
                    }
                }

                for (part in RIG_PARTS[key].orEmpty()) {
                    runCatching {
                        context.assets.open("pets/$key/rig-$key-$part.webp").use { stream ->
                            BitmapFactory.decodeStream(stream)?.let { bmp ->
                                rigLayers[part] = bmp
                            }
                        }
                    }
                }

                var whiteModel: Bitmap? = null
                var baseModel: Bitmap? = null
                runCatching {
                    context.assets.open("pets/$key/rig-white-$key.webp").use { stream ->
                        whiteModel = BitmapFactory.decodeStream(stream)
                    }
                }
                runCatching {
                    context.assets.open("pets/$key/rig-base-$key.webp").use { stream ->
                        baseModel = BitmapFactory.decodeStream(stream)
                    }
                }

                val resId = PetPreferences.avatarResId(key)
                val defaultBmp = poseBitmaps["idle"]
                    ?: baseModel
                    ?: BitmapFactory.decodeResource(context.resources, resId)
                    ?: error("Character drawable missing")
                val defaultBounds = poseBounds["idle"] ?: opaqueBounds(defaultBmp, Rect(0, 0, defaultBmp.width, defaultBmp.height))

                poseBitmaps["walk-a"] = poseBitmaps["walk"] ?: defaultBmp
                poseBounds["walk-a"] = poseBounds["walk"] ?: defaultBounds
                poseBitmaps["walk-b"] = poseBitmaps["stride"] ?: poseBitmaps["walk"] ?: defaultBmp
                poseBounds["walk-b"] = poseBounds["stride"] ?: poseBounds["walk"] ?: defaultBounds
                poseBitmaps["rest"] = poseBitmaps["sleep"] ?: defaultBmp
                poseBounds["rest"] = poseBounds["sleep"] ?: defaultBounds
                poseBitmaps["blink"] = poseBitmaps["peek"] ?: defaultBmp
                poseBounds["blink"] = poseBounds["peek"] ?: defaultBounds

                val map = mapOf(
                    "idle" to (poseBounds["idle"] ?: defaultBounds),
                    "blink" to (poseBounds["blink"] ?: defaultBounds),
                    "look" to (poseBounds["look"] ?: defaultBounds),
                    "wave" to (poseBounds["wave"] ?: defaultBounds),
                    "walk-a" to (poseBounds["walk-a"] ?: defaultBounds),
                    "walk-b" to (poseBounds["walk-b"] ?: defaultBounds),
                    "sit" to (poseBounds["sit"] ?: defaultBounds),
                    "rest" to (poseBounds["rest"] ?: defaultBounds)
                )
                PetSprites(defaultBmp, defaultBounds, map, poseBitmaps, poseBounds, rigLayers, whiteModel, baseModel, true)
            }.getOrElse {
                val fallback = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                val rect = Rect(0, 0, 64, 64)
                PetSprites(fallback, rect, mapOf("idle" to rect), emptyMap(), emptyMap(), emptyMap(), null, null, false)
            }
            cached[key] = loaded
            return loaded
        }

        @Synchronized
        fun invalidateCache() {
            cached.clear()
        }

        private fun opaqueBounds(bitmap: Bitmap, cell: Rect): Rect {
            val pixels = IntArray(cell.width() * cell.height())
            bitmap.getPixels(pixels, 0, cell.width(), cell.left, cell.top, cell.width(), cell.height())
            var left = cell.width()
            var top = cell.height()
            var right = -1
            var bottom = -1
            for (y in 0 until cell.height()) {
                for (x in 0 until cell.width()) {
                    if ((pixels[y * cell.width() + x] ushr 24) > 20) {
                        left = min(left, x)
                        right = max(right, x)
                        top = min(top, y)
                        bottom = max(bottom, y)
                    }
                }
            }
            return if (right < 0) cell else Rect(cell.left + left, cell.top + top, cell.left + right + 1, cell.top + bottom + 1)
        }
    }
}

/**
 * Shared 60fps Multi-Part Anatomical Puppet Renderer used by both IntroAnimationOverlay and PetLivePainter.
 * Renders the character from continuous joint angles (walkWeight, waveWeight, lookWeight, timeSec)
 * with ZERO discrete image swaps.
 */
internal object PuppetRigRenderer {
    private fun drawPart(
        canvas: Canvas,
        bmp: Bitmap?,
        dstRect: RectF,
        pivotXRatio: Float,
        pivotYRatio: Float,
        rotDeg: Float = 0f,
        txRatio: Float = 0f,
        tyRatio: Float = 0f,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        paint: Paint
    ) {
        if (bmp == null) return
        val px = dstRect.left + dstRect.width() * pivotXRatio
        val py = dstRect.top + dstRect.height() * pivotYRatio
        val tx = dstRect.width() * txRatio
        val ty = dstRect.height() * tyRatio
        canvas.save()
        canvas.translate(px + tx, py + ty)
        if (rotDeg != 0f) canvas.rotate(rotDeg)
        if (scaleX != 1f || scaleY != 1f) canvas.scale(scaleX, scaleY)
        canvas.translate(-px, -py)
        canvas.drawBitmap(bmp, null, dstRect, paint)
        canvas.restore()
    }

    fun drawPuppet(
        canvas: Canvas,
        characterId: String,
        sprites: PetSprites,
        dstRect: RectF,
        t: Float,
        walkWeight: Float,
        waveWeight: Float,
        lookWeight: Float,
        baseAlpha: Int,
        paint: Paint
    ): Boolean {
        val rig = sprites.rigLayers
        if (rig.isEmpty()) return false

        paint.alpha = baseAlpha
        val stepPhase = t * 7.2f
        val stepSin = sin(stepPhase)
        val stepCos = cos(stepPhase)
        val wavePhase = t * 6.8f
        val breath = sin(t * 2.5f)

        // Smooth natural blink pulse (140ms blink every ~3.4s, avoiding t=2.65s)
        val blinkCycle = (t + 0.6f) % 3.4f
        val blinkAlpha = if (blinkCycle in 0f..0.16f) {
            (sin((blinkCycle / 0.16f) * Math.PI.toFloat()) * baseAlpha).toInt().coerceIn(0, baseAlpha)
        } else 0

        when (characterId) {
            "dog" -> {
                val tailDeg = sin(t * 9.5f) * (12f + 5f * waveWeight + 4f * walkWeight)
                val legFlDeg = stepSin * 15f * walkWeight
                val legFlTy = -max(0f, stepSin) * 0.045f * walkWeight
                val legFrDeg = -stepSin * 15f * walkWeight
                val legFrTy = -max(0f, -stepSin) * 0.045f * walkWeight
                val legBackDeg = stepCos * 16f * walkWeight
                val legBackTy = -max(0f, -stepCos) * 0.038f * walkWeight

                val torsoSx = 1f + breath * 0.012f + cos(stepPhase * 2f) * 0.016f * walkWeight
                val torsoSy = 1f - breath * 0.010f - cos(stepPhase * 2f) * 0.016f * walkWeight

                // Waving paw: lowered (-22 deg) when walking/idle, smoothly raises (0..+14 deg) when waving
                val pawBaseDeg = -20f * (1f - waveWeight)
                val pawWalkSwing = stepCos * 10f * walkWeight * (1f - waveWeight)
                val pawWaveOsc = sin(wavePhase) * 14f * waveWeight
                val pawDeg = pawBaseDeg + pawWalkSwing + pawWaveOsc
                val pawTy = 0.022f * (1f - waveWeight)

                val headDeg = sin(t * 2.4f) * (2.2f + 2.5f * lookWeight) + stepSin * 2.8f * walkWeight + sin(wavePhase * 0.5f) * 2.5f * waveWeight
                val headTy = -abs(stepSin) * 0.012f * walkWeight
                val earBounce = sin(stepPhase - 0.55f) * walkWeight + sin(t * 3.2f - 0.4f) * (0.4f + 0.6f * waveWeight)
                val earLDeg = -earBounce * 9f
                val earRDeg = earBounce * 9f
                val earTy = -abs(earBounce) * 0.018f

                drawPart(canvas, rig["tail"], dstRect, 0.71f, 0.77f, rotDeg = tailDeg, paint = paint)
                drawPart(canvas, rig["leg-back"], dstRect, 0.63f, 0.76f, rotDeg = legBackDeg, tyRatio = legBackTy, paint = paint)
                drawPart(canvas, rig["leg-fl"], dstRect, 0.36f, 0.77f, rotDeg = legFlDeg, tyRatio = legFlTy, paint = paint)
                drawPart(canvas, rig["torso"], dstRect, 0.49f, 0.73f, scaleX = torsoSx, scaleY = torsoSy, paint = paint)
                drawPart(canvas, rig["leg-fr"], dstRect, 0.52f, 0.73f, rotDeg = legFrDeg, tyRatio = legFrTy, paint = paint)
                drawPart(canvas, rig["paw-wave"], dstRect, 0.29f, 0.63f, rotDeg = pawDeg, tyRatio = pawTy, paint = paint)
                drawPart(canvas, rig["head"], dstRect, 0.48f, 0.48f, rotDeg = headDeg, tyRatio = headTy, paint = paint)
                if (blinkAlpha > 4) {
                    paint.alpha = blinkAlpha
                    drawPart(canvas, rig["blink"], dstRect, 0.48f, 0.48f, rotDeg = headDeg, tyRatio = headTy, paint = paint)
                    paint.alpha = baseAlpha
                }
                drawPart(canvas, rig["ear-l"], dstRect, 0.30f, 0.18f, rotDeg = earLDeg, tyRatio = earTy, paint = paint)
                drawPart(canvas, rig["ear-r"], dstRect, 0.64f, 0.19f, rotDeg = earRDeg, tyRatio = earTy, paint = paint)
            }
            "classic" -> {
                val hairDeg = sin(t * 2.6f - 0.5f) * (2.5f + 2f * walkWeight)
                val legLDeg = stepSin * 11f * walkWeight
                val legLTy = -max(0f, stepSin) * 0.03f * walkWeight
                val legRDeg = -stepSin * 11f * walkWeight
                val legRTy = -max(0f, -stepSin) * 0.03f * walkWeight
                val torsoSx = 1f + breath * 0.01f
                val torsoSy = 1f - breath * 0.008f
                val armRDeg = -16f * (1f - waveWeight) + stepCos * 6f * walkWeight * (1f - waveWeight) + sin(wavePhase) * 11f * waveWeight
                val headDeg = sin(t * 2.0f) * (1.6f + 2.2f * lookWeight) + sin(wavePhase * 0.5f) * 1.8f * waveWeight

                drawPart(canvas, rig["hair-back"], dstRect, 0.50f, 0.24f, rotDeg = hairDeg, paint = paint)
                drawPart(canvas, rig["leg-l"], dstRect, 0.48f, 0.62f, rotDeg = legLDeg, tyRatio = legLTy, paint = paint)
                drawPart(canvas, rig["leg-r"], dstRect, 0.52f, 0.62f, rotDeg = legRDeg, tyRatio = legRTy, paint = paint)
                drawPart(canvas, rig["torso"], dstRect, 0.50f, 0.56f, scaleX = torsoSx, scaleY = torsoSy, paint = paint)
                drawPart(canvas, rig["arm-r"], dstRect, 0.415f, 0.33f, rotDeg = armRDeg, paint = paint)
                drawPart(canvas, rig["head"], dstRect, 0.50f, 0.22f, rotDeg = headDeg, paint = paint)
                if (blinkAlpha > 4) {
                    paint.alpha = blinkAlpha
                    drawPart(canvas, rig["blink"], dstRect, 0.50f, 0.22f, rotDeg = headDeg, paint = paint)
                    paint.alpha = baseAlpha
                }
            }
            else -> {
                // fallback humanoid rig
                val hairDeg = sin(t * 2.8f - 0.55f) * (2.8f + 2.2f * walkWeight)
                val hairSx = 1f + cos(t * 2.8f - 0.55f) * 0.015f
                val legLDeg = stepSin * 14f * walkWeight
                val legLTy = -max(0f, stepSin) * 0.042f * walkWeight
                val legRDeg = -stepSin * 14f * walkWeight
                val legRTy = -max(0f, -stepSin) * 0.042f * walkWeight
                val torsoSx = 1f + breath * 0.012f + cos(stepPhase * 2f) * 0.012f * walkWeight
                val torsoSy = 1f - breath * 0.010f - cos(stepPhase * 2f) * 0.012f * walkWeight
                val armLDeg = stepSin * 9f * walkWeight + sin(t * 2.2f) * 2.5f
                val armRDeg = -18f * (1f - waveWeight) + stepCos * 8f * walkWeight * (1f - waveWeight) + sin(wavePhase) * 12f * waveWeight
                val headDeg = sin(t * 2.1f) * (1.8f + 2.4f * lookWeight) + stepSin * 2.0f * walkWeight + sin(wavePhase * 0.5f) * 2.2f * waveWeight
                val headTy = -abs(stepSin) * 0.008f * walkWeight

                drawPart(canvas, rig["hair-back"], dstRect, 0.50f, 0.30f, rotDeg = hairDeg, scaleX = hairSx, paint = paint)
                drawPart(canvas, rig["leg-l"], dstRect, 0.46f, 0.70f, rotDeg = legLDeg, tyRatio = legLTy, paint = paint)
                drawPart(canvas, rig["leg-r"], dstRect, 0.54f, 0.70f, rotDeg = legRDeg, tyRatio = legRTy, paint = paint)
                drawPart(canvas, rig["torso"], dstRect, 0.50f, 0.68f, scaleX = torsoSx, scaleY = torsoSy, paint = paint)
                drawPart(canvas, rig["arm-l"], dstRect, 0.58f, 0.48f, rotDeg = armLDeg, paint = paint)
                drawPart(canvas, rig["arm-r"], dstRect, 0.37f, 0.49f, rotDeg = armRDeg, paint = paint)
                drawPart(canvas, rig["head"], dstRect, 0.50f, 0.44f, rotDeg = headDeg, tyRatio = headTy, paint = paint)
                if (blinkAlpha > 4) {
                    paint.alpha = blinkAlpha
                    drawPart(canvas, rig["blink"], dstRect, 0.50f, 0.44f, rotDeg = headDeg, tyRatio = headTy, paint = paint)
                    paint.alpha = baseAlpha
                }
            }
        }
        return true
    }
}

/**
 * 60fps continuous multi-part character painter for Desktop Pet & Settings Preview.
 */
internal class PetLivePainter(private val context: Context) {
    private val prefs = PetPreferences(context)
    private var loadedCharacter = prefs.characterId
    private var sprites = PetSprites.get(context, loadedCharacter)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val effectPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val petalPath = Path()

    private var lastTime = -1f
    private var smoothWalk = 0f
    private var smoothWave = 0f
    private var smoothLook = 0f
    private var smoothSit = 0f
    private var smoothRest = 0f
    private var smoothFlip = 1f

    val hasAtlas: Boolean get() = sprites.animated

    private fun approach(current: Float, target: Float, rate: Float): Float {
        return current + (target - current) * rate.coerceIn(0f, 1f)
    }

    fun draw(canvas: Canvas, bounds: RectF, behavior: PetBehavior, direction: Int = 1) {
        val wantedChar = prefs.characterId
        if (wantedChar != loadedCharacter) {
            loadedCharacter = wantedChar
            sprites = PetSprites.get(context, loadedCharacter)
        }
        val t = behavior.time
        val dt = if (lastTime < 0f || t < lastTime) 0.016f else (t - lastTime).coerceIn(0.001f, 0.1f)
        lastTime = t
        val rate = (1f - exp(-dt * 8f)).coerceIn(0.04f, 1f)

        val pose = behavior.pose
        smoothWalk = approach(smoothWalk, if (pose == PetPose.WALK) 1f else 0f, rate)
        smoothWave = approach(smoothWave, if (pose == PetPose.WAVE) 1f else 0f, rate)
        smoothLook = approach(smoothLook, if (pose == PetPose.OBSERVE) 1f else 0f, rate)
        smoothSit = approach(smoothSit, if (pose == PetPose.SIT) 1f else 0f, rate)
        smoothRest = approach(smoothRest, if (pose == PetPose.REST) 1f else 0f, rate)

        val targetFlip = if (pose == PetPose.WALK && direction < 0) -1f else 1f
        smoothFlip = approach(smoothFlip, targetFlip, (1f - exp(-dt * 11f)).coerceIn(0.06f, 1f))
        val flipSign = if (abs(smoothFlip) < 0.15f) (if (targetFlip < 0f) -0.15f else 0.15f) else smoothFlip

        val cx = bounds.centerX()
        val floorY = bounds.bottom - bounds.height() * 0.05f
        val drawH = bounds.height() * 0.88f
        val drawW = drawH * (400f / 460f)

        val walkBounce = abs(sin(t * 7.2f)) * bounds.height() * 0.028f * smoothWalk
        val idleSwayX = sin(t * 1.4f) * bounds.width() * 0.01f * (1f - smoothRest * 0.7f)

        // 1. Soft ground shadow
        val shadowW = drawW * 0.48f
        val shadowH = bounds.height() * 0.038f
        effectPaint.style = Paint.Style.FILL
        effectPaint.color = if (loadedCharacter == "dog") Color.argb(46, 80, 120, 210) else Color.argb(46, 130, 75, 180)
        canvas.drawOval(
            RectF(cx + idleSwayX - shadowW / 2f, floorY - shadowH / 2f, cx + idleSwayX + shadowW / 2f, floorY + shadowH / 2f),
            effectPaint
        )

        canvas.save()
        canvas.translate(cx + idleSwayX, floorY - walkBounce)
        canvas.scale(flipSign, 1f)
        val dstRect = RectF(-drawW / 2f, -drawH, drawW / 2f, 0f)

        if (pose == PetPose.SIT || pose == PetPose.REST) {
            val poseKey = if (pose == PetPose.SIT) "sit" else "sleep"
            val bmp = sprites.bitmapFor(poseKey)
            val breath = sin(t * 2.0f) * 0.012f
            canvas.scale(1f + breath, 1f - breath)
            bitmapPaint.alpha = 255
            canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
        } else {
            val drawn = PuppetRigRenderer.drawPuppet(
                canvas = canvas,
                characterId = loadedCharacter,
                sprites = sprites,
                dstRect = dstRect,
                t = t,
                walkWeight = smoothWalk,
                waveWeight = smoothWave,
                lookWeight = smoothLook,
                baseAlpha = 255,
                paint = bitmapPaint
            )
            if (!drawn) {
                bitmapPaint.alpha = 255
                canvas.drawBitmap(sprites.bitmap, null, dstRect, bitmapPaint)
            }
        }
        canvas.restore()

        drawAmbientParticles(canvas, cx + idleSwayX, floorY - drawH * 0.52f - walkBounce, drawW, drawH, t)
    }

    private fun drawAmbientParticles(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        charW: Float,
        charH: Float,
        t: Float
    ) {
        effectPaint.style = Paint.Style.FILL
        val count = if (smoothWave > 0.2f) 6 else 4
        for (i in 0 until count) {
            val phase = t * 1.15f + i * 1.57f
            val orbitX = sin(phase + i * 0.7f) * (charW * 0.48f)
            val cycleY = ((t * 0.35f + i * 0.23f) % 1f)
            val py = if (loadedCharacter == "dog") {
                centerY + charH * (0.35f - cycleY * 0.85f)
            } else {
                centerY + charH * (-0.42f + cycleY * 0.85f)
            }
            val px = centerX + orbitX
            val edgeFade = sin(cycleY * Math.PI.toFloat()).coerceIn(0f, 1f)
            val alpha = (edgeFade * (135 + smoothWave * 80)).toInt().coerceIn(0, 220)
            if (alpha <= 8) continue

            if (loadedCharacter == "dog") {
                effectPaint.color = if (i % 2 == 0) Color.argb(alpha, 130, 220, 255) else Color.argb(alpha, 255, 215, 110)
                val r = charW * (0.020f + 0.007f * sin(phase * 2f))
                canvas.drawCircle(px, py, r, effectPaint)
            } else {
                effectPaint.color = if (i % 2 == 0) Color.argb(alpha, 210, 125, 255) else Color.argb(alpha, 255, 155, 200)
                val r = charW * 0.025f
                canvas.save()
                canvas.translate(px, py)
                canvas.rotate(phase * 55f)
                petalPath.reset()
                petalPath.moveTo(0f, -r)
                petalPath.quadTo(r * 0.85f, 0f, 0f, r)
                petalPath.quadTo(-r * 0.85f, 0f, 0f, -r)
                canvas.drawPath(petalPath, effectPaint)
                canvas.restore()
            }
        }
    }
}
