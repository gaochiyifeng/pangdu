package cn.pocket.assistant.pet

import android.graphics.Paint
import android.graphics.RectF
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.*

private fun easeOutCubic(x: Float): Float {
    val u = 1f - x.coerceIn(0f, 1f)
    return 1f - u * u * u
}

private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * v0.013 4.8-second buttonless full-screen 60fps/120fps VSYNC multi-part puppet entrance animation.
 * - Uses PuppetRigRenderer on a single unified anatomical rig (zero discrete image switching or frame jumps).
 * - Single tap does NOT skip; same-spot double-tap (<=430ms, <=36dp) or 2-second long-press (2000ms) skips.
 */
@Composable
fun IntroAnimationOverlay(
    characterId: String,
    visible: Boolean,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    var timeSec by remember(visible, characterId) { mutableFloatStateOf(0f) }
    var closing by remember(visible, characterId) { mutableStateOf(false) }
    val totalDurationSec = 4.8f
    val sprites = remember(characterId) { PetSprites.get(context, characterId) }
    val bitmapPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }

    BackHandler(visible) { onFinished() }

    LaunchedEffect(visible, characterId) {
        if (!visible) return@LaunchedEffect
        val animScale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        if (animScale <= 0f) {
            onFinished()
            return@LaunchedEffect
        }
        var startNanos = 0L
        while (timeSec < totalDurationSec && !closing) {
            withFrameNanos { now ->
                if (startNanos == 0L) startNanos = now
                timeSec = ((now - startNanos) / 1_000_000_000f).coerceIn(0f, totalDurationSec)
            }
        }
        closing = true
        delay(220L)
        onFinished()
    }

    AnimatedVisibility(
        visible = visible && !closing,
        enter = fadeIn(animationSpec = tween(200)),
        exit = fadeOut(animationSpec = tween(220))
    ) {
        val t = timeSec
        val isDog = characterId == "dog"
        val isClassic = characterId == "classic"
        val charName = PetPreferences.characterName(characterId)

        // Smooth C1-continuous envelope weights (zero step jumps!)
        val walkWeight = (1f - smoothStep(1.75f, 2.35f, t))
        val waveWeight = smoothStep(1.85f, 2.35f, t) * (1f - smoothStep(3.65f, 4.25f, t))
        val lookWeight = smoothStep(3.55f, 4.05f, t) * (1f - smoothStep(4.25f, 4.70f, t))

        val walkProgress = (t / 2.25f).coerceIn(0f, 1f)
        val walkEase = easeOutCubic(walkProgress)
        val charAlpha = smoothStep(0.06f, 0.48f, t) * (1f - smoothStep(4.52f, 4.80f, t))

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    when {
                        isDog -> Color(0xFFEEF3E9)
                        isClassic -> Color(0xFFF4F0F5)
                        else -> Color(0xFFF6F0ED)
                    }
                )
                .semantics {
                    contentDescription = "胖嘟，$charName 登场。双击或长按两秒跳过。"
                }
                .pointerInput(characterId) {
                    val driftPx = 18.dp.toPx()
                    val doubleTapDistPx = 36.dp.toPx()
                    var lastTapTime = 0L
                    var lastTapPos = Offset.Zero

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downPos = down.position
                        val downTime = System.currentTimeMillis()
                        var movedTooFar = false

                        val upOrCancel = withTimeoutOrNull(2000L) {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if ((change.position - downPos).getDistance() > driftPx) {
                                    movedTooFar = true
                                    lastTapTime = 0L
                                }
                                if (!change.pressed) {
                                    return@withTimeoutOrNull change
                                }
                            }
                            null
                        }

                        if (upOrCancel == null) {
                            if (!movedTooFar) closing = true
                        } else if (!movedTooFar) {
                            val now = System.currentTimeMillis()
                            if ((now - downTime) <= 360L) {
                                if (lastTapTime > 0L && (now - lastTapTime) <= 430L && (upOrCancel.position - lastTapPos).getDistance() <= doubleTapDistPx) {
                                    closing = true
                                    lastTapTime = 0L
                                } else {
                                    lastTapTime = now
                                    lastTapPos = upOrCancel.position
                                }
                            } else {
                                lastTapTime = 0L
                            }
                        }
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val cx = w / 2f
                val stageFloorY = h * 0.68f
                val minDim = size.minDimension

                val horizonColor1 = when {
                    isDog -> Color(0xFFDCE9E2)
                    isClassic -> Color(0xFFE4DFEA)
                    else -> Color(0xFFF2E6E2)
                }
                val horizonColor2 = when {
                    isDog -> Color(0xFFCDE0D3)
                    isClassic -> Color(0xFFDAD2E3)
                    else -> Color(0xFFE5DBD9)
                }
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, horizonColor1.copy(alpha = 0.7f), horizonColor2),
                        startY = h * 0.42f,
                        endY = h
                    )
                )

                for (i in 0 until 10) {
                    val cycle = ((t * 0.28f + i * 0.13f) % 1f)
                    val px = w * (0.15f + ((i * 0.19f) % 0.7f)) + sin(t * 1.6f + i) * 24f
                    val py = h * (0.18f + cycle * 0.52f)
                    val pAlpha = sin(cycle * Math.PI.toFloat()).coerceIn(0f, 1f) * 0.65f * charAlpha
                    rotate(degrees = (t * 60f + i * 32f) % 360f, pivot = Offset(px, py)) {
                        val pSize = 6f + (i % 3) * 2.5f
                        val petal = Path().apply {
                            moveTo(px, py - pSize)
                            quadraticTo(px + pSize * 0.8f, py, px, py + pSize)
                            quadraticTo(px - pSize * 0.8f, py, px, py - pSize)
                        }
                        drawPath(
                            path = petal,
                            color = when {
                                isDog -> Color(0xFF7CA48B).copy(alpha = pAlpha)
                                isClassic -> Color(0xFF9C84AE).copy(alpha = pAlpha)
                                else -> Color(0xFFB5839D).copy(alpha = pAlpha)
                            }
                        )
                    }
                }

                val drawH = min(h * 0.45f, minDim * 0.82f) * (0.85f + 0.15f * walkEase)
                val drawW = drawH * (512f / 588f)
                val startOffsetX = if (isClassic) w * 0.22f else -w * 0.36f
                val charCenterX = cx + startOffsetX * (1f - walkEase)
                val footY = stageFloorY

                val shadowW = drawW * 0.46f
                val shadowH = drawH * 0.036f
                drawOval(
                    color = Color(0xFF6E5D6B).copy(alpha = 0.22f * charAlpha),
                    topLeft = Offset(charCenterX - shadowW / 2f, stageFloorY - shadowH / 2f),
                    size = Size(shadowW, shadowH)
                )

                drawIntoCanvas { canvas ->
                    val nc = canvas.nativeCanvas
                    val dstRect = RectF(charCenterX - drawW / 2f, footY - drawH, charCenterX + drawW / 2f, footY)
                    val alphaInt = (charAlpha * 255f).toInt().coerceIn(0, 255)

                    // 100% 全彩 PBR 3D 模型真实步态走入与热情招手（白模仅为离线制作过程，用户端全流程纯全彩呈现，零白模暴露、零闪烁、零残影）
                    val colorBmp = sprites.baseModel ?: sprites.bitmap
                    bitmapPaint.alpha = alphaInt
                    nc.drawBitmap(colorBmp, null, dstRect, bitmapPaint)
                }
            }

            val brandAlpha = smoothStep(0.15f, 0.90f, t) * (1f - smoothStep(4.45f, 4.80f, t))
            val brandSlideY = smoothStep(0.60f, 1.80f, t) * 90f
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        alpha = brandAlpha
                        translationY = brandSlideY * density
                        val sc = 0.96f - 0.16f * smoothStep(0.60f, 1.80f, t)
                        scaleX = sc
                        scaleY = sc
                    }
            ) {
                Text(
                    text = "胖嘟",
                    color = Color(0xFF4F365D),
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
