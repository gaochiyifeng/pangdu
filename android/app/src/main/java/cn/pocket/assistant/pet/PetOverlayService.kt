package cn.pocket.assistant.pet

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PetOverlayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val sessions = PetController.sessions
    private var session: String? = null
    internal val active: Boolean get() = instance === this && sessions.owns(session)
    private lateinit var windows: WindowManager
    private lateinit var prefs: PetPreferences
    private var host: LinearLayout? = null
    private var bubbleView: TextView? = null
    private var renderer: PetDisplayView? = null
    private var menu: LinearLayout? = null
    private lateinit var layout: WindowManager.LayoutParams
    private val motion = PetMotion()
    /** T20-05 / T20-06 / T20-07: Wired PetMind, PetPhysics, and PetThoughtEngine. */
    val mind = PetMind()
    private var physics: PetPhysics? = null
    private val thoughtEngine = PetThoughtEngine()
    private var linesJson: String = "{}"
    private var velocityTracker: VelocityTracker? = null
    private val tapTimestamps = ArrayDeque<Long>()
    private var lastMindEvalAt = 0L
    private var bubbleHideAt = 0L
    private var morningGreetedDay = ""

    private var dragging = false
    private var menuOpen = false
    private var taskActive = false
    private var screenOn = true
    private var downX = 0f; private var downY = 0f
    private var startX = 0; private var startY = 0
    private var moved = false; private var lastTick = 0L; private var resumeAfter = 0L
    private var directionShown = 0; private var movingShown: Boolean? = null

    private val gestures by lazy { GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            val now = SystemClock.elapsedRealtime()
            tapTimestamps.addLast(now)
            while (tapTimestamps.isNotEmpty() && now - tapTimestamps.first() > 3000L) {
                tapTimestamps.removeFirst()
            }
            if (tapTimestamps.size >= 3) {
                tapTimestamps.clear()
                mind.onUserTripleTapped()
                val pokedLine = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "poked")
                showBubble(pokedLine, 3500L)
                renderer?.show(PetPose.OBSERVE)
            } else {
                mind.onUserPetted()
                renderer?.show(PetPose.WAVE)
                val idleLine = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "idle")
                showBubble(idleLine, 3000L)
            }
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean { openMenu(); return true }
        override fun onLongPress(event: MotionEvent) { if (!moved) openMenu() }
    }) }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    syncVisibility()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenOn = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    syncVisibility()
                    if (screenOn) {
                        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
                        if (hour in 5..10 && morningGreetedDay != today) {
                            morningGreetedDay = today
                            mind.onMorningScreenOn()
                            val line = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "morning")
                            showBubble(line, 4500L)
                            renderer?.show(PetPose.WAVE)
                        }
                    }
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    mind.onChargingStarted()
                    val line = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "charging")
                    showBubble(line, 4000L)
                    renderer?.show(PetPose.WAVE)
                }
                Intent.ACTION_BATTERY_LOW -> {
                    mind.onLowBattery()
                    val line = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "low_battery")
                    showBubble(line, 4500L)
                    renderer?.show(PetPose.REST)
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active || host == null) return
            val now = SystemClock.elapsedRealtime()
            val dt = ((now - lastTick) / 1000f).coerceIn(0f, .1f)
            lastTick = now

            if (bubbleHideAt in 1..now) {
                bubbleHideAt = 0L
                bubbleView?.visibility = View.GONE
            }

            // T20-06: Step physics when falling/bouncing after a drag release
            val phys = physics
            if (!dragging && phys != null && phys.isFalling) {
                phys.step(dt)
                layout.x = phys.x.roundToInt()
                layout.y = phys.y.roundToInt()
                safeUpdate()
            }

            val hiddenForTask = taskActive && prefs.hideDuringTask
            val enabled = prefs.autonomous && !prefs.quietNow() && !dragging && !menuOpen && screenOn && !hiddenForTask && now > resumeAfter

            // Periodic PetMind evaluation & thought check every 30 seconds (smooth, non-jarring)
            if (enabled && now - lastMindEvalAt >= 30_000L) {
                val elapsedMin = if (lastMindEvalAt == 0L) 0.5f else (now - lastMindEvalAt) / 60000f
                lastMindEvalAt = now
                mind.activityScale = (prefs.activity / 50f).coerceIn(0.5f, 2.0f)
                mind.updateMinutes(elapsedMin)
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                if (renderer?.walking != true) {
                    val action = mind.evaluateBestAction(hour)
                    when (action) {
                        "sleep" -> renderer?.show(PetPose.REST)
                        "look" -> renderer?.show(PetPose.OBSERVE)
                        "sit" -> renderer?.show(PetPose.SIT)
                        "happy", "stretch" -> renderer?.show(PetPose.WAVE)
                    }
                }
                val wallNow = System.currentTimeMillis()
                val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(wallNow))
                if (thoughtEngine.canThink(wallNow, dayKey, screenOn, prefs.quietNow(), batteryPercent())) {
                    val cat = if (hour >= 22 || hour < 6) "night" else "idle"
                    val line = PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, cat)
                    if (!thoughtEngine.isDuplicateWithin24h(line, wallNow)) {
                        thoughtEngine.recordThought(line, wallNow, dayKey)
                        showBubble(line, 4000L)
                    }
                }
            }

            renderer?.advance(dt, enabled, dragging && moved, motion.direction)
            val moving = enabled && (phys == null || !phys.isFalling) && renderer?.walking == true && !taskActive
            if (moving) {
                val bounds = windows.currentWindowMetrics.bounds
                motion.x = layout.x.toFloat()
                layout.x = motion.advance(dt, (bounds.width() - layout.width).toFloat(), 24f * prefs.speed * resources.displayMetrics.density).roundToInt()
                phys?.x = layout.x.toFloat()
                safeUpdate()
            }
            main.postDelayed(this, if (screenOn && !hiddenForTask) 16 else 500)
        }
    }

    private fun batteryPercent(): Int = runCatching {
        val bm = getSystemService(BatteryManager::class.java)
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 1..100 } ?: 80
    }.getOrDefault(80)

    override fun onCreate() {
        super.onCreate()
        prefs = PetPreferences(this)
        windows = getSystemService(WindowManager::class.java)
    }

    private fun enterForeground(enabled: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "胖嘟桌面宠物", NotificationManager.IMPORTANCE_LOW))
        // A cancelled startForegroundService request must still satisfy Android's foreground deadline.
        val notification = if (enabled) notification() else NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setSilent(true).setContentTitle("正在关闭桌面宠物").build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION, notification)
    }

    private fun attach() {
        linesJson = PetThoughtEngine.loadBundledLinesJson(this)
        androidx.core.content.ContextCompat.registerReceiver(this, systemReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
        }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        screenOn = getSystemService(PowerManager::class.java).isInteractive && !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        instance = this
        createOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = sessions.command(intent?.action, intent?.identifier, session)
        if (intent?.action == PetOverlaySession.START && !active) {
            val enabled = command == PetOverlaySession.Command.START && canDisplay()
            try {
                if (enabled) session = intent.identifier
                enterForeground(enabled)
                if (enabled) {
                    attach()
                    return START_NOT_STICKY
                }
            } catch (_: Exception) {
                // Foreground launch or window access can be revoked while the request is in flight.
            }
            sessions.end(intent.identifier)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        } else if (!active) {
            // A stale notification or a null restart cannot enable, refresh or pause a pet.
            stopSelf(startId)
        } else if (!canDisplay() || command == PetOverlaySession.Command.STOP) {
            hidePet()
        } else if (command == PetOverlaySession.Command.PAUSE) {
            prefs.autonomous = !prefs.autonomous
            updateNotification()
        }
        return START_NOT_STICKY
    }

    private fun canDisplay() = prefs.surfaceMode == "overlay" && PetController.hasOverlayPermission(this)

    private fun hidePet() {
        sessions.end(session)
        main.removeCallbacksAndMessages(null)
        removeOverlay()
        stopSelf()
    }

    private fun createOverlay() {
        val density = resources.displayMetrics.density
        val bounds = windows.currentWindowMetrics.bounds
        val width = (prefs.sizeDp * density).roundToInt().coerceAtMost(bounds.width())
        val height = (prefs.sizeDp * 1.35f * density).roundToInt().coerceAtMost(bounds.height())

        physics = PetPhysics(
            screenWidth = bounds.width().toFloat(),
            screenHeight = bounds.height().toFloat(),
            navBarHeight = 80f * density,
            gravity = 1400f * density
        ).apply {
            petWidth = width.toFloat()
            petHeight = height.toFloat()
            x = (bounds.width() - width).coerceAtLeast(0).toFloat()
            y = (bounds.height() - height - 100 * density).coerceAtLeast(0f)
        }

        bubbleView = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.rgb(62, 34, 96))
            setPadding((10 * density).roundToInt(), (6 * density).roundToInt(), (10 * density).roundToInt(), (6 * density).roundToInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 250, 245, 255))
                cornerRadius = 14f * density
                setStroke((1 * density).roundToInt().coerceAtLeast(1), Color.argb(110, 145, 100, 210))
            }
            visibility = View.GONE
        }

        renderer = PetDisplayView(this).apply {
            interceptTouches = true
            contentDescription = "胖嘟动态桌面宠物，单击互动，双击或长按打开菜单，拖动可移动"
            setOnTouchListener { view, event -> onPetTouch(view, event) }
        }
        host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(bubbleView, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (4 * density).roundToInt()
            })
            addView(renderer, LinearLayout.LayoutParams(width, height))
            val renderStatus = TextView(this@PetOverlayService).apply {
                textSize = 10f; setTextColor(Color.rgb(73, 40, 107)); setBackgroundColor(Color.argb(240, 250, 248, 253))
                setPadding(8, 6, 8, 6); visibility = View.GONE
            }
            addView(renderStatus, LinearLayout.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT))
            renderer?.onRenderStatus = { message -> renderStatus.text = message; renderStatus.visibility = if (message.isBlank()) View.GONE else View.VISIBLE }
        }
        menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(5, 4, 5, 7)
            setBackgroundColor(Color.argb(245, 250, 248, 253)); visibility = View.GONE
            addMenuButton("语音聊聊") { startActivity(PetController.chatIntent(this@PetOverlayService)); closeMenu() }
            addMenuButton("打字聊天") { startActivity(PetController.chatIntent(this@PetOverlayService, false)); closeMenu() }
            if (PetPreferences.VALID_CHARACTERS.size > 1) {
                addMenuButton("切换形象") {
                    prefs.characterId = if (prefs.characterId == "sister") "dog" else "sister"
                    refresh()
                }
            }
            addMenuButton("走动 / 暂停") { prefs.autonomous = !prefs.autonomous; updateNotification(); closeMenu() }
            addMenuButton("隐藏胖嘟") { hidePet() }
        }
        host!!.addView(menu, LinearLayout.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT))
        layout = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (bounds.width() - width).coerceAtLeast(0)
            y = (bounds.height() - height - 100 * density).roundToInt().coerceAtLeast(0)
        }
        try { windows.addView(host, layout); main.post(tick); syncVisibility() }
        catch (_: Exception) { hidePet() }
    }

    fun showBubble(text: String, durationMs: Long = 4000L) {
        if (text.isBlank()) return
        main.post {
            bubbleView?.text = text
            bubbleView?.visibility = View.VISIBLE
            bubbleHideAt = SystemClock.elapsedRealtime() + durationMs
        }
    }

    /** T20-12: Handle task/parcel/reminder events from AssistantViewModel & collectors. */
    fun onExternalEvent(event: String, customText: String? = null) {
        main.post {
            when (event) {
                "task_start" -> {
                    mind.onTaskStarted()
                    renderer?.show(PetPose.OBSERVE)
                    showBubble(customText ?: PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "task_start"), 3500L)
                }
                "preview_shown" -> {
                    mind.onFloatingPreviewShown()
                    renderer?.show(PetPose.WALK)
                }
                "approval_required" -> {
                    mind.onApprovalRequired()
                    renderer?.show(PetPose.WAVE)
                    showBubble(customText ?: "需要主人确认一下操作", 5500L)
                }
                "task_done" -> {
                    mind.onTaskSuccess()
                    renderer?.show(PetPose.WAVE)
                    showBubble(customText ?: PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "task_done"), 4000L)
                }
                "task_fail" -> {
                    mind.onTaskFailed()
                    renderer?.show(PetPose.SIT)
                    showBubble(customText ?: PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "task_fail"), 4000L)
                }
                "parcel" -> {
                    renderer?.show(PetPose.OBSERVE)
                    showBubble(customText ?: PetThoughtEngine.pickFallbackLine(linesJson, prefs.characterId, "parcel"), 5000L)
                }
            }
        }
    }

    private fun LinearLayout.addMenuButton(label: String, action: () -> Unit) {
        addView(Button(this@PetOverlayService).apply {
            text = label; textSize = 11f; setTextColor(Color.rgb(73, 40, 107)); setTypeface(null, Typeface.NORMAL)
            minimumHeight = 0; minHeight = 0; setPadding(4, 0, 4, 0)
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (34 * resources.displayMetrics.density).roundToInt()))
    }

    private fun onPetTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true; moved = false; downX = event.rawX; downY = event.rawY; startX = layout.x; startY = layout.y
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                physics?.grab(event.rawX, event.rawY)
                closeMenu()
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = event.rawX - downX; val dy = event.rawY - downY
                if (abs(dx) + abs(dy) > ViewConfiguration.get(this).scaledTouchSlop) moved = true
                if (moved) {
                    val bounds = windows.currentWindowMetrics.bounds
                    layout.x = (startX + dx).roundToInt().coerceIn(0, (bounds.width() - layout.width).coerceAtLeast(0))
                    layout.y = (startY + dy).roundToInt().coerceIn(0, (bounds.height() - (host?.height ?: 0)).coerceAtLeast(0))
                    physics?.x = layout.x.toFloat()
                    physics?.y = layout.y.toFloat()
                    motion.direction = if (dx < 0) -1 else 1; safeUpdate(); showMotion(true, motion.direction)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000, 3000f * resources.displayMetrics.density)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                velocityTracker?.recycle(); velocityTracker = null
                dragging = false; resumeAfter = SystemClock.elapsedRealtime() + 1000
                if (moved) {
                    physics?.x = layout.x.toFloat()
                    physics?.y = layout.y.toFloat()
                    physics?.release(vx, vy)
                    if (physics?.isPeeking == true) {
                        layout.x = physics!!.x.roundToInt()
                        safeUpdate()
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    view.performClick()
                }
                showMotion(false, motion.direction)
            }
        }
        gestures.onTouchEvent(event)
        return true
    }

    private fun showMotion(moving: Boolean, direction: Int) {
        if (movingShown != moving || directionShown != direction) { renderer?.advance(0f, moving, dragging && moving, direction); movingShown = moving; directionShown = direction }
    }
    private fun openMenu() {
        renderer?.react()
        menuOpen = true; menu?.visibility = View.VISIBLE
        val bounds = windows.currentWindowMetrics.bounds
        layout.y = layout.y.coerceAtMost((bounds.height() - (prefs.sizeDp * 1.5f + 180) * resources.displayMetrics.density).roundToInt().coerceAtLeast(0))
        safeUpdate(); showMotion(false, motion.direction)
    }
    private fun closeMenu() { menuOpen = false; menu?.visibility = View.GONE; if (host?.isAttachedToWindow == true) safeUpdate() }
    private fun safeUpdate() { try { host?.takeIf { it.isAttachedToWindow }?.let { windows.updateViewLayout(it, layout) } } catch (_: Exception) { hidePet() } }
    private fun syncVisibility() {
        val hiddenForTask = taskActive && prefs.hideDuringTask
        host?.visibility = if (screenOn && !hiddenForTask) View.VISIBLE else View.GONE
        renderer?.setRendering(screenOn && !hiddenForTask)
        if (!screenOn || hiddenForTask) showMotion(false, motion.direction)
    }
    fun setTaskActive(active: Boolean) {
        main.post {
            if (!this.active) return@post
            val wasActive = taskActive
            taskActive = active
            closeMenu()
            syncVisibility()
            if (active && !wasActive && !prefs.hideDuringTask) {
                onExternalEvent("task_start")
            } else if (!active && wasActive && !prefs.hideDuringTask) {
                onExternalEvent("task_done")
            }
        }
    }
    fun refresh() {
        main.post {
            if (!active) return@post
            if (!canDisplay()) { hidePet(); return@post }
            removeOverlay()
            createOverlay()
            if (active) updateNotification()
        }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) { super.onConfigurationChanged(newConfig); refresh() }
    private fun notification(): Notification {
        val immutable = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 31, PetController.chatIntent(this, false), immutable)
        fun action(name: String) = Intent(this, PetOverlayService::class.java).setAction(name).setIdentifier(session)
        val pause = PendingIntent.getService(this, 32, action(PetOverlaySession.PAUSE), immutable)
        val stop = PendingIntent.getService(this, 33, action(PetOverlaySession.STOP), immutable)
        val charName = PetPreferences.characterName(prefs.characterId)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("$charName 在桌面陪你").setContentText(if (prefs.autonomous) "单击互动，双击或长按菜单，可拖拽抛掷" else "已暂停走动，单击互动；双击或长按打开菜单")
            .setContentIntent(open).setOngoing(true).setSilent(true)
            .addAction(0, if (prefs.autonomous) "暂停走动" else "继续走动", pause).addAction(0, "隐藏宠物", stop).build()
    }
    private fun updateNotification() { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification()) }
    private fun removeOverlay() {
        main.removeCallbacks(tick)
        host?.let { if (it.isAttachedToWindow) runCatching { windows.removeView(it) } }
        renderer?.destroy(); renderer = null; host = null; bubbleView = null; menu = null; movingShown = null
    }
    override fun onDestroy() {
        sessions.end(session)
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        removeOverlay()
        runCatching { unregisterReceiver(systemReceiver) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?) = null
    companion object {
        @Volatile var instance: PetOverlayService? = null; private set
        private const val CHANNEL = "pangdu_pet"; private const val NOTIFICATION = 7301
    }
}
