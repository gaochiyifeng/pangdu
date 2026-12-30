package cn.pocket.assistant.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.pocket.assistant.R

/** Editorial "Morning Mist" welcome home — calm breathing space, restrained aura, pure white soft-shadow shortcuts. */
@Composable
internal fun ChatWelcome(
    name: String, ready: Boolean, onConnect: () -> Unit,
    onFiles: () -> Unit, onDevices: () -> Unit, onHome: () -> Unit,
    modifier: Modifier = Modifier, portrait: ImageBitmap? = null,
    characterAvatarRes: Int = R.drawable.ic_launcher_dog_fg,
    onComputer: (() -> Unit)? = null, onSkills: (() -> Unit)? = null,
    onMcp: (() -> Unit)? = null, onVoice: (() -> Unit)? = null,
    onSmartHome: (() -> Unit)? = null, onSettings: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .4f
    val accent = colors.primary
    BoxWithConstraints(modifier) {
        val compact = maxHeight < 420.dp
        val small = maxHeight < 250.dp
        val iconSize = if (small) 64.dp else if (compact) 88.dp else (maxHeight * .23f).coerceIn(104.dp, 144.dp)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(vertical = if (compact) 4.dp else 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.weight(.75f))
            if (!small) {
                Box(
                    Modifier.fillMaxWidth().height(iconSize + 20.dp).drawBehind {
                        val radius = size.height * 1.15f
                        fun wash(x: Float, y: Float, color: Color, alpha: Float) {
                            val origin = Offset(size.width * x, size.height * y)
                            drawCircle(
                                Brush.radialGradient(listOf(color.copy(alpha = alpha), Color.Transparent), origin, radius),
                                radius,
                                origin
                            )
                        }
                        wash(.36f, .52f, Color(0xFF7CB8FF), if (dark) .11f else .14f)
                        wash(.66f, .40f, accent, if (dark) .15f else .14f)
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(iconSize)
                            .shadow(
                                elevation = if (dark) 12.dp else 18.dp,
                                shape = CircleShape,
                                ambientColor = accent.copy(alpha = if (dark) 0.25f else 0.14f),
                                spotColor = accent.copy(alpha = if (dark) 0.30f else 0.18f),
                                clip = false
                            )
                            .clip(CircleShape)
                            .background(colors.surface),
                        contentAlignment = Alignment.Center
                    ) {
                        if (portrait != null) Image(
                            portrait, null, Modifier.fillMaxSize().clip(CircleShape),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop, alignment = Alignment.TopCenter
                        ) else Image(
                            painterResource(characterAvatarRes), null, Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                buildAnnotatedString {
                    append("你好，我是")
                    withStyle(
                        SpanStyle(
                            brush = Brush.horizontalGradient(
                                listOf(accent, if (dark) Color(0xFFB5C4FF) else Color(0xFF7C6BF5))
                            )
                        )
                    ) { append(name) }
                },
                modifier = Modifier.padding(horizontal = 20.dp),
                fontSize = if (compact) 23.sp else 27.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
                lineHeight = 34.sp,
                color = colors.onBackground,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!small) {
                Spacer(Modifier.height(6.dp))
                Text(
                    if (ready) "直接对话、给电脑派活，或一键远程桌面" else "先连接一个模型，就能开始聊天和控电脑",
                    Modifier.padding(horizontal = 24.dp),
                    fontSize = 13.5.sp,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            // Only show primary CTA when no model is connected yet (model switching lives cleanly in the top bar pill!)
            if (!ready) {
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onConnect,
                    modifier = Modifier.heightIn(min = 44.dp),
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Outlined.Layers, null, Modifier.size(17.dp))
                    Text("连接模型", Modifier.padding(horizontal = 8.dp), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, Modifier.size(16.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            if (!small) {
                Row(
                    Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    if (onComputer != null) Shortcut("远控电脑", Icons.Outlined.DesktopWindows, Color(0xFF5243E8), onComputer)
                    Shortcut("读文件", Icons.Outlined.Description, Color(0xFF7C3AED), onFiles)
                    Shortcut("手机控制", Icons.Outlined.Smartphone, Color(0xFF2563EB), onDevices)
                    if (onVoice != null) Shortcut("语音通话", Icons.Outlined.GraphicEq, Color(0xFFE11D48), onVoice)
                    else Shortcut("生活服务", Icons.Outlined.GridView, Color(0xFF059669), onHome)
                }
            }
        }
    }
}

@Composable
private fun RowScope.Shortcut(label: String, icon: ImageVector, color: Color, onClick: () -> Unit) {
    MuseCard(
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 12.dp),
        onClick = onClick,
        haptic = true
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            MuseIconBadge(icon = icon, tint = color, size = 34)
            Text(
                label,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun ModelButton(label: String, icon: ImageVector?, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(14.dp)).clickable(enabled, onClick = onClick)
        .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)) {
        val tint = if (enabled) colors.onSurface else colors.onSurfaceVariant
        if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = if (enabled) colors.primary else tint)
        Text(label, Modifier.weight(1f, fill = false), color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
        Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(14.dp), tint = tint)
    }
}
