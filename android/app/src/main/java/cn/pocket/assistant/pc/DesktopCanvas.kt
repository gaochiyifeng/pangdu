package cn.pocket.assistant.pc

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FitScreen
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val desktopKeys = listOf(
    "scrollUp" to "上滚", "scrollDown" to "下滚", "ENTER" to "回车", "ESC" to "Esc",
    "TAB" to "Tab", "BACKSPACE" to "退格", "LEFT" to "左", "UP" to "上",
    "DOWN" to "下", "RIGHT" to "右"
)
private val extendedKeys = desktopKeys + listOf("CTRL_F" to "查找", "CTRL_A" to "全选", "SHIFT_TAB" to "上一个")

/** Keep the pointer tip inside the visible image, including while zoomed past a screen edge. */
private fun DesktopViewport.cursor(width: Int, height: Int, delta: Offset): Offset = Offset(
    (width / 2f + delta.x).coerceIn(maxOf(0f, left), minOf(width.toFloat(), left + this.width)),
    (height / 2f + delta.y).coerceIn(maxOf(0f, top), minOf(height.toFloat(), top + this.height))
)

private fun DrawScope.mousePointer(at: Offset) {
    // Flip the arrow near the edges, so even a corner target remains visible.
    val dx = if (at.x + 23.dp.toPx() > size.width) -1f else 1f
    val dy = if (at.y + 28.dp.toPx() > size.height) -1f else 1f
    val unit = density
    val arrow = Path().apply {
        moveTo(at.x, at.y)
        fun point(x: Float, y: Float) = lineTo(at.x + x * dx * unit, at.y + y * dy * unit)
        point(2f, 20f)
        point(7f, 15f)
        point(12f, 25f)
        point(16f, 23f)
        point(11f, 13f)
        point(19f, 13f)
        close()
    }
    drawCircle(Color(0x665B44CD), 11.dp.toPx(), at)
    drawPath(arrow, Color(0xC0000000), style = Stroke(4.dp.toPx()))
    drawPath(arrow, Color.White, style = Stroke(2.4.dp.toPx()))
    drawPath(arrow, Color(0xFF5632A5))
}

