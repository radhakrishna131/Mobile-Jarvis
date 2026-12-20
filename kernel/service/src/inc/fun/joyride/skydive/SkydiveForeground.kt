package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.AiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var brain: SkydiveBrain? = null
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val task = intent?.getStringExtra("task")
        val fromVoice = intent?.getBooleanExtra("from_voice", false) == true
        val access = SkydiveWindows.instance
        if (access == null || task == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop control")
            .setContentIntent(stop).setOngoing(true).build()
        val needsMic = (task.isEmpty() || AiConfigStore(this).wakeWordEnabled) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val fgsType = if (needsMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(1, note, fgsType)
        } catch (err: Exception) {
            Log.w("Jarvis", "startForeground($fgsType) fallback to dataSync: ${err.message}")
            runCatching {
                startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }.onFailure {
                WakeWordService.resumeAfterSession(this)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs")) {
                end("Stopped", timedOut = true)
            }
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            val focusedPkg = runCatching { ax.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (task.isEmpty() && (focusedPkg == null || focusedPkg == packageName)) {
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            WakeWordService.pauseForSession(this)
            brain = SkydiveBrain(this, task, captureSize(), fromVoice = fromVoice).also { it.start() }
            main.postDelayed(deadline, handshake.toLong())
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs"))
        } catch (_: Exception) { end("Could not start session. Check app control and try again.") }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        MainActivity.update(getString(if (voice) R.string.listening else R.string.working))
        observe()
        Log.i("Jarvis", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    private fun captureSize() = SkydiveScreenCapture.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            brain?.resize(captureSize())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
    }

    internal fun announceLocal(text: String) {
        if (active === this && text.isNotBlank()) controls?.announce(text)
    }

    internal fun clearVisuals() {
        if (active !== this) return
        controls?.draw(JSONObject().put("clear", true), maxOf(w, 1), maxOf(h, 1))
    }

    internal fun overlays(): SkydiveOverlays? = if (active === this) controls else null

    internal fun ensureFrameDims(captureWidth: Int, captureHeight: Int) {
        if (active !== this || captureWidth <= 0 || captureHeight <= 0) return
        if (w == 0 || h == 0) {
            w = captureWidth
            h = captureHeight
        }
    }

    internal fun returnPointerIdle(delayMs: Long = 750L) {
        if (active === this) controls?.returnPointerIdle(delayMs)
    }

    internal fun pointPreview(x: Int, y: Int, captureWidth: Int, captureHeight: Int) {
        if (active !== this || captureWidth <= 0 || captureHeight <= 0) return
        val sx = x.toFloat() * screen.width().toFloat() / captureWidth.toFloat()
        val sy = y.toFloat() * screen.height().toFloat() / captureHeight.toFloat()
        controls?.point(sx, sy, press = false, travelMs = 140L)
    }

    internal fun restartWithWakeCommand(command: String) {
        if (active !== this) return
        brain?.restartSession(command)
    }

    internal fun performGlobal(action: Int): Boolean {
        if (active !== this) return false
        return ax.performGlobalAction(action)
    }

    internal fun accessibilityService(): SkydiveWindows = ax

    internal fun setCaptureHidden(hidden: Boolean) {
        if (active === this) controls?.setCaptureHidden(hidden)
    }

    internal fun summarizeUi(captureWidth: Int, captureHeight: Int): UiTreeSummary.UiSnapshot {
        val focused = ax.windows.firstOrNull { it.isFocused }
        val activeRoot = runCatching { ax.rootInActiveWindow }.getOrNull()
        val focusedRoot = runCatching { focused?.root }.getOrNull()
        val app = target?.app ?: focusedRoot?.packageName?.toString() ?: activeRoot?.packageName?.toString()
        return UiTreeSummary.summarizeWindows(
            ownPackage = packageName,
            activeRoot = activeRoot ?: focusedRoot,
            windows = ax.windows,
            focusedApp = app,
            screen = screen,
            captureWidth = captureWidth,
            captureHeight = captureHeight,
        )
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Jarvis", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(SkydiveEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        brain?.close()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Jarvis", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Jarvis", "$message · $count usable frames · peak $peak in one second")
        main.postDelayed({ WakeWordService.resumeAfterSession(applicationContext) }, 120L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
