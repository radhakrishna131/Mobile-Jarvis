package inc.`fun`.joyride.skydive

import java.security.MessageDigest
import kotlin.math.abs

/**
 * Ported from jiwa's `evidence.js` & `controls/guard.js`:
 * - Duplicate mutating-action blocker (`Attempts`) via per-session SHA-256 signatures
 * - Toggle/switch pre-check (`AlreadySatisfied`) to skip redundant clicks
 * - Pre-tap target freshness check (`isStillPresent`)
 * - Post-action outcome verification (`buildExpectation` + `verifyOutcome`)
 */
internal object ActionVerifier {
    class Attempts {
        private val sentHashes = HashSet<String>()
        var uncertainBlocked: Boolean = false
            private set

        fun reset() {
            sentHashes.clear()
            uncertainBlocked = false
        }

        /**
         * Claims a mutating step before dispatch. Returns error reason if duplicate/unsafe, null if allowed.
         */
        fun claim(action: AgentAction, targetElement: UiTreeSummary.UiElementInfo?, effect: String = ""): String? {
            if (uncertainBlocked) {
                return "Previous mutating input is unconfirmed. Inspect the screen before repeating."
            }
            val label = targetElement?.label.orEmpty()
            val mutating = when (action) {
                is AgentAction.TypeText -> action.submit
                is AgentAction.Tap,
                is AgentAction.DoubleTap,
                is AgentAction.LongPress -> {
                    effect in setOf("send", "pay", "delete", "agree") ||
                        riskySubmitRegex.containsMatchIn(label)
                }
                else -> false
            }
            if (!mutating) return null

            val payload = when (action) {
                is AgentAction.TypeText -> "type:${action.text.trim()}:${action.x}:${action.y}"
                is AgentAction.Tap -> "tap:${label.lowercase()}:${action.x / 12}:${action.y / 12}"
                is AgentAction.DoubleTap -> "dbl:${label.lowercase()}:${action.x / 12}:${action.y / 12}"
                is AgentAction.LongPress -> "long:${label.lowercase()}:${action.x / 12}:${action.y / 12}"
                else -> action.toString()
            }
            val sig = sha256(payload)
            if (!sentHashes.add(sig)) {
                uncertainBlocked = true
                return "Duplicate mutating action blocked (${label.ifEmpty { "action" }}). Check screen first."
            }
            return null
        }

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    sealed class Expectation {
        data class StateToggle(
            val label: String,
            val oldChecked: Boolean,
            val desiredChecked: Boolean?,
            val x: Int,
            val y: Int,
        ) : Expectation()

        data class SemanticFlip(
            val fromLabel: String,
            val expectedFlip: String,
            val x: Int,
            val y: Int,
        ) : Expectation()

        data class ClickAt(
            val x: Int,
            val y: Int,
            val targetLabel: String,
            val windowApp: String,
            val oldCount: Int,
        ) : Expectation()
    }

    data class VerificationResult(
        val confirmed: Boolean,
        val feedback: String,
    )

    private val semanticPairs = mapOf(
        "connect" to "disconnect",
        "disconnect" to "connect",
        "pause" to "play",
        "play" to "pause",
        "mute" to "unmute",
        "unmute" to "mute",
        "subscribe" to "unsubscribe",
        "unsubscribe" to "subscribe",
        "follow" to "following",
        "like" to "liked",
    )