/** The image remains navigable in view-only mode. Only a stationary one-finger release can click. */
@Composable
internal fun ColumnScope.DesktopCanvas(
    bitmap: Bitmap?,
    frameId: Int,
    control: Boolean,
    stalled: Boolean = false,
    extended: Boolean = false,
    offer: DesktopTextOffer? = null,
    resolveOffer: (DesktopTextOffer, Boolean) -> String? = { _, _ -> null },
    onGesture: (id: Int, action: String, x: Int, y: Int, text: String) -> Boolean
) {
    val panel = Modifier.fillMaxWidth().weight(1f).clipToBounds()
        .background(Color(0xFF14131A)).testTag("desktop-canvas")
    if (bitmap == null || frameId <= 0) {
        Box(panel, contentAlignment = Alignment.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                Text("等待电脑画面", color = Color.White, style = MaterialTheme.typography.bodyMedium)
            }
        }
        return
    }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val w = image.width
    val h = image.height
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    // The encoder may change resolution at any frame without changing monitor geometry.
    val orientation = w >= h
    var zoom by remember(orientation) { mutableFloatStateOf(1f) }
    var shift by remember(orientation) { mutableStateOf(Offset.Zero) }
    // A local pause cannot grant remote permission. Keep it even across a revocation and re-grant.
    var paused by rememberSaveable { mutableStateOf(false) }
    val interactive = control && !paused && !stalled
    var trackpad by remember(interactive) { mutableStateOf(false) }
    var drag by remember(interactive, trackpad, extended) { mutableStateOf(false) }
    var cursorDelta by remember(w, h, interactive, trackpad) { mutableStateOf(Offset.Zero) }
    var anchor by remember(w, h, interactive, trackpad) { mutableStateOf<Pair<Int, Int>?>(null) }
    var failed by remember(interactive, trackpad) { mutableStateOf(false) }
    val currentId by rememberUpdatedState(frameId)
    val canSend by rememberUpdatedState(interactive)
    // Invalidate callbacks captured by an IME or an in-progress gesture once the view is disposed.
    val live = remember(interactive, trackpad, w, h) { mutableStateOf(true) }
    DisposableEffect(live) { onDispose { live.value = false } }
    val dispatch by rememberUpdatedState(onGesture)

    fun send(action: String, target: Pair<Int, Int>? = null, text: String = ""): Boolean {
        if (!canSend || paused || !live.value) return false
        val ok = dispatch(currentId, action, target?.first ?: 0, target?.second ?: 0, text)
        failed = !ok
        return ok
    }
    fun viewport(width: Int, height: Int) =
        DesktopViewport.fit(width, height, w, h, zoom, shift.x, shift.y)

    Canvas(panel.onSizeChanged {
        if (bounds.width > 0 && bounds.width != it.width) {
            zoom = 1f
            shift = Offset.Zero
            cursorDelta = Offset.Zero
            anchor = null
        }
        bounds = it
    }.semantics {
        contentDescription = "电脑画面"
        val mode = when { stalled -> "等待新画面"; trackpad -> "触控板，滑动移动光标"; interactive -> "直点"; else -> "只读" }
        stateDescription = mode + "，" + (zoom * 100).roundToInt().toString() + "%"
    }.pointerInput(w, h, interactive, trackpad, bounds, extended, drag) {
        if (size.width == 0 || size.height == 0) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val start = down.position
            var moved = false
            var multi = false
            var last = start
            var lastHover = -100L
            val startView = viewport(size.width, size.height)
            val dragStart = if (drag) startView.pointer(start.x, start.y) else null
            val allowedStart = trackpad || viewport(size.width, size.height).pointer(start.x, start.y) != null
            while (true) {
                val event = awaitPointerEvent()
                if (event.changes.any { it.isConsumed }) break
                val finger = event.changes.firstOrNull { it.id == down.id }
                if (event.changes.size > 1 || finger == null) multi = true
                if (multi || finger == null ||
                    (finger.position - start).getDistance() > viewConfiguration.touchSlop) moved = true
                if (event.changes.none { it.pressed }) {
                    if (drag) {
                        if (canSend && !multi && moved && finger != null && dragStart != null) {
                            val end = startView.pointer(finger.position.x, finger.position.y)
                            if (end != null && end != dragStart &&
                                send("drag", dragStart, "${end.first},${end.second}")) anchor = end
                        }
                        drag = false
                    } else if (canSend && !moved && allowedStart && finger != null) {
                        val view = viewport(size.width, size.height)
                        val pos = if (trackpad) view.cursor(size.width, size.height, cursorDelta) else finger.position
                        val target = view.pointer(pos.x, pos.y)
                        if (target != null) {
                            val held = finger.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                            if (send(if (held) "right" else "tap", target)) anchor = target
                        }
                    }
                    event.changes.forEach { it.consume() }
                    break
                }
                if (drag) {
                    // Do not send a press while the finger is down. Multi-touch cancels the drag.
                    event.changes.forEach { it.consume() }
                    continue
                }
                if (trackpad && !multi && moved && finger != null) {
                    val view = viewport(size.width, size.height)
                    val next = view.cursor(size.width, size.height, cursorDelta + (finger.position - last))
                    cursorDelta = next - Offset(size.width / 2f, size.height / 2f)
                    last = finger.position
                    anchor = null
                    if (extended && canSend && finger.uptimeMillis - lastHover >= 52L) {
                        view.pointer(next.x, next.y)?.let { send("hover", it) }
                        lastHover = finger.uptimeMillis
                    }
                } else if (moved && (!trackpad || event.changes.count { it.pressed } > 1)) {
                    val focus = event.calculateCentroid(useCurrent = false)
                    if (focus != Offset.Unspecified) {
                        val old = viewport(size.width, size.height)
                        val next = (zoom * event.calculateZoom()).coerceIn(1f, 5f)
                        val ratio = next / zoom
                        val origin = focus + event.calculatePan() - (focus - Offset(old.left, old.top)) * ratio
                        val centered = Offset((size.width - old.width * ratio) / 2,
                            (size.height - old.height * ratio) / 2)
                        val delta = origin - centered
                        val fit = DesktopViewport.fit(size.width, size.height, w, h, next, delta.x, delta.y)
                        shift = Offset(fit.left - (size.width - fit.width) / 2, fit.top - (size.height - fit.height) / 2)
                        zoom = next
                        anchor = null
                    }
                }
                event.changes.forEach { it.consume() }
            }
        }
    }) {
        if (size.width <= 0 || size.height <= 0) return@Canvas
        val fit = viewport(size.width.roundToInt(), size.height.roundToInt())
        withTransform({
            translate(fit.left, fit.top)
            scale(fit.width / w, fit.height / h, Offset.Zero)
        }) { drawImage(image) }
        if (stalled) drawRect(Color(0xA014131A))
        else if (trackpad) mousePointer(fit.cursor(size.width.roundToInt(), size.height.roundToInt(), cursorDelta))
    }

    var editing by remember(interactive, trackpad, w, h) { mutableStateOf(false) }
    if (offer != null) {
        val app = LocalContext.current
        DesktopTextReceipt(offer, interactive, resolveOffer) { value ->
            val clip = ClipData.newPlainText("来自电脑", value)
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            checkNotNull(app.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
        }
    }
    if (drag && interactive) {
        Text("单指在同一窗口内拖动，松手后执行。点按取消", style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 12.dp))
    }
    if (failed && interactive) {
        Text("操作未发出，请重试", color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (interactive && editing) {
        val context = LocalContext.current
        DesktopTextEntry(readClip = {
            context.getSystemService(ClipboardManager::class.java)?.primaryClip
        }) { send("text", text = it) }
    }
    // Keep the permission state and Fit visible while the additional keys scroll horizontally.
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("desktop-toolbar"),
        verticalAlignment = Alignment.CenterVertically) {
        val mode = when { stalled -> "等待画面"; !control -> "只读"; paused -> "已暂停"; else -> "遥控中" }
        val hint = when {
            stalled -> "画面过期，暂时无法操作"
            !control -> "请在电脑上允许操作"
            paused -> "点按恢复遥控"
            else -> "点按暂停遥控"
        }
        FilledTonalButton(
            modifier = Modifier.testTag("desktop-mode").semantics {
                stateDescription = hint
                liveRegion = LiveRegionMode.Polite
            },
            enabled = control && !stalled,
            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
            onClick = { paused = !paused }
        ) {
            Icon(when {
                !control -> Icons.Outlined.Visibility
                paused -> Icons.Outlined.PlayArrow
                else -> Icons.Outlined.Pause
            }, null, Modifier.size(16.dp))
            Spacer(Modifier.width(3.dp))
            Text(mode, style = MaterialTheme.typography.labelMedium)
        }
        IconButton(modifier = Modifier.testTag("desktop-fit"), enabled = zoom > 1f, onClick = {
            zoom = 1f
            shift = Offset.Zero
            cursorDelta = Offset.Zero
            anchor = null
        }) {
            Icon(Icons.Outlined.FitScreen, "适应屏幕", Modifier.size(22.dp))
        }
        if (!interactive) {
            Text(if (paused && control) "双指缩放，拖动画面" else "在电脑上允许操作",
                Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            FilledTonalIconButton(onClick = { editing = !editing },
                modifier = Modifier.testTag("desktop-keyboard")) {
                Icon(if (editing) Icons.Outlined.KeyboardHide else Icons.Outlined.Keyboard,
                    if (editing) "收起输入" else "输入到电脑", Modifier.size(21.dp))
            }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).testTag("desktop-keys"),
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(modifier = Modifier.testTag("desktop-pointer-mode").semantics {
                    stateDescription = if (trackpad) "单指移动光标，点按切换直点" else "点按切换触控板"
                }, onClick = {
                    live.value = false
                    trackpad = !trackpad
                }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                    Text(if (trackpad) "触控板" else "直点", style = MaterialTheme.typography.labelMedium)
                }
                if (extended && !trackpad) {
                    FilterChip(selected = drag, onClick = { drag = !drag },
                        modifier = Modifier.testTag("desktop-drag"), label = { Text(if (drag) "取消拖动" else "拖动") })
                }
                (if (extended) extendedKeys else desktopKeys).forEach { (action, label) ->
                    TextButton(modifier = Modifier.testTag("desktop-" + action).widthIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        onClick = {
                            if (action.startsWith("scroll")) {
                                if (bounds.width > 0 && bounds.height > 0) {
                                    val view = viewport(bounds.width, bounds.height)
                                    val at = view.cursor(bounds.width, bounds.height, cursorDelta)
                                    val pos = if (trackpad) view.pointer(at.x, at.y)
                                        else anchor ?: view.pointer(bounds.width / 2f, bounds.height / 2f)
                                    pos?.let { send(action, it) }
                                }
                            } else send(action)
                        }) { Text(label, style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
    }
}

@Composable
internal fun DesktopTextReceipt(
    offer: DesktopTextOffer, interactive: Boolean,
    resolve: (DesktopTextOffer, Boolean) -> String?, copy: (String) -> Unit
) {
    var preview by remember(offer) { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(offer, interactive) {
        if (!interactive) resolve(offer, false)
    }
    if (!interactive) return
    if (preview) {
        AlertDialog(onDismissRequest = { resolve(offer, false) },
            title = { Text("复制到手机？") },
            text = { Text(offer.text) },
            confirmButton = {
                Button(modifier = Modifier.testTag("desktop-copy-confirm"), onClick = {
                    val value = resolve(offer, true)
                    val error = when {
                        value == null -> "这段文字已过期"
                        runCatching { copy(value) }.isFailure -> "未能复制，请在电脑上重新发送"
                        else -> null
                    }
                    if (error != null) android.widget.Toast.makeText(context, error, android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("复制") }
            },
            dismissButton = { TextButton(onClick = { resolve(offer, false) }) { Text("忽略") } })
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("电脑发来文字", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = { resolve(offer, false) }, modifier = Modifier.testTag("desktop-copy-ignore")) { Text("忽略") }
        TextButton(onClick = { preview = true }, modifier = Modifier.testTag("desktop-copy-view")) { Text("查看") }
    }
}

// Never resolve a content URI or an intent. This action only fills a visible, editable draft.
internal fun desktopClipText(clip: ClipData?): String? {
    if (clip == null || clip.itemCount != 1 ||
        clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
    ) return null
    val item = clip.getItemAt(0)
    if (item.uri != null || item.intent != null) return null
    return item.text?.takeIf { it.length in 1..256 }?.toString()?.takeIf(::validDesktopText)
}

@Composable
internal fun DesktopTextEntry(readClip: () -> ClipData?, send: (String) -> Boolean) {
    // Deliberately not saveable: losing control, the picture or this screen discards unsent input.
    var draft by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf(false) }
    val valid = validDesktopText(draft)
    fun submit() {
        if (valid && send(draft)) draft = ""
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(value = draft, onValueChange = { draft = it; pasteError = false },
            modifier = Modifier.weight(1f).testTag("desktop-text"), singleLine = true,
            placeholder = { Text("输入到电脑") }, isError = pasteError || draft.isNotEmpty() && !valid,
            trailingIcon = if (draft.isEmpty()) {
                {
                    IconButton(modifier = Modifier.testTag("desktop-paste"), onClick = {
                        if (draft.isEmpty()) {
                            val text = try { desktopClipText(readClip()) } catch (_: RuntimeException) { null }
                            pasteError = text == null
                            if (text != null) draft = text
                        }
                    }) { Icon(Icons.Outlined.ContentPaste, "粘贴到草稿，核对后再发送") }
                }
            } else null,
            supportingText = if (pasteError) {
                { Text("请复制一段非敏感的单行文字，限 256 字符") }
            } else if (draft.isNotEmpty() && !valid) {
                { Text("限 256 个字符，不能包含控制字符") }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }))
        Button(onClick = { submit() }, enabled = valid, modifier = Modifier.testTag("desktop-send")) { Text("发送") }
    }
}
