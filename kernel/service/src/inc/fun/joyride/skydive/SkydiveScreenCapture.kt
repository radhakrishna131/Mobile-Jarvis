package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Captures scaled JPEG screenshots directly via AccessibilityService.takeScreenshot() (API 30+),
 * temporarily hides overlays for clean vision, and computes a 64-bit dHash for change-gated capture.
 */
internal class SkydiveScreenCapture(
    private val ax: AccessibilityService,
    @Volatile private var targetSize: Pair<Int, Int>,
    private val setOverlayHidden: (Boolean) -> Unit,
) : AutoCloseable {
    companion object {
        // Keep the same pixel budget in both orientations and even dimensions.
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
            return if (width > height) longEdge to 540 else 540 to longEdge
        }

        internal fun computeDHash(bitmap: Bitmap): Long {
            val grid = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            try {
                var hash = 0L
                var bit = 0
                for (y in 0 until 8) {
                    for (x in 0 until 8) {
                        val l1 = luma(grid.getPixel(x, y))
                        val l2 = luma(grid.getPixel(x + 1, y))
                        if (l1 > l2) hash = hash or (1L shl bit)
                        bit++
                    }
                }
                return hash
            } finally {
                if (grid !== bitmap) grid.recycle()
            }
        }

        internal fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

        private fun luma(argb: Int): Int {
            val r = (argb ushr 16) and 0xff
            val g = (argb ushr 8) and 0xff
            val b = argb and 0xff
            return (r * 30 + g * 59 + b * 11) / 100
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "Jarvis-Screenshot") }

    @Volatile
    private var lastHash: Long? = null

    @Volatile
    private var closed = false

    fun resize(next: Pair<Int, Int>) {
        targetSize = next
        lastHash = null
    }

    fun resetChangeGate() {
        lastHash = null
    }

    suspend fun captureJpeg(quality: Int = 68): CapturedFrame? {
        if (closed) return null
        val hideLatch = CompletableDeferred<Unit>()
        main.post {
            if (!closed) setOverlayHidden(true)
            hideLatch.complete(Unit)
        }
        hideLatch.await()
        // Wait briefly (~2 display frames) so SurfaceFlinger hides the overlay before capture.
        delay(35L)
        return try {
            captureWithRetry(quality.coerceIn(30, 95))
        } finally {
            main.post {
                if (!closed) setOverlayHidden(false)
            }
        }
    }

    suspend fun captureJpegIfChanged(quality: Int = 65): CapturedFrame? {
        val frame = captureJpeg(quality) ?: return null
        return if (frame.changed) frame else null
    }

    private suspend fun captureWithRetry(quality: Int): CapturedFrame? {
        repeat(3) { attempt ->
            if (closed) return null
            when (val res = takeOnce(quality)) {
                is ShotResult.Ok -> return res.frame
                ShotResult.RetryShortInterval -> {
                    if (attempt < 2) delay(600L)
                }
                is ShotResult.Error -> {
                    Log.w("Jarvis", "Accessibility screenshot failed (code=${res.code}, attempt=$attempt)")
                    if (attempt == 0) delay(350L) else return null
                }
            }
        }
        return null
    }

    private sealed class ShotResult {
        data class Ok(val frame: CapturedFrame) : ShotResult()
        data object RetryShortInterval : ShotResult()
        data class Error(val code: Int) : ShotResult()
    }

    private suspend fun takeOnce(quality: Int): ShotResult {
        val deferred = CompletableDeferred<ShotResult>()
        val size = targetSize
        ax.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    var hwBitmap: Bitmap? = null
                    var softBitmap: Bitmap? = null
                    var scaled: Bitmap? = null
                    try {
                        hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        if (hwBitmap == null) {
                            deferred.complete(ShotResult.Error(-1))
                            return
                        }
                        softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        val w = size.first.coerceAtLeast(2)
                        val h = size.second.coerceAtLeast(2)
                        scaled = if (softBitmap.width == w && softBitmap.height == h) {
                            softBitmap
                        } else {
                            Bitmap.createScaledBitmap(softBitmap, w, h, true)
                        }
                        val hash = computeDHash(scaled)
                        val prev = lastHash
                        val changed = prev == null || hammingDistance(prev, hash) > 2
                        lastHash = hash
                        val out = ByteArrayOutputStream(32 * 1024)
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                        deferred.complete(ShotResult.Ok(CapturedFrame(out.toByteArray(), w, h, hash, changed)))
                    } catch (e: Exception) {
                        Log.w("Jarvis", "Screenshot conversion failed: ${e.message}")
                        deferred.complete(ShotResult.Error(-2))
                    } finally {
                        if (scaled != null && scaled !== softBitmap) scaled.recycle()
                        softBitmap?.recycle()
                        hwBitmap?.recycle()
                        runCatching { buffer.close() }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        deferred.complete(ShotResult.RetryShortInterval)
                    } else {
                        deferred.complete(ShotResult.Error(errorCode))
                    }
                }
            },
        )
        return withTimeoutOrNull(5_000L) { deferred.await() } ?: ShotResult.Error(-3)
    }

    override fun close() {
        closed = true
        main.post { setOverlayHidden(false) }
        executor.shutdown()
    }

    data class CapturedFrame(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val dHash: Long = 0L,
        val changed: Boolean = true,
    )
}
