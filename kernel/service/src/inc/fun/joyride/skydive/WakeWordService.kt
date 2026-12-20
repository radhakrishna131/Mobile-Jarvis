package inc.`fun`.joyride.skydive

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.AiConfigStore
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Keeps a single steady microphone stream open for the "Jarvis" wake word via [SteadyWakeDetector]
 * (eliminating Android's mic privacy-dot flicker) and yields mic ownership synchronously before
 * [SkydiveForeground] opens the mic.
 */
class WakeWordService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var detector: SteadyWakeDetector? = null
    private var paused = false
    private var destroyed = false

    private val restartRunnable = Runnable {
        if (!destroyed && !paused) startDetector()
    }

    private val launchVerifyRunnable = Runnable {
        if (!destroyed && paused && SkydiveForeground.active == null && AiConfigStore(this).wakeWordEnabled) {
            Log.i("Jarvis", "Session did not attach after wake trigger; resuming wake listener")
            paused = false
            startDetector()
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AiConfigStore(this).wakeWordEnabled = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseImmediately()
                return START_STICKY
            }
            ACTION_RESUME -> {
                paused = false
                main.removeCallbacks(launchVerifyRunnable)
                if (SkydiveForeground.active == null) scheduleRestart(260L)
                return START_STICKY
            }
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return START_NOT_STICKY
        }

        val stopIntent = PendingIntent.getService(
            this,
            10,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            11,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.wake_service_title))
            .setContentText(getString(R.string.wake_service_text))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, getString(R.string.wake_service_stop), stopIntent).build())
            .setOngoing(true)
            .build()

        runCatching {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }.onFailure { err ->
            Log.w("Jarvis", "Wake FGS start failed: ${err.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        state.value = true
        paused = SkydiveForeground.active != null
        if (!paused) scheduleRestart(160L)
        return START_STICKY
    }

    internal fun pauseImmediately() {
        paused = true
        main.removeCallbacks(restartRunnable)
        main.removeCallbacks(launchVerifyRunnable)
        detector?.stop()
        detector = null
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.wake_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun startDetector() {
        if (destroyed || paused || SkydiveForeground.active != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return
        }
        if (detector == null) {
            detector = SteadyWakeDetector(
                context = applicationContext,
                languageTag = { AiConfigStore(this).speechLanguage },
                onWake = { match ->
                    main.post { triggerWake(match) }
                },
                onUnavailable = { reason ->
                    Log.w("Jarvis", "Wake detector unavailable: $reason")
                    main.post { stopSelf() }
                },
            )
        }
        detector?.start()
    }

    private fun triggerWake(match: WakeWordParser.Match) {
        if (destroyed || paused) return
        pauseImmediately()
        val running = SkydiveForeground.active
        if (running != null) {
            running.restartWithWakeCommand(match.command)
            return
        }
        val ax = SkydiveWindows.instance
        if (ax != null && AiConfigStore(this).current().isReady()) {
            val started = runCatching {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("task", match.command)
                        .putExtra("from_voice", true),
                )
                true
            }.getOrElse { false }
            if (started) {
                main.removeCallbacks(launchVerifyRunnable)
                main.postDelayed(launchVerifyRunnable, 2200L)
                return
            }
        }
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_WAKE_TRIGGER, true)
            .putExtra(EXTRA_WAKE_TASK, match.command)
        val launched = runCatching {
            if (ax != null) ax.startActivity(launch) else startActivity(launch)
            true
        }.getOrElse { false }
        if (!launched) {
            Log.w("Jarvis", "Could not open MainActivity from wake word; resuming listener")
            paused = false
            scheduleRestart(700L)
        } else {
            main.removeCallbacks(launchVerifyRunnable)
            main.postDelayed(launchVerifyRunnable, 2500L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        main.removeCallbacks(restartRunnable)
        main.postDelayed(restartRunnable, delayMs)
    }

    override fun onDestroy() {
        destroyed = true
        state.value = false
        if (activeInstance === this) activeInstance = null
        pauseImmediately()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WAKE_TRIGGER = "wake_trigger"
        const val EXTRA_WAKE_TASK = "wake_task"

        private const val ACTION_STOP = "inc.fun.joyride.wake.STOP"
        private const val ACTION_PAUSE = "inc.fun.joyride.wake.PAUSE"
        private const val ACTION_RESUME = "inc.fun.joyride.wake.RESUME"
        private const val CHANNEL_ID = "wake_word"
        private const val NOTIFICATION_ID = 3

        private val state = MutableStateFlow(false)
        val running = state.asStateFlow()

        @Volatile
        private var activeInstance: WakeWordService? = null

        @Volatile
        private var lastMicReleaseElapsedMs: Long = 0L

        internal fun markMicReleased() {
            lastMicReleaseElapsedMs = SystemClock.elapsedRealtime()
        }

        internal fun msSinceMicRelease(): Long =
            if (lastMicReleaseElapsedMs == 0L) Long.MAX_VALUE
            else (SystemClock.elapsedRealtime() - lastMicReleaseElapsedMs).coerceAtLeast(0L)

        fun start(context: Context) {
            val app = context.applicationContext
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            app.startForegroundService(Intent(app, WakeWordService::class.java))
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            app.stopService(Intent(app, WakeWordService::class.java))
        }

        fun pauseForSession(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    inst.pauseImmediately()
                } else {
                    val latch = CountDownLatch(1)
                    Handler(Looper.getMainLooper()).post {
                        runCatching { inst.pauseImmediately() }
                        latch.countDown()
                    }
                    runCatching { latch.await(450L, TimeUnit.MILLISECONDS) }
                }
                return
            }
            if (!state.value) return
            context.applicationContext.startService(
                Intent(context, WakeWordService::class.java).setAction(ACTION_PAUSE),
            )
        }

        fun resumeAfterSession(context: Context) {
            if (!AiConfigStore(context).wakeWordEnabled) return
            if (state.value) {
                context.applicationContext.startService(
                    Intent(context, WakeWordService::class.java).setAction(ACTION_RESUME),
                )
            } else {
                start(context)
            }
        }
    }
}
