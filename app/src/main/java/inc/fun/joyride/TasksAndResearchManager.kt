package inc.`fun`.joyride

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * One-time scheduled reminders & concurrent Wikipedia/Wikidata background research
 * (ported from jiwa's `tasks` / `research.js` in `v0.9.0`).
 */
class TasksAndResearchManager internal constructor(
    private val context: Context?,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val fetcher: (String) -> String = ::fetchWikipediaAndWikidata,
) {
    constructor(context: Context) : this(
        context = context.applicationContext,
        prefs = context.getSharedPreferences("jarvis_tasks", Context.MODE_PRIVATE),
    )

    data class TaskItem(
        val id: String,
        val kind: String, // "reminder" | "research"
        val title: String,
        val status: String, // "scheduled" | "running" | "done" | "failed"
        val summary: String,
        val createdAtMs: Long,
        val dueAtMs: Long,
    )

    fun handleCommand(rawInput: String): String? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null

        remindRegex.matchEntire(text)?.let { m ->
            val amountStr = m.groupValues[1].ifEmpty { m.groupValues[4] }
            val unitStr = m.groupValues[2].ifEmpty { m.groupValues[5] }
            val bodyStr = m.groupValues[3].ifEmpty { m.groupValues[6] }
            val amount = amountStr.toLongOrNull() ?: return null
            val delayMs = toMillis(amount, unitStr.lowercase()).coerceIn(1_000L, 24L * 3600L * 1000L)
            return scheduleReminder(bodyStr.trim(), delayMs)
        }

        schedResearchRegex.matchEntire(text)?.let { m ->
            val amount = m.groupValues[1].toLongOrNull() ?: return null
            val unit = m.groupValues[2].lowercase()
            val topic = m.groupValues[3].trim()
            val delayMs = toMillis(amount, unit).coerceIn(1_000L, 24L * 3600L * 1000L)
            return scheduleResearch(topic, delayMs)
        }

        immediateResearchRegex.matchEntire(text)?.let { m ->
            val topic = m.groupValues[1].trim()
            return scheduleResearch(topic, 0L)
        }

        return null
    }

    fun scheduleReminder(title: String, delayMs: Long): String {
        val id = UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()
        val item = TaskItem(id, "reminder", title, "scheduled", "Scheduled", now, now + delayMs)
        upsert(item)
        scope.launch {
            delay(delayMs)
            val doneItem = item.copy(status = "done", summary = "Reminder triggered: $title")
            upsert(doneItem)
            notifyUser("Jarvis Reminder", title, id.hashCode())
        }
        return "Reminder set for ${formatDelay(delayMs)}: \"$title\"."
    }

    fun scheduleResearch(topic: String, delayMs: Long): String {
        val id = UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()
        val initialStatus = if (delayMs > 0L) "scheduled" else "running"
        val item = TaskItem(id, "research", topic, initialStatus, "Queued research", now, now + delayMs)
        upsert(item)
        scope.launch {
            if (delayMs > 0L) delay(delayMs)
            upsert(item.copy(status = "running", summary = "Fetching Wikipedia & Wikidata..."))
            val result = runCatching { fetcher(topic) }.getOrElse { "Research failed: ${it.message}" }
            val failed = result.startsWith("Research failed") || result.startsWith("No public summary")
            val updated = item.copy(
                status = if (failed) "failed" else "done",
                summary = result,
            )
            upsert(updated)
            notifyUser("Research: $topic", result.take(140), id.hashCode())
        }
        return if (delayMs > 0L) {
            "Scheduled research in ${formatDelay(delayMs)}: \"$topic\" (check Tasks & Research)."
        } else {
            "Researching \"$topic\" in background (check ••• -> Tasks & Research)."
        }
    }

    fun listAll(): List<TaskItem> {
        val arr = loadArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    TaskItem(
                        id = o.optString("id"),
                        kind = o.optString("kind"),
                        title = o.optString("title"),
                        status = o.optString("status"),
                        summary = o.optString("summary"),
                        createdAtMs = o.optLong("created"),
                        dueAtMs = o.optLong("due"),
                    ),
                )
            }
        }
    }

    fun clearAll() {
        prefs.edit().remove(KEY_TASKS).apply()
    }

    fun summaryReport(): String {
        val items = listAll().asReversed()
        if (items.isEmpty()) return "No reminders or research tasks yet."
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return items.joinToString("\n\n") { t ->
            val timeStr = fmt.format(Date(t.dueAtMs))
            "[${t.kind.uppercase()} · ${t.status} · $timeStr]\n${t.title}\n${t.summary}"
        }
    }

    @Synchronized
    private fun upsert(item: TaskItem) {
        val list = listAll().toMutableList()
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx >= 0) list[idx] = item else list.add(item)
        while (list.size > MAX_TASKS) list.removeAt(0)
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("kind", t.kind)
                    .put("title", t.title)
                    .put("status", t.status)
                    .put("summary", t.summary)
                    .put("created", t.createdAtMs)
                    .put("due", t.dueAtMs),
            )
        }
        prefs.edit().putString(KEY_TASKS, arr.toString()).apply()
    }

    private fun loadArray(): JSONArray =
        runCatching { JSONArray(prefs.getString(KEY_TASKS, "[]") ?: "[]") }.getOrElse { JSONArray() }

    private fun notifyUser(title: String, body: String, notifId: Int) {
        val ctx = context ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Still recorded inside Tasks & Research UI even without notification permission.
            return
        }
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Jarvis Tasks & Research", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val openIntent = PendingIntent.getActivity(
            ctx,
            notifId,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val note = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(notifId, note) }
    }

    private fun toMillis(amount: Long, unit: String): Long = when {
        unit.startsWith("h") -> amount * 3600_000L
        unit.startsWith("m") -> amount * 60_000L
        else -> amount * 1_000L
    }

    private fun formatDelay(ms: Long): String = when {
        ms >= 3600_000L -> "${ms / 3600_000L}h"
        ms >= 60_000L -> "${ms / 60_000L}m"
        else -> "${ms / 1000L}s"
    }

    companion object {
        private const val KEY_TASKS = "tasks_json"
        private const val MAX_TASKS = 25
        private const val CHANNEL_ID = "tasks_research"

        private val remindRegex = Regex(
            """^(?:remind\s+me\s+in\s+(\d+)\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\s+(?:to\s+)?(.+)|(\d+)\s*(seconds?|mins?|minutes?)\s+(?:mein|baad)\s+yaad\s+dilana\s+(.+))$""",
            RegexOption.IGNORE_CASE,
        )
        private val schedResearchRegex = Regex(
            """^research\s+in\s+(\d+)\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val immediateResearchRegex = Regex(
            """^research(?:\s+in\s+background)?\s+(.+?)(?:\s+in\s+the\s+background)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val devanagariRegex = Regex("""[\u0900-\u097F]""")

        fun fetchWikipediaAndWikidata(topic: String): String {
            val lang = if (devanagariRegex.containsMatchIn(topic)) "hi" else "en"
            val enc = URLEncoder.encode(topic.trim().replace(' ', '_'), "UTF-8")
            val wikiUrl = "https://$lang.wikipedia.org/api/rest_v1/page/summary/$enc"
            val wikiExtract = runCatching {
                val conn = (URL(wikiUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Jarvis-Android/1")
                }
                if (conn.responseCode in 200..299) {
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val title = json.optString("title", topic)
                    val extract = json.optString("extract", "").trim()
                    if (extract.isNotEmpty()) "$title: $extract" else ""
                } else ""
            }.getOrDefault("")

            val wdQuery = URLEncoder.encode(topic.trim(), "UTF-8")
            val wdUrl = "https://www.wikidata.org/w/api.php?action=wbsearchentities&search=$wdQuery&language=$lang&format=json&limit=2"
            val wdNote = runCatching {
                val conn = (URL(wdUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Jarvis-Android/1")
                }
                if (conn.responseCode in 200..299) {
                    val res = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        .optJSONArray("search")?.optJSONObject(0)
                    val desc = res?.optString("description", "")?.trim().orEmpty()
                    if (desc.isNotEmpty()) "Wikidata: $desc" else ""
                } else ""
            }.getOrDefault("")

            val parts = listOf(wikiExtract, wdNote).filter { it.isNotBlank() }
            return if (parts.isEmpty()) "No public summary found for \"$topic\"."
            else parts.joinToString("\n")
        }
    }
}
