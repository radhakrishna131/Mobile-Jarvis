package inc.`fun`.joyride

import android.content.Context
import android.content.SharedPreferences
import inc.`fun`.joyride.skydive.AgentAction
import inc.`fun`.joyride.skydive.InstantCommands
import inc.`fun`.joyride.skydive.UiTargetResolver
import inc.`fun`.joyride.skydive.UiTreeSummary
import org.json.JSONArray
import org.json.JSONObject

/**
 * Parameterized local workflows / routines (ported from jiwa's `workflows.js`):
 * supports `Save workflow <name> as step1 | step2`, `type {{query}}`, `wait`,
 * `wait for <label>`, `expect <label>`, `click <label>`, and deterministic replay without AI calls.
 */
class WorkflowStore internal constructor(private val store: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences("jarvis_workflows", Context.MODE_PRIVATE),
    )

    data class WorkflowDef(
        val name: String,
        val rawSteps: List<String>,
        val fields: List<String>,
    )

    sealed class CommandOutcome {
        data class Message(val text: String) : CommandOutcome()
        data class Execute(val name: String, val steps: List<ResolvedStep>) : CommandOutcome()
    }

    sealed class ResolvedStep {
        data class Wait(val ms: Long = 450L) : ResolvedStep()
        data class WaitForLabel(val label: String) : ResolvedStep()
        data class ExpectLabel(val label: String) : ResolvedStep()
        data class ClickLabel(val label: String) : ResolvedStep()
        data class Instant(val text: String) : ResolvedStep()
    }

    fun listAll(): List<WorkflowDef> {
        val root = loadRoot()
        val out = mutableListOf<WorkflowDef>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = root.optJSONArray(k) ?: continue
            val lines = buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
            if (lines.isNotEmpty()) {
                out.add(WorkflowDef(k, lines, extractFields(lines)))
            }
        }
        return out.sortedBy { it.name.lowercase() }
    }

    fun save(name: String, steps: List<String>): Result<WorkflowDef> {
        val cleanName = name.trim().take(48)
        if (cleanName.isEmpty()) return Result.failure(IllegalArgumentException("Workflow name required"))
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_STEPS)
        if (cleanSteps.isEmpty()) return Result.failure(IllegalArgumentException("At least one step required"))
        for (line in cleanSteps) {
            if (line.length > 300) return Result.failure(IllegalArgumentException("Step too long"))
            if (compileSingle(line) == null) {
                return Result.failure(IllegalArgumentException("Unsupported step syntax: $line"))
            }
        }
        val root = loadRoot()
        if (!root.has(cleanName) && root.length() >= MAX_WORKFLOWS) {
            val oldest = root.keys().next()
            root.remove(oldest)
        }
        root.put(cleanName, JSONArray(cleanSteps))
        saveRoot(root)
        return Result.success(WorkflowDef(cleanName, cleanSteps, extractFields(cleanSteps)))
    }

    fun delete(name: String): Boolean {
        val root = loadRoot()
        val key = findKeyIgnoreCase(root, name.trim()) ?: return false
        root.remove(key)
        saveRoot(root)
        return true
    }

    fun clear() {
        store.edit().remove(KEY_ROOT).apply()
    }

    fun handleCommand(rawInput: String): CommandOutcome? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        saveRegex.matchEntire(trimmed)?.let { m ->
            val name = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            val parts = splitSteps(body)
            return save(name, parts).fold(
                onSuccess = { wf ->
                    val paramHint = if (wf.fields.isEmpty()) "" else " (inputs: ${wf.fields.joinToString(", ")})"
                    CommandOutcome.Message("Saved workflow \"${wf.name}\" with ${wf.rawSteps.size} steps$paramHint.")
                },
                onFailure = { err -> CommandOutcome.Message(err.message ?: "Could not save workflow.") },
            )
        }

        deleteRegex.matchEntire(trimmed)?.let { m ->
            val name = m.groupValues[1].trim()
            val deleted = delete(name)
            return CommandOutcome.Message(if (deleted) "Deleted workflow \"$name\"." else "Workflow \"$name\" not found.")
        }

        if (listRegex.matches(trimmed)) {
            val all = listAll()
            val text = if (all.isEmpty()) {
                "No saved workflows yet."
            } else {
                "Saved workflows: " + all.joinToString(", ") { it.name }
            }
            return CommandOutcome.Message(text)
        }

        runWithRegex.matchEntire(trimmed)?.let { m ->
            val name = m.groupValues[1].trim()
            val arg = m.groupValues[2].trim()
            return bindAndPrepare(name, arg) ?: CommandOutcome.Message("Workflow \"$name\" not found.")
        }

        runBareRegex.matchEntire(trimmed)?.let { m ->
            val name = m.groupValues[1].trim()
            return bindAndPrepare(name, null) ?: CommandOutcome.Message("Workflow \"$name\" not found.")
        }

        // Allow invoking a saved workflow directly by name ("Work mode").
        return bindAndPrepare(trimmed, null)
    }

    private fun bindAndPrepare(name: String, singleArg: String?): CommandOutcome? {
        val wf = listAll().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
        val fields = wf.fields
        if (fields.size == 1 && singleArg.isNullOrBlank()) {
            return CommandOutcome.Message("Workflow \"${wf.name}\" expects input \"${fields[0]}\". Say: run workflow ${wf.name} with <value>.")
        }
        if (fields.size > 1 && singleArg.isNullOrBlank()) {
            return CommandOutcome.Message("Workflow \"${wf.name}\" expects inputs ${fields.joinToString(", ")}.")
        }
        val boundMap = if (fields.size == 1 && !singleArg.isNullOrBlank()) {
            mapOf(fields[0] to singleArg)
        } else {
            emptyMap()
        }
        val compiled = wf.rawSteps.mapNotNull { line ->
            var replaced = line
            for ((k, v) in boundMap) {
                replaced = replaced.replace("{{$k}}", v)
            }
            compileSingle(replaced)
        }
        return CommandOutcome.Execute(wf.name, compiled)
    }

    internal fun compileSingle(line: String): ResolvedStep? {
        val cmd = line.trim()
        if (cmd.isEmpty()) return null
        if (cmd.equals("wait", ignoreCase = true)) return ResolvedStep.Wait(450L)
        waitForRegex.matchEntire(cmd)?.let { m ->
            return ResolvedStep.WaitForLabel(m.groupValues[1].trim().take(96))
        }
        expectRegex.matchEntire(cmd)?.let { m ->
            return ResolvedStep.ExpectLabel(m.groupValues[1].trim().take(96))
        }
        clickLabelRegex.matchEntire(cmd)?.let { m ->
            return ResolvedStep.ClickLabel(m.groupValues[1].trim().take(96))
        }
        // Validate placeholder syntax if present before passing to InstantCommands.
        val probe = cmd.replace(placeholderRegex, "sample")
        val instant = InstantCommands().parse(probe, 1080, 2400) ?: return null
        if (instant.action is AgentAction.Wait) return ResolvedStep.Wait()
        return ResolvedStep.Instant(cmd)
    }

    private fun extractFields(lines: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (line in lines) {
            placeholderRegex.findAll(line).forEach { out.add(it.groupValues[1]) }
        }
        return out.toList()
    }

    private fun splitSteps(body: String): List<String> {
        if (body.contains('|')) return body.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        return body.split(Regex("""\s+(?:then|phir)\s+|;\s*""", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun findKeyIgnoreCase(root: JSONObject, target: String): String? {
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.equals(target, ignoreCase = true)) return k
        }
        return null
    }

    private fun loadRoot(): JSONObject =
        runCatching { JSONObject(store.getString(KEY_ROOT, "{}") ?: "{}") }.getOrElse { JSONObject() }

    private fun saveRoot(root: JSONObject) {
        store.edit().putString(KEY_ROOT, root.toString()).apply()
    }

    companion object {
        private const val KEY_ROOT = "workflows_json"
        private const val MAX_WORKFLOWS = 20
        private const val MAX_STEPS = 12
        private val placeholderRegex = Regex("""\{\{([a-zA-Z][a-zA-Z0-9_]{0,31})\}\}""")
        private val saveRegex = Regex("""^save\s+(?:routine|workflow)\s+(.+?)\s+as\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val deleteRegex = Regex("""^delete\s+(?:routine|workflow)\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val listRegex = Regex("""^list\s+(?:routines|workflows)$""", RegexOption.IGNORE_CASE)
        private val runWithRegex = Regex("""^run\s+(?:routine|workflow)\s+(.+?)\s+(?:with|for)\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val runBareRegex = Regex("""^run\s+(?:routine|workflow)\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val waitForRegex = Regex("""^wait\s+for\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val expectRegex = Regex("""^expect\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val clickLabelRegex = Regex("""^(?:click|tap)\s+(.+)$""", RegexOption.IGNORE_CASE)

        internal fun findMatchingLabel(snapshot: UiTreeSummary.UiSnapshot, label: String): UiTreeSummary.UiElementInfo? =
            UiTargetResolver.findLabel(snapshot.elements.values, label)
    }
}
