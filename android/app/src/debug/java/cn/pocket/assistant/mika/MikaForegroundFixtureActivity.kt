package cn.pocket.assistant.mika

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Debug-only primary-display fixture. No accounts, permissions or user data. */
class MikaForegroundFixtureActivity : Activity() {
    private var popup: PopupWindow? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        resumed.set(false); focused.set(false); focusLosses.set(0)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(243, 232, 255))
            setPadding(32, 120, 32, 32)
            addView(TextView(context).apply { text = MAIN_MARKER; textSize = 22f; setTextColor(Color.BLACK) })
        }
        setContentView(root)
        if (intent.getBooleanExtra("overlay", false)) root.post {
            popup = PopupWindow(TextView(this).apply {
                text = OVERLAY_MARKER; textSize = 18f; setTextColor(Color.BLACK); setPadding(16, 16, 16, 16)
            }, 800, 100, false).apply {
                setBackgroundDrawable(ColorDrawable(Color.WHITE))
                isOutsideTouchable = false
                showAtLocation(root, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, 30)
            }
        }
    }
    override fun onResume() { super.onResume(); resumed.set(true) }
    override fun onPause() { resumed.set(false); super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (focused.getAndSet(hasFocus) && !hasFocus) focusLosses.incrementAndGet()
        super.onWindowFocusChanged(hasFocus)
    }
    override fun onDestroy() { popup?.dismiss(); super.onDestroy() }
    companion object {
        const val MAIN_MARKER = "PANGDU_MAIN_ONLY_FIXTURE"
        const val OVERLAY_MARKER = "PANGDU_MAIN_ONLY_OVERLAY"
        val resumed = AtomicBoolean(false)
        val focused = AtomicBoolean(false)
        val focusLosses = AtomicInteger(0)
    }
}
