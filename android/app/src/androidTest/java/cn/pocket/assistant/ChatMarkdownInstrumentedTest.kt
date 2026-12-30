package cn.pocket.assistant

import android.graphics.Bitmap
import android.graphics.Color
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.LeadingMarginSpan
import android.widget.TextView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.ui.PocketTheme
import io.noties.markwon.core.spans.StrongEmphasisSpan
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** One rendered smoke scene, plus an injected link opener. No browser or image requests. */
@RunWith(AndroidJUnit4::class)
class ChatMarkdownInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun nativeChatMarkdownRendersAndOnlyExplicitHttpClicksReachTheOpener() {
        val content = """
            **现在可以上传附件**

            这段回复使用正常的聊天字号，重点会加粗。

            - **图片**：先预览，再发送。
            - 文本：支持 Markdown 和普通文本。

            1. 添加附件
            2. 输入问题

            行内代码：`ready = true`

            ```kotlin
            val ready = true
            println("你好，胖嘟")
            ```

            [示例网页](https://example.invalid/docs)

            ![图片说明](https://example.invalid/no-auto-fetch.png)

            <script>window.testOnly = true;</script>
        """.trimIndent()
        ui.activityRule.scenario.onActivity { activity -> activity.setContent {
            PocketTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 28.dp)) { ChatMessageContent(content) }
            } }
        } }
        ui.waitForIdle()
        ui.runOnIdle {
            val view = requireNotNull(ui.activity.window.decorView.findViewWithTag<TextView>(ChatMarkdownRenderer.VIEW_TAG))
            val rendered = view.text as Spanned
            assertTrue(view.width > 0 && view.height > 0)
            assertTrue(view.isTextSelectable)
            assertFalse(rendered.toString().contains("**"))
            assertTrue(rendered.getSpans(0, rendered.length, StrongEmphasisSpan::class.java).isNotEmpty())
            assertTrue(rendered.getSpans(0, rendered.length, LeadingMarginSpan::class.java).isNotEmpty())
            assertTrue(rendered.toString().contains("val ready = true"))
            assertTrue(rendered.toString().contains("图片说明（未自动加载）"))
            assertTrue(rendered.toString().contains("<script>window.testOnly = true;</script>"))
            val scale = view.resources.displayMetrics.scaledDensity
            assertEquals(14f, view.textSize / scale, .15f)
            assertEquals(22f, view.lineHeight / scale, .8f)
        }
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "qa-v006").apply { mkdirs() }
        ui.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            File(output, "chat-markdown-render.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        ui.runOnIdle {
            val opened = mutableListOf<String>()
            val renderer = ChatMarkdownRenderer.create(ui.activity, Color.BLUE, Color.LTGRAY) { opened += it.toString() }
            val view = TextView(ui.activity)
            renderer.setMarkdown(view, "[网页](https://example.invalid/docs) [脚本](javascript:alert(1)) [本地文件](file:///sdcard/private.txt)")
            assertTrue(opened.isEmpty())
            val rendered = view.text as Spanned
            val links = rendered.getSpans(0, rendered.length, ClickableSpan::class.java)
            assertTrue(links.isNotEmpty())
            links.forEach { it.onClick(view) }
            assertEquals(listOf("https://example.invalid/docs"), opened)
        }
    }
}
