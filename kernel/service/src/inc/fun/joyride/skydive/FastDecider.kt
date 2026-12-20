package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.AiClient
import inc.`fun`.joyride.AiConfig
import org.json.JSONObject

/**
 * Two-model split helper: answers bounded yes/no questions (risk check, done check)
 * using local heuristics by default, or an optional fast decision model when configured.
 */
internal class FastDecider(private val client: AiClient = AiClient()) {
    fun assessRisk(
        config: AiConfig,
        actionDescription: String,
        targetLabel: String,
        localRiskHint: String?,
    ): Boolean {
        // Local risky floor always wins; optional cloud decider only checks ambiguous edge cases.
        if (localRiskHint != null) return true
        val deciderModel = config.deciderModel.trim()
        if (deciderModel.isEmpty() || !config.isReady()) return false

        val deciderConfig = config.copy(model = deciderModel)
        return runCatching {
            val reply = client.complete(
                config = deciderConfig,
                systemPrompt = "You are a strict safety classifier. Reply ONLY with {\"risky\":true|false}. " +
                    "Mark risky=true ONLY for irreversible actions: sending messages/emails, deleting data, payments/purchases, uninstalling, or entering credentials.",
                history = emptyList(),
                userPrompt = "Action: $actionDescription\nTarget element: $targetLabel",
                jpegBytes = null,
            )
            JSONObject(AgentProtocol.extractJsonObject(reply).toString()).optBoolean("risky", false)
        }.getOrDefault(false)
    }

    fun isTaskLikelyComplete(say: String): Boolean {
        val lower = say.lowercase()
        return lower.startsWith("done") || lower.contains("completed") || lower.contains("finished")
    }
}
