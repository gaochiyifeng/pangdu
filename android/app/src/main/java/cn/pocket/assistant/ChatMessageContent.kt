package cn.pocket.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.image.AsyncDrawableLoader
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.SoftLineBreak
import kotlin.math.roundToInt

/** Native text spans only: no WebView, HTML plugin, image loader, or automatic link navigation. */
@Composable
fun ChatMessageContent(text: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val foreground = LocalContentColor.current.toArgb()
    val link = MaterialTheme.colorScheme.primary.toArgb()
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
    val renderer = remember(context, foreground, link, codeBackground) {
        ChatMarkdownRenderer.create(context, link, codeBackground)
    }
    AndroidView(
        modifier = modifier.fillMaxWidth(),
        factory = { ChatMarkdownTextView(it) },
        update = { view ->
            view.setTextColor(foreground)
            view.setLinkTextColor(link)
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            view.setLineHeight((22f * view.resources.displayMetrics.scaledDensity).roundToInt())
            if (view.renderedSource != text || view.appliedRenderer !== renderer) {
                renderer.setMarkdown(view, text)
                view.renderedSource = text
                view.appliedRenderer = renderer
            }
        }
    )
}

private class ChatMarkdownTextView(context: Context) : TextView(context) {
    var renderedSource: String? = null
    var appliedRenderer: Markwon? = null
    init {
        tag = ChatMarkdownRenderer.VIEW_TAG
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(0, 0, 0, 0)
        includeFontPadding = false
        setTextIsSelectable(true)
        movementMethod = LinkMovementMethod.getInstance()
        autoLinkMask = 0
        linksClickable = true
    }
}

internal object ChatMarkdownRenderer {
    const val VIEW_TAG = "pangdu-chat-markdown"

    fun create(context: Context, linkColor: Int, codeBackground: Int, onOpenLink: ((Uri) -> Unit)? = null): Markwon =
        Markwon.builder(context).usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureTheme(builder: MarkwonTheme.Builder) {
                val density = context.resources.displayMetrics.density
                builder.linkColor(linkColor)
                    .codeBackgroundColor(codeBackground).codeBlockBackgroundColor(codeBackground)
                    .blockMargin((20 * density).roundToInt()).codeBlockMargin((6 * density).roundToInt())
                    .headingTextSizeMultipliers(floatArrayOf(1.15f, 1.10f, 1.05f, 1f, 1f, 1f)).headingBreakHeight(0)
            }

            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.asyncDrawableLoader(AsyncDrawableLoader.noOp())
                builder.linkResolver { view, destination ->
                    val uri = safeWebLink(destination)
                    if (uri == null) Toast.makeText(view.context, "仅支持打开 http 或 https 网页链接。", Toast.LENGTH_SHORT).show()
                    else if (onOpenLink != null) onOpenLink(uri)
                    else try {
                        view.context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) { Toast.makeText(view.context, "没有可打开此网页的浏览器。", Toast.LENGTH_SHORT).show() }
                }
            }

            override fun configureVisitor(builder: MarkwonVisitor.Builder) {
                builder.on(SoftLineBreak::class.java) { visitor, _ -> visitor.builder().append(' ') }
                // Preserve model-provided HTML as visible literal text, never interpret it.
                builder.on(HtmlInline::class.java) { visitor, node -> visitor.builder().append(node.literal) }
                builder.on(HtmlBlock::class.java) { visitor, node ->
                    visitor.blockStart(node)
                    visitor.builder().append(node.literal)
                    visitor.blockEnd(node)
                }
                // Keep the caption readable without loading even local/data/remote image URLs.
                builder.on(Image::class.java) { visitor, node ->
                    visitor.builder().append("[图片：")
                    visitor.visitChildren(node)
                    visitor.builder().append("（未自动加载）]")
                }
            }
        }).build()

    private fun safeWebLink(value: String): Uri? {
        if (value.length > 8192 || value.any { it.isISOControl() }) return null
        val parsed = value.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        return Uri.parse(parsed.toString())
    }
}
