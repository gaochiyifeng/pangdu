package cn.pocket.assistant.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.PersonalizationPreferences

object PocketColors {
    val Background = Color(0xFFF5F6FA)
    val Surface = Color.White
    val SurfaceRaised = Color(0xFFEEF1F7)
    val Border = Color(0xFFE4E8F2)
    val Cyan = Color(0xFF5243E8)
    val Violet = Color(0xFF3929B8)
    val Text = Color(0xFF141720)
    val Muted = Color(0xFF666E82)
}

@Composable
fun PocketTheme(dark: Boolean = false, accentHex: String = PersonalizationPreferences.DEFAULT_ACCENT_HEX, content: @Composable () -> Unit) {
    val isDefaultAccent = accentHex.equals(PersonalizationPreferences.DEFAULT_ACCENT_HEX, ignoreCase = true)
    val accent = remember(accentHex) {
        val normalized = PersonalizationPreferences.normalizeAccentHex(accentHex) ?: PersonalizationPreferences.DEFAULT_ACCENT_HEX
        Color(0xFF000000L or normalized.removePrefix("#").toLong(16))
    }
    // Editorial "Morning Mist" (晨光极简杂志风) light palette + deep obsidian dark palette.
    val lightPrimary = when {
        isDefaultAccent -> Color(0xFF5243E8)
        accent.luminance() > .35f -> lerp(accent, Color.Black, .42f)
        else -> accent
    }
    val lightSecondary = if (isDefaultAccent) Color(0xFF6C5CE7) else lerp(lightPrimary, Color.Black, .10f)
    val darkPrimary = if (isDefaultAccent) Color(0xFFA29BFF) else lerp(accent, Color.White, .60f)
    val darkBase = if (isDefaultAccent) Color(0xFF0D0F14) else lerp(Color(0xFF0E1016), accent, .045f)
    val darkSurface = if (isDefaultAccent) Color(0xFF161922) else lerp(darkBase, Color.White, .05f)
    val lightContainer = if (isDefaultAccent) Color(0xFFECEBFF) else lerp(Color.White, lightPrimary, .11f)
    val darkContainer = if (isDefaultAccent) Color(0xFF26234B) else lerp(darkBase, accent, .30f)
    val colors = if (dark) darkColorScheme(
        primary = darkPrimary,
        onPrimary = Color(0xFF131033),
        primaryContainer = darkContainer,
        onPrimaryContainer = if (isDefaultAccent) Color(0xFFE6E4FF) else lerp(accent, Color.White, .86f),
        secondary = if (isDefaultAccent) Color(0xFFB5B0FF) else lerp(accent, Color.White, .66f),
        onSecondary = Color(0xFF161330),
        secondaryContainer = darkContainer,
        onSecondaryContainer = Color(0xFFECEFF6),
        tertiary = if (isDefaultAccent) Color(0xFF7DD3FC) else lerp(accent, Color.White, .52f),
        onTertiary = Color(0xFF0C1E2B),
        background = darkBase,
        onBackground = Color(0xFFF2F4F8),
        surface = darkSurface,
        onSurface = Color(0xFFF2F4F8),
        surfaceVariant = Color(0xFF1E2230),
        onSurfaceVariant = Color(0xFF959EB4),
        surfaceContainer = Color(0xFF1A1E28),
        surfaceContainerLow = Color(0xFF1D212D),
        surfaceContainerHigh = Color(0xFF252A3A),
        surfaceContainerHighest = Color(0xFF2D3346),
        outline = Color(0xFF424A60),
        outlineVariant = Color(0xFF262C3C),
        surfaceTint = darkPrimary,
        error = Color(0xFFFF8E8E),
    ) else lightColorScheme(
        primary = lightPrimary,
        onPrimary = if (lightPrimary.luminance() > .22f) Color(0xFF141720) else Color.White,
        primaryContainer = lightContainer,
        onPrimaryContainer = if (isDefaultAccent) Color(0xFF3124A8) else lerp(accent, Color.Black, .30f),
        secondary = lightSecondary,
        onSecondary = if (lightSecondary.luminance() > .22f) Color(0xFF141720) else Color.White,
        secondaryContainer = Color(0xFFEEF1F8),
        onSecondaryContainer = Color(0xFF2D3448),
        tertiary = lightPrimary,
        onTertiary = if (lightPrimary.luminance() > .22f) Color(0xFF141720) else Color.White,
        background = Color(0xFFF5F6FA),
        onBackground = Color(0xFF141720),
        surface = Color.White,
        onSurface = Color(0xFF141720),
        surfaceVariant = Color(0xFFEDF0F7),
        onSurfaceVariant = Color(0xFF666E82),
        surfaceContainer = Color(0xFFF1F3F9),
        surfaceContainerLow = Color(0xFFEEF1F7),
        surfaceContainerHigh = Color(0xFFE5E9F3),
        surfaceContainerHighest = Color(0xFFDBE1EE),
        outline = Color(0xFFC5CDDE),
        outlineVariant = Color(0xFFE4E8F2),
        surfaceTint = lightPrimary,
        error = Color(0xFFDC2626),
    )
    MaterialTheme(
        colorScheme = colors,
        typography = Typography(
            headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
            headlineMedium = TextStyle(fontSize = 25.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
            headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
            titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
            titleMedium = TextStyle(fontSize = 15.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
            titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
            bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
            bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
            bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
            labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
            labelSmall = TextStyle(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.35.sp)
        ),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(10.dp),
            small = RoundedCornerShape(14.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content
    )
}

@Composable
fun PocketCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    MuseCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
fun StatusPill(text: String, active: Boolean = false, icon: ImageVector? = null) {
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val bg = if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.surfaceContainerLow
    Surface(shape = CircleShape, color = bg) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(13.dp), tint = color)
            else MuseStatusDot(online = active, onlineColor = color, offlineColor = color, size = 7.dp)
            Text(text, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
        }
    }
}

@Composable
fun PageIntro(eyebrow: String, title: String, description: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(eyebrow, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 2.sp)
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Decorative identity; motion reflects a running local request, not server connectivity. */
@Composable
fun AssistantCore(active: Boolean = false, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val phase = if (active) {
        val transition = rememberInfiniteTransition(label = "assistant-core")
        val animated by transition.animateFloat(0f, 360f, infiniteRepeatable(tween(6500, easing = LinearEasing)), label = "core-rotation")
        animated
    } else 18f
    Canvas(modifier.size(128.dp)) {
        val radius = size.minDimension / 2
        drawCircle(Brush.radialGradient(listOf(primary.copy(alpha = 0.13f), Color.Transparent), radius = radius))
        drawCircle(primary.copy(alpha = 0.13f), radius * 0.87f, style = Stroke(1.dp.toPx()))
        drawCircle(primary.copy(alpha = 0.22f), radius * 0.63f, style = Stroke(1.dp.toPx()))
        fun arc(inset: Float, start: Float, sweep: Float, color: Color, width: Float) {
            drawArc(color, start, sweep, false, topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset), style = Stroke(width, cap = StrokeCap.Round))
        }
        arc(radius * 0.13f, phase, 84f, primary, 2.dp.toPx())
        arc(radius * 0.13f, phase + 180f, 84f, primary.copy(alpha = 0.4f), 2.dp.toPx())
        arc(radius * 0.37f, -phase + 10f, 122f, secondary.copy(alpha = 0.8f), 2.dp.toPx())
        arc(radius * 0.37f, -phase + 190f, 122f, primary.copy(alpha = 0.65f), 2.dp.toPx())
        drawCircle(primary.copy(alpha = 0.1f), radius * 0.3f)
        drawCircle(primary, radius * 0.11f)
        drawCircle(Color.White.copy(alpha = 0.92f), radius * 0.045f)
    }
}
