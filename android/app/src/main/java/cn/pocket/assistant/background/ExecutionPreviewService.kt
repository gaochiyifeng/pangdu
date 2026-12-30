package cn.pocket.assistant.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure function to calculate edge snapping position. */
fun snapToEdge(currentX: Int, viewWidth: Int, screenWidth: Int): Int {
    val centerX = currentX + viewWidth / 2
    return if (centerX < screenWidth / 2) 0 else (screenWidth - viewWidth).coerceAtLeast(0)
}

/** Pure function to sample pixels and check if all sampled pixels are black. */
fun isSampledBlack(w: Int, h: Int, getPixel: (Int, Int) -> Int): Boolean {
    if (w <= 0 || h <= 0) return true
    val xs = intArrayOf(w / 4, w / 2, (w * 3) / 4)
    val ys = intArrayOf(h / 4, h / 2, (h * 3) / 4)
    for (x in xs) {
        for (y in ys) {
            val p = getPixel(x, y)
            if ((p and 0x00FFFFFF) != 0) return false
        }
    }
    return true
}

/** Pure function to check if bitmap is sampled all black (screen recording disabled/protected). */
fun isSampledBlackBitmap(bitmap: Bitmap): Boolean = isSampledBlack(bitmap.width, bitmap.height) { x, y -> bitmap.getPixel(x, y) }

/** Keep the frame stream and all controls together when switching the visible task. */
internal class ExecutionPreviewSession(
    val taskId: String,
    val frames: StateFlow<Bitmap?>,
    val title: String,
    val onPause: () -> Unit,
    val onStop: () -> Unit,
    val onExpand: () -> Unit
)

/** The most recently registered task is visible until it releases its own preview. */
internal class ExecutionPreviewSessions {
    private val sessions = linkedMapOf<String, ExecutionPreviewSession>()
    private val current = MutableStateFlow<ExecutionPreviewSession?>(null)
    val active: StateFlow<ExecutionPreviewSession?> = current

    @Synchronized
    fun register(session: ExecutionPreviewSession, startService: () -> Unit) {
        // A rejected foreground-service start must not leave an owner behind.
        if (sessions.isEmpty()) startService()
        sessions.remove(session.taskId)
        sessions[session.taskId] = session
        current.value = session
    }

    @Synchronized
    fun release(taskId: String, stopService: () -> Unit) {
        val removed = sessions.remove(taskId) ?: return
        if (removed !== current.value) return
        current.value = sessions.values.lastOrNull()
        if (sessions.isEmpty()) stopService()
    }
}

object ExecutionPreviewController {
    private val sessions = ExecutionPreviewSessions()
    internal val activeSession = sessions.active
    var previewCallback: ((Rect) -> Unit)? = null

    fun onPreviewShown(bounds: Rect) {
        previewCallback?.invoke(bounds)
    }

    fun start(
        context: Context,
        taskId: String,
        frames: StateFlow<Bitmap?>,
        title: String = "",
        onPause: () -> Unit = {},
        onStop: () -> Unit = {},
        onExpand: () -> Unit = {},
    ) {
        val session = ExecutionPreviewSession(taskId, frames, title, onPause, onStop, onExpand)
        sessions.register(session) {
            val intent = Intent(context, ExecutionPreviewService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    fun release(context: Context, taskId: String) {
        sessions.release(taskId) {
            context.stopService(Intent(context, ExecutionPreviewService::class.java))
        }
    }
}

class ExecutionPreviewService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var displayedSession: ExecutionPreviewSession? = null
    private var windowManager: WindowManager? = null
    private var hostView: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    private var isMinimized = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (Settings.canDrawOverlays(this)) {
            initOverlay()
            subscribeFrames()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        displayedSession = null
        removeOverlay()
        super.onDestroy()
    }

    private fun subscribeFrames() {
        scope.launch {
            ExecutionPreviewController.activeSession.collectLatest { session ->
                displayedSession = session
                titleText?.text = session?.title.orEmpty().ifBlank { "执行小屏" }
                updatePreviewBitmap(null)
                var lastRenderTime = -33L
                session?.frames?.collect { bitmap ->
                    if (ExecutionPreviewController.activeSession.value !== session) return@collect
                    val now = SystemClock.elapsedRealtime()
                    if (bitmap == null || now - lastRenderTime >= 33L) { // T05-03: ~30fps throttle
                        lastRenderTime = if (bitmap == null) -33L else now
                        updatePreviewBitmap(bitmap)
                    }
                }
            }
        }
    }

    private var previewImage: ImageView? = null
    private var secureNotice: TextView? = null
    private var titleText: TextView? = null

    private fun updatePreviewBitmap(bitmap: Bitmap?) {
        val img = previewImage ?: return
        val notice = secureNotice ?: return
        if (bitmap == null) {
            img.setImageDrawable(null)
            img.visibility = View.GONE
            notice.visibility = View.VISIBLE
            notice.text = "暂无屏幕画面"
            return
        }
        if (isSampledBlackBitmap(bitmap)) {
            img.visibility = View.GONE
            notice.visibility = View.VISIBLE
            notice.text = "该页面禁止投屏"
        } else {
            notice.visibility = View.GONE
            img.visibility = View.VISIBLE
            img.setImageBitmap(bitmap)
        }
    }

    private fun initOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm
        val metrics = wm.currentWindowMetrics.bounds
        val density = resources.displayMetrics.density
        val previewWidth = (metrics.width() * 0.28f).roundToInt().coerceAtLeast((100 * density).roundToInt())
        val previewHeight = (previewWidth * 2.1f).roundToInt()

        val root = FrameLayout(this)
        hostView = root

        val contentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(220, 30, 30, 35))
            setPadding((4 * density).roundToInt(), (4 * density).roundToInt(), (4 * density).roundToInt(), (4 * density).roundToInt())
        }

