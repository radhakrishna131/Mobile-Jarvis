package inc.`fun`.joyride.skydive

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Six-clock JSONL timing telemetry (capture, transport, inference, safety, dispatch, total)
 * stored locally under filesDir/telemetry/sessions.jsonl with automatic line rotation.
 */
internal class SessionTelemetry(private val logFile: File) {
    constructor(context: Context) : this(File(File(context.filesDir, "telemetry"), "sessions.jsonl"))

    data class StepMetrics(
        val step: Int,
        val provider: String,
        val model: String,
        val mode: String,
        val action: String,
        val instantHit: Boolean,
        val captureMs: Long,
        val inferenceMs: Long,
        val safetyMs: Long,
        val dispatchMs: Long,
        val totalMs: Long,
    )

    @Synchronized
    fun record(m: StepMetrics) {
        runCatching {
            logFile.parentFile?.mkdirs()
            val entry = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("step", m.step)
                .put("provider", m.provider)
                .put("model", m.model)
                .put("mode", m.mode)
                .put("action", m.action)
                .put("instant", m.instantHit)
                .put("capture_ms", m.captureMs)
                .put("inference_ms", m.inferenceMs)
                .put("safety_ms", m.safetyMs)
                .put("dispatch_ms", m.dispatchMs)
                .put("total_ms", m.totalMs)
            logFile.appendText(entry.toString() + "\n")
            rotateIfNeeded()
        }
    }

    @Synchronized
    fun summaryReport(maxRecent: Int = 10): String {
        if (!logFile.exists()) return "No runs recorded yet."
        val lines = runCatching { logFile.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
        if (lines.isEmpty()) return "No runs recorded yet."
        val recent = lines.takeLast(maxRecent).mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
        if (recent.isEmpty()) return "No runs recorded yet."

        val instantCount = recent.count { it.optBoolean("instant", false) }
        val avgTotal = recent.map { it.optLong("total_ms", 0L) }.average().toLong()
        val avgInf = recent.map { it.optLong("inference_ms", 0L) }.average().toLong()
        val avgCap = recent.map { it.optLong("capture_ms", 0L) }.average().toLong()
        return buildString {
            append("Last ${recent.size} steps (${lines.size} total logged)\n")
            append("Instant fast-path hits: $instantCount/${recent.size}\n")
            append("Avg capture: ${avgCap} ms · Avg AI: ${avgInf} ms · Avg total: ${avgTotal} ms\n\n")
            for (obj in recent.reversed()) {
                val tag = if (obj.optBoolean("instant")) "[FAST]" else "[AI]"
                append("$tag ${obj.optString("action")} [${obj.optString("mode")}] — ${obj.optLong("total_ms")} ms\n")
            }
        }.trim()
    }

    private fun rotateIfNeeded() {
        val lines = logFile.readLines()
        if (lines.size > MAX_LINES) {
            logFile.writeText(lines.takeLast(MAX_LINES / 2).joinToString("\n") + "\n")
        }
    }

    private companion object {
        const val MAX_LINES = 500
    }
}
