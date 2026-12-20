package inc.`fun`.joyride.skydive

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
import android.widget.ImageView
import android.widget.Toast
import inc.`fun`.joyride.AiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Draggable floating Jarvis orb displayed over all other apps (`SYSTEM_ALERT_WINDOW`).
 * Single tap starts voice control (if idle) or stops the active session cleanly from any app;
 * long-press opens the main Jarvis dashboard.
 */
class FloatingBubbleService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wm: WindowManager? = null
    private var orbView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var destroyed = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val windowManager = getSystemService(WindowManager::class.java) ?: run {
            stopSelf()
            return
        }
        wm = windowManager
        val size = dp(52)
        val lp = WindowManager.LayoutParams(
            size,
            size,
            TYPE_APPLICATION_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(180)
        }
        params = lp

        val orb = ImageView(this).apply {
            setImageResource(R.drawable.cursor)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = dp(6).toFloat()
            contentDescription = getString(R.string.app_name)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xe618181b.toInt())
                setStroke(dp(1), 0x66ffffff)
            }
        }
        attachTouchBehavior(orb, lp, windowManager)
        runCatching {
            windowManager.addView(orb, lp)
            orbView = orb
        }.onFailure {
            stopSelf()
            return
        }

        scope.launch {
            SkydiveForeground.session.collect { active ->
                updateOrbAppearance(active != null)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        updateOrbAppearance(SkydiveForeground.active != null)
        return START_STICKY
    }

    private fun updateOrbAppearance(live: Boolean) {
        val v = orbView ?: return
        val bg = v.background as? GradientDrawable ?: return
        if (live) {
            bg.setColor(0xee596fad.toInt())
            bg.setStroke(dp(2), Color.WHITE)
        } else {
            bg.setColor(0xe618181b.toInt())
            bg.setStroke(dp(1), 0x66ffffff)
        }
    }

    private fun attachTouchBehavior(view: View, lp: WindowManager.LayoutParams, wm: WindowManager) {
        var initX = 0
        var initY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        var longPressed = false
        val slop = dp(8)
        val longPressRunnable = Runnable {
            if (!dragging && !destroyed) {
                longPressed = true
                openDashboard()
            }
        }

        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    dragging = false
                    longPressed = false
                    main.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        main.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        lp.x = initX + dx
                        lp.y = initY + dy
                        runCatching { wm.updateViewLayout(view, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPressRunnable)
                    if (!dragging && !longPressed) {
                        handleOrbTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun handleOrbTap() {
        val active = SkydiveForeground.active
        if (active != null) {
            active.end("Stopped")
            return
        }
        val cfg = AiConfigStore(this).current()
        if (!cfg.isReady() || SkydiveWindows.instance == null) {
            openDashboard()
            return
        }
        runCatching {
            startForegroundService(Intent(this, SkydiveForeground::class.java).putExtra("task", ""))
        }.onFailure {
            Toast.makeText(this, "Tap Start inside Jarvis first", Toast.LENGTH_SHORT).show()
            openDashboard()
        }
    }

    private fun openDashboard() {
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            val ax = SkydiveWindows.instance
            if (ax != null) ax.startActivity(launch) else startActivity(launch)
        }
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        orbView?.let { v -> runCatching { wm?.removeViewImmediate(v) } }
        orbView = null
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "inc.fun.joyride.bubble.STOP"

        fun sync(context: Context) {
            val enabled = AiConfigStore(context).floatingBubbleOverApps
            if (enabled && Settings.canDrawOverlays(context)) {
                runCatching { context.applicationContext.startService(Intent(context, FloatingBubbleService::class.java)) }
            } else {
                runCatching { context.applicationContext.stopService(Intent(context, FloatingBubbleService::class.java)) }
            }
        }
    }
}
