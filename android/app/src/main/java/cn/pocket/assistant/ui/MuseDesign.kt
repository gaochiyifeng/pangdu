package cn.pocket.assistant.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Editorial "Morning Mist" (晨光极简杂志风) visual primitives & spring motion specs.
 * Pure visual elevation without changing any functional controls or button placements.
 */
object PangduMotion {
    private val slideSpring = spring<IntOffset>(
        dampingRatio = 0.88f,
        stiffness = 460f,
    )

    fun subpageTransition(isForward: Boolean, reduceMotion: Boolean): ContentTransform {
        if (reduceMotion) {
            return fadeIn(tween(0)) togetherWith fadeOut(tween(0))
        }
        return if (isForward) {
            (slideInHorizontally(animationSpec = slideSpring) { fullWidth -> (fullWidth * 0.24f).toInt() } +
                fadeIn(tween(190, easing = FastOutSlowInEasing))) togetherWith
                (scaleOut(targetScale = 0.97f, animationSpec = tween(190, easing = FastOutSlowInEasing)) +
                    fadeOut(tween(150)))
        } else {
            (scaleIn(initialScale = 0.97f, animationSpec = tween(200, easing = FastOutSlowInEasing)) +
                fadeIn(tween(190, easing = FastOutSlowInEasing))) togetherWith
                (slideOutHorizontally(animationSpec = slideSpring) { fullWidth -> (fullWidth * 0.28f).toInt() } +
                    fadeOut(tween(150)))
        }
    }
}

/**
 * GPU-only tactile press-down spring scale (zero relayout, silky 60/120fps feedback).
 */
fun Modifier.musePressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    targetScale: Float = 0.975f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) targetScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = 620f,
        ),
        label = "muse-press-scale",
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Muse-style floating card:
 * - Light mode: pure paper white with whisper-soft diffused ambient shadow & ultra-delicate hairline edge.
 * - Dark mode: layered obsidian graphite with crisp frosted 0.7dp glass highlight edge.
 */
@Composable
fun MuseCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    containerColor: Color = MaterialTheme.colorScheme.surface,
    accentBorder: Color? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    haptic: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.luminance() < 0.4f
    val border = when {
        accentBorder != null -> BorderStroke(0.9.dp, accentBorder)
        isDark -> BorderStroke(0.7.dp, Color.White.copy(alpha = 0.075f))
        else -> BorderStroke(0.55.dp, colors.outlineVariant.copy(alpha = 0.55f))
    }
    val shadowModifier = if (isDark) {
        Modifier.shadow(
            elevation = 4.dp,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = 0.35f),
            spotColor = Color.Black.copy(alpha = 0.45f),
            clip = false,
        )
    } else {
        Modifier.shadow(
            elevation = 10.dp,
            shape = shape,
            ambientColor = Color(0xFF141824).copy(alpha = 0.045f),
            spotColor = Color(0xFF141824).copy(alpha = 0.065f),
            clip = false,
        )
    }

    val interactionSource = remember { MutableInteractionSource() }
    val hapticFeedback = LocalHapticFeedback.current
    val interactiveModifier = if (onClick != null) {
        Modifier
            .musePressScale(interactionSource = interactionSource, targetScale = 0.985f)
            .clip(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = colors.primary.copy(alpha = 0.12f)),
                onClick = {
                    if (haptic) hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            )
    } else {
        Modifier
    }

    Surface(
        modifier = modifier
            .then(shadowModifier)
            .then(interactiveModifier),
        shape = shape,
        color = containerColor,
        border = border,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
    }
}

/**
 * Muse-style squircle icon badge with soft vertical pastel gradient & subtle translucent border.
 */
@Composable
fun MuseIconBadge(
    icon: ImageVector,
    tint: Color,
    size: Int = 40,
    modifier: Modifier = Modifier,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.4f
    val fg = if (isDark) lerp(tint, Color.White, 0.34f) else tint
    val radius = RoundedCornerShape((size * 0.32f).dp)
    val gradient = Brush.verticalGradient(
        colors = if (isDark) {
            listOf(fg.copy(alpha = 0.22f), fg.copy(alpha = 0.10f))
        } else {
            listOf(tint.copy(alpha = 0.15f), tint.copy(alpha = 0.06f))
        }
    )
    Box(
        modifier = modifier
            .size(size.dp)
            .clip(radius)
            .background(gradient)
            .border(0.6.dp, fg.copy(alpha = if (isDark) 0.22f else 0.14f), radius),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size((size * 0.52f).dp),
            tint = fg,
        )
    }
}

/**
 * Editorial section label with comfortable visual rhythm.
 */
@Composable
fun MuseSectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/**
 * Soft glowing status dot (e.g. online green halo / neutral slate dot).
 */
@Composable
fun MuseStatusDot(
    online: Boolean,
    onlineColor: Color = Color(0xFF16A34A),
    offlineColor: Color = Color(0xFF94A3B8),
    size: Dp = 10.dp,
) {
    val color = if (online) onlineColor else offlineColor
    Box(modifier = Modifier.size(size), contentAlignment = Alignment.Center) {
        if (online) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(color.copy(alpha = 0.22f), CircleShape),
            )
        }
        Box(
            modifier = Modifier
                .size(size * 0.62f)
                .background(color, CircleShape),
        )
    }
}

/**
 * Minimalist breathing cold-start screen while encrypted history restores on IO.
 */
@Composable
fun MuseLoadingSplash(dark: Boolean) {
    val bg = if (dark) Color(0xFF0D0F14) else Color(0xFFF5F6FA)
    val accent = if (dark) Color(0xFFA29BFF) else Color(0xFF5243E8)
    val ink = if (dark) Color(0xFFF2F4F8) else Color(0xFF141720)
    val muted = if (dark) Color(0xFF959EB4) else Color(0xFF666E82)
    val pulseTransition = rememberInfiniteTransition(label = "splash-pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "splash-scale",
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .drawBehind {
                val r = size.minDimension * 0.65f
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(accent.copy(alpha = if (dark) 0.14f else 0.10f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.44f),
                        radius = r,
                    ),
                    radius = r,
                    center = Offset(size.width * 0.5f, size.height * 0.44f),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .graphicsLayer { scaleX = pulse; scaleY = pulse }
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(accent, if (dark) Color(0xFF7B73FF) else Color(0xFF7B6AF6))
                        )
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("胖", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("胖嘟", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ink, letterSpacing = 0.5.sp)
                Text("正在唤醒工作空间…", fontSize = 12.5.sp, color = muted)
            }
        }
    }
}
