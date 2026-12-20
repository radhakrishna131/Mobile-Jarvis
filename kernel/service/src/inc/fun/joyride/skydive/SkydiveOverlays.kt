package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The cursor and ink layer never intercepts touches.
 * The top floating status bubble and confirmation pill sit in compact touchable windows.
 */
internal class SkydiveOverlays(
    private val ax: SkydiveWindows,
    announcementMs: Long,
    private val onBubbleTap: () -> Unit = {},
) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w,
        h,
        TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
    ).top
    private val banner = SkydiveAnnouncement(ax, announcementMs).apply {
        setOnClickListener { onBubbleTap() }
    }
    private val bannerHost = FrameLayout(ax).apply {
        clipChildren = false
        clipToPadding = false
        setPadding(dp(16), topInset + dp(8), dp(16), dp(8))
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
    }

    private var confirmCard: View? = null
    private var confirmPending: CompletableDeferred<Boolean>? = null

    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
        wm.addView(
            bannerHost,
            layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                title = "Jarvis status"
            },
        )
    }

    fun setCaptureHidden(hidden: Boolean) {
        val v = if (hidden) View.INVISIBLE else View.VISIBLE
        layer.visibility = v
        bannerHost.visibility = v
        confirmCard?.visibility = v
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String): Boolean {
        return banner.show(value, persistent = true).also {
            if (it) pointer.dismissGreeting()
        }
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun drawGuideAction(action: AgentAction.Ink, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (action.clear) {
            ink.clear()
            return true
        }
        fun clampX(x: Int) = x.coerceIn(0, (width - 1).coerceAtLeast(1))
        fun clampY(y: Int) = y.coerceIn(0, (height - 1).coerceAtLeast(1))

        if (action.shape == "label" && !action.text.isNullOrBlank()) {
            val payload = JSONObject()
                .put("xy", JSONArray().put(clampX(action.x)).put(clampY(action.y)))
                .put("size", 20.0)
                .put("color", action.color)
                .put("text", action.text)
            return draw(payload, width, height)
        }

        val pts = JSONArray()
        when (action.shape) {
            "circle" -> {
                val r = (action.radius ?: 44).coerceIn(12, minOf(width, height) / 2)
                val steps = 24
                for (i in 0..steps) {
                    val theta = 2.0 * Math.PI * i / steps
                    pts.put(clampX((action.x + r * cos(theta)).roundToInt()))
                    pts.put(clampY((action.y + r * sin(theta)).roundToInt()))
                }
            }
            "highlight", "box", "rect" -> {
                val x2 = clampX(action.toX ?: (action.x + 80))
                val y2 = clampY(action.toY ?: (action.y + 44))
                val l = minOf(clampX(action.x), x2)
                val t = minOf(clampY(action.y), y2)
                val r = maxOf(clampX(action.x), x2)
                val b = maxOf(clampY(action.y), y2)
                pts.put(l).put(t).put(r).put(t).put(r).put(b).put(l).put(b).put(l).put(t)
            }
            "arrow" -> {
                val tx = clampX(action.toX ?: action.x)
                val ty = clampY(action.toY ?: (action.y - 60))
                val fx = clampX(action.x)
                val fy = clampY(action.y)
                pts.put(fx).put(fy).put(tx).put(ty)
                val angle = atan2((ty - fy).toDouble(), (tx - fx).toDouble())
                val headLen = 18.0
                for (delta in listOf(2.5, -2.5)) {
                    val hx = clampX((tx + headLen * cos(angle + delta)).roundToInt())
                    val hy = clampY((ty + headLen * sin(angle + delta)).roundToInt())
                    pts.put(hx).put(hy).put(tx).put(ty)
                }
            }
            else -> {
                val r = (action.radius ?: 36).coerceIn(10, minOf(width, height) / 2)
                for (i in 0..16) {
                    val theta = 2.0 * Math.PI * i / 16
                    pts.put(clampX((action.x + r * cos(theta)).roundToInt()))
                    pts.put(clampY((action.y + r * sin(theta)).roundToInt()))
                }
            }
        }
        val payload = JSONObject()
            .put("xy", pts)
            .put("size", 5.0)
            .put("color", action.color)
        val ok = draw(payload, width, height)
        if (ok && !action.text.isNullOrBlank()) {
            draw(
                JSONObject()
                    .put("xy", JSONArray().put(clampX(action.x)).put(clampY(action.y)))
                    .put("size", 18.0)
                    .put("color", "white")
                    .put("text", action.text),
                width,
                height,
            )
        }
        return ok
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun returnPointerIdle(delayMs: Long = 750L) {
        pointer.returnToIdle(delayMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
    }

    suspend fun confirmRiskyAction(promptText: String, timeoutMs: Long = 20_000L): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        main.post {
            dismissConfirm()
            if (SkydiveWindows.instance !== ax || layer.parent == null) {
                deferred.complete(false)
                return@post
            }
            confirmPending = deferred
            val card = LinearLayout(ax).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(0xf518181b.toInt())
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), 0x44ffffff)
                }
                setPadding(dp(16), dp(12), dp(16), dp(12))
            }
            val msg = TextView(ax).apply {
                text = promptText
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
            }
            val actions = LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            fun pillBtn(label: String, bgColor: Int, onClick: () -> Unit) = TextView(ax).apply {
                text = label
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                minimumHeight = dp(36)
                setPadding(dp(16), dp(6), dp(16), dp(6))
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = dp(100).toFloat()
                }
                setOnClickListener { onClick() }
            }
            val cancelBtn = pillBtn("Cancel", 0xff3a3a3c.toInt()) {
                confirmPending?.complete(false)
                dismissConfirm()
            }
            val allowBtn = pillBtn("Allow", 0xff596fad.toInt()) {
                confirmPending?.complete(true)
                dismissConfirm()
            }
            actions.addView(cancelBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            actions.addView(allowBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            card.addView(msg, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            card.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            val host = FrameLayout(ax).apply {
                setPadding(dp(16), topInset + dp(62), dp(16), dp(8))
                addView(card, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            }
            confirmCard = host
            runCatching {
                wm.addView(
                    host,
                    layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        title = "Jarvis confirmation"
                    },
                )
            }.onFailure {
                confirmCard = null
                deferred.complete(false)
            }
        }
        val approved = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        main.post { dismissConfirm() }
        return approved
    }

    private fun dismissConfirm() {
        confirmPending?.complete(false)
        confirmPending = null
        confirmCard?.let { view ->
            if (view.parent != null) runCatching { wm.removeViewImmediate(view) }
        }
        confirmCard = null
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive
        ) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(
            notice,
            layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = topInset + dp(6)
                title = "Jarvis session end"
            },
        )
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        dismissConfirm()
        targetChanged(false)
        banner.dismiss()
        if (bannerHost.parent != null) wm.removeViewImmediate(bannerHost)
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