    private val riskySubmitRegex = Regex(
        """^(?:send|pay|delete|publish|submit|purchase|buy|transfer|confirm|upload|post)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val turnOnRegex = Regex("""\b(?:turn\s+on|enable|activate|switch\s+on|chalu\s+karo|on\s+karo)\b""", RegexOption.IGNORE_CASE)
    private val turnOffRegex = Regex("""\b(?:turn\s+off|disable|deactivate|switch\s+off|band\s+karo|off\s+karo)\b""", RegexOption.IGNORE_CASE)

    /** Infers desired switch state from user goal ("Turn on Wi-Fi" -> true, "Turn off" -> false). */
    fun desiredStateFromGoal(goal: String): Boolean? = when {
        turnOnRegex.containsMatchIn(goal) && !turnOffRegex.containsMatchIn(goal) -> true
        turnOffRegex.containsMatchIn(goal) && !turnOnRegex.containsMatchIn(goal) -> false
        else -> null
    }

    /** Returns true if tapping a toggle/switch/checkbox would undo a state that is already satisfied. */
    fun isAlreadySatisfied(target: UiTreeSummary.UiElementInfo?, desiredChecked: Boolean?): Boolean {
        if (target == null || desiredChecked == null) return false
        if (!target.checkable) return false
        return target.checked == desiredChecked
    }

    /** Verifies right before touch injection that a targeted UI element is still present at roughly the same spot. */
    fun isStillPresent(
        expected: UiTreeSummary.UiElementInfo,
        freshSnapshot: UiTreeSummary.UiSnapshot,
    ): Boolean {
        val byCoord = freshSnapshot.elements.values.firstOrNull { el ->
            abs(el.centerX - expected.centerX) <= 28 &&
                abs(el.centerY - expected.centerY) <= 28 &&
                (expected.label.isEmpty() || UiTargetResolver.nameScore(el.label, expected.label) >= 2)
        }
        return byCoord != null
    }

    fun buildExpectation(
        action: AgentAction,
        target: UiTreeSummary.UiElementInfo?,
        before: UiTreeSummary.UiSnapshot,
        desiredChecked: Boolean?,
    ): Expectation? {
        if (action !is AgentAction.Tap && action !is AgentAction.DoubleTap) return null
        val x = if (action is AgentAction.Tap) action.x else (action as AgentAction.DoubleTap).x
        val y = if (action is AgentAction.Tap) action.y else (action as AgentAction.DoubleTap).y
        val label = target?.label.orEmpty()

        if (target != null && target.checkable) {
            return Expectation.StateToggle(
                label = label,
                oldChecked = target.checked,
                desiredChecked = desiredChecked,
                x = x,
                y = y,
            )
        }

        val norm = label.lowercase().removeSuffix(" button").trim()
        val flipped = semanticPairs[norm]
        if (flipped != null) {
            return Expectation.SemanticFlip(
                fromLabel = label,
                expectedFlip = flipped,
                x = x,
                y = y,
            )
        }

        return Expectation.ClickAt(
            x = x,
            y = y,
            targetLabel = label,
            windowApp = before.focusedApp,
            oldCount = before.elements.size,
        )
    }

    fun verifyOutcome(
        expectation: Expectation?,
        before: UiTreeSummary.UiSnapshot,
        after: UiTreeSummary.UiSnapshot,
        frameChanged: Boolean,
    ): VerificationResult {
        if (expectation == null) return VerificationResult(true, "Action executed.")

        return when (expectation) {
            is Expectation.StateToggle -> {
                val nowEl = after.elements.values.firstOrNull {
                    abs(it.centerX - expectation.x) <= 36 && abs(it.centerY - expectation.y) <= 36
                }
                val changed = nowEl != null && nowEl.checked != expectation.oldChecked
                val matchedDesired = expectation.desiredChecked == null || nowEl?.checked == expectation.desiredChecked
                if (changed && matchedDesired) {
                    VerificationResult(true, "Verified: \"${expectation.label}\" state changed to ${if (nowEl!!.checked) "ON" else "OFF"}.")
                } else if (!frameChanged && nowEl?.checked == expectation.oldChecked) {
                    VerificationResult(false, "No visible change on toggle \"${expectation.label}\". Check the screen before repeating.")
                } else {
                    VerificationResult(true, "Screen updated after toggle.")
                }
            }
            is Expectation.SemanticFlip -> {
                val flippedPresent = after.elements.values.any {
                    UiTargetResolver.nameScore(it.label, expectation.expectedFlip) >= 2 &&
                        abs(it.centerX - expectation.x) <= 90 &&
                        abs(it.centerY - expectation.y) <= 90
                }
                when {
                    flippedPresent -> VerificationResult(true, "Verified: control transitioned to \"${expectation.expectedFlip}\".")
                    frameChanged -> VerificationResult(true, "Screen updated after clicking \"${expectation.fromLabel}\".")
                    else -> VerificationResult(false, "No visible change after clicking \"${expectation.fromLabel}\". Inspect screen before repeating.")
                }
            }
            is Expectation.ClickAt -> {
                val appChanged = after.focusedApp.isNotEmpty() &&
                    expectation.windowApp.isNotEmpty() &&
                    after.focusedApp != expectation.windowApp
                val treeChanged = abs(after.elements.size - expectation.oldCount) >= 2
                if (frameChanged || appChanged || treeChanged) {
                    VerificationResult(true, "Click resulted in visible UI update.")
                } else {
                    VerificationResult(
                        false,
                        "No visible change near click(${expectation.x},${expectation.y}). Do not repeat the same click blindly; inspect the screen for another target.",
                    )
                }
            }
        }
    }
}
