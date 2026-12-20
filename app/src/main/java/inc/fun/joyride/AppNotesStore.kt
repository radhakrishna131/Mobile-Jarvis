package inc.`fun`.joyride

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Per-app instructions saved by the user (up to 10 apps, 5 notes each, 200 chars/note).
 * Injected into the planner prompt ONLY when that matching app is in the foreground.
 */
class AppNotesStore internal constructor(private val store: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences("app_notes", Context.MODE_PRIVATE),
    )

    fun listAll(): Map<String, List<String>> {
        val root = loadRoot()
        val out = LinkedHashMap<String, List<String>>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = root.optJSONArray(k) ?: continue
            val lines = buildList {
                for (i in 0 until arr.length()) {
                    val line = arr.optString(i, "").trim()
                    if (line.isNotEmpty()) add(line)
                }
            }
            if (lines.isNotEmpty()) out[k] = lines
        }
        return out
    }

    fun notesForApp(packageName: String?, appLabel: String? = null): List<String> {
        val candidates = listOfNotNull(
            packageName?.let(::normalizeKey),
            appLabel?.let(::normalizeKey),
        ).filter { it.isNotEmpty() }
        if (candidates.isEmpty()) return emptyList()

        val all = listAll()
        val matched = mutableListOf<String>()
        for ((app, lines) in all) {
            val norm = normalizeKey(app)
            if (norm in candidates ||
                (!packageName.isNullOrBlank() && packageName.lowercase().endsWith(".$norm"))
            ) {
                matched.addAll(lines)
            }
        }
        return matched.take(MAX_LINES * 2)
    }

    fun addNote(appNameOrPackage: String, note: String) {
        val app = appNameOrPackage.trim().take(MAX_APP_NAME)
        val clean = note.trim().replace(Regex("[\\r\\n]+"), " ").take(MAX_CHARS)
        require(app.isNotEmpty()) { "App name is required" }
        require(clean.isNotEmpty()) { "Note text is required" }

        val root = loadRoot()
        val existingKey = findExistingKey(root, app) ?: app
        if (!root.has(existingKey) && root.length() >= MAX_APPS) {
            throw IllegalStateException("Maximum of $MAX_APPS apps reached")
        }
        val arr = root.optJSONArray(existingKey) ?: JSONArray()
        if (arr.length() >= MAX_LINES) {
            throw IllegalStateException("Maximum of $MAX_LINES notes for $existingKey")
        }
        arr.put(clean)
        root.put(existingKey, arr)
        store.edit().putString(KEY_NOTES, root.toString()).apply()
    }

    fun removeApp(appNameOrPackage: String) {
        val root = loadRoot()
        val key = findExistingKey(root, appNameOrPackage) ?: return
        root.remove(key)
        store.edit().putString(KEY_NOTES, root.toString()).apply()
    }

    fun clear() {
        store.edit().remove(KEY_NOTES).apply()
    }

    private fun findExistingKey(root: JSONObject, query: String): String? {
        val target = normalizeKey(query)
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (normalizeKey(k) == target) return k
        }
        return null
    }

    private fun loadRoot(): JSONObject {
        val raw = store.getString(KEY_NOTES, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    companion object {
        const val MAX_APPS = 10
        const val MAX_LINES = 5
        const val MAX_CHARS = 200
        const val MAX_APP_NAME = 128
        private const val KEY_NOTES = "notes_json"

        internal fun normalizeKey(name: String): String =
            name.trim().lowercase().removeSuffix(".apk").trim()
    }
}