        val header = TextView(this).apply {
            text = "执行小屏"
            textSize = 10f
            setTextColor(Color.WHITE)
            maxLines = 1
        }
        titleText = header
        contentLayout.addView(header)

        val frameContainer = FrameLayout(this)
        val imgView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        previewImage = imgView
        val noticeView = TextView(this).apply {
            text = "准备就绪"
            textSize = 9f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        secureNotice = noticeView
        frameContainer.addView(imgView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, previewHeight))
        frameContainer.addView(noticeView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, previewHeight))
        contentLayout.addView(frameContainer)

        val buttonBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun addBtn(label: String, action: (ExecutionPreviewSession) -> Unit) {
            buttonBar.addView(Button(this).apply {
                text = label
                textSize = 9f
                setPadding(2, 0, 2, 0)
                setOnClickListener {
                    // Ignore taps between an owner change and the corresponding redraw.
                    val session = displayedSession
                    if (session != null && session === ExecutionPreviewController.activeSession.value) action(session)
                }
            }, LinearLayout.LayoutParams(0, (30 * density).roundToInt(), 1f))
        }
        addBtn("暂停") { it.onPause() }
        addBtn("停止") { it.onStop() }
        addBtn("放大") { it.onExpand() }
        contentLayout.addView(buttonBar)

        root.addView(contentLayout)

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_SECURE

        layoutParams = WindowManager.LayoutParams(
            previewWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (metrics.width() - previewWidth).coerceAtLeast(0)
            y = (80 * density).roundToInt()
        }

        setupDragAndGestures(root, previewWidth, previewHeight, density)

        try {
            wm.addView(root, layoutParams)
            val rect = Rect(layoutParams.x, layoutParams.y, layoutParams.x + previewWidth, layoutParams.y + previewHeight)
            ExecutionPreviewController.onPreviewShown(rect)
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun setupDragAndGestures(view: View, normalWidth: Int, normalHeight: Int, density: Float) {
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val wm = windowManager ?: return false
                val metrics = wm.currentWindowMetrics.bounds
                isMinimized = !isMinimized
                if (isMinimized) {
                    val dotSize = (40 * density).roundToInt()
                    layoutParams.width = dotSize
                    layoutParams.height = dotSize
                    previewImage?.visibility = View.GONE
                    secureNotice?.visibility = View.GONE
                } else {
                    layoutParams.width = normalWidth
                    layoutParams.height = WindowManager.LayoutParams.WRAP_CONTENT
                    previewImage?.visibility = View.VISIBLE
                }
                layoutParams.x = snapToEdge(layoutParams.x, layoutParams.width, metrics.width())
                wm.updateViewLayout(view, layoutParams)
                return true
            }
        })

        view.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layoutParams.x
                    startY = layoutParams.y
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).roundToInt()
                    val dy = (event.rawY - downY).roundToInt()
                    if (abs(dx) + abs(dy) > ViewConfiguration.get(this).scaledTouchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val wm = windowManager
                        if (wm != null) {
                            val metrics = wm.currentWindowMetrics.bounds
                            layoutParams.x = (startX + dx).coerceIn(0, (metrics.width() - layoutParams.width).coerceAtLeast(0))
                            layoutParams.y = (startY + dy).coerceIn(0, (metrics.height() - (hostView?.height ?: 0)).coerceAtLeast(0))
                            wm.updateViewLayout(view, layoutParams)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val wm = windowManager
                        if (wm != null) {
                            val metrics = wm.currentWindowMetrics.bounds
                            layoutParams.x = snapToEdge(layoutParams.x, layoutParams.width, metrics.width())
                            wm.updateViewLayout(view, layoutParams)
                            val rect = Rect(layoutParams.x, layoutParams.y, layoutParams.x + layoutParams.width, layoutParams.y + (hostView?.height ?: 0))
                            ExecutionPreviewController.onPreviewShown(rect)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun removeOverlay() {
        val root = hostView ?: return
        val wm = windowManager ?: return
        runCatching { wm.removeView(root) }
        hostView = null
        windowManager = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "后台执行预览",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "后台执行时显示独立小屏悬浮窗"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("胖嘟后台执行中")
            .setContentText("独立后台小屏正在实时运行")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "execution_preview_channel"
        const val NOTIFICATION_ID = 202611
    }
}
