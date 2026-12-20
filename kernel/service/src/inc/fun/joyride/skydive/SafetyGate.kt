package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.AiConfig

/**
 * Code-enforced safety gate evaluated before every screen mutation (enhanced with jiwa's `cost.js`):
 * 1. Hard deny rules (dangerous shell text, unsafe URL schemes)
 * 2. Harmless-label whitelist (`orders`, `order history`, `posts`, `bookings`, `payments`, `move up/down`)
 * 3. Fast path for plain single-line text entry into ordinary search/text fields
 * 4. Multilingual risky action floor (pay/delete/send/agree) + typed-message preview on Send
 */
internal object SafetyGate {
    sealed class Verdict {
        data object Allow : Verdict()
        data class Confirm(val prompt: String, val reason: String) : Verdict()
        data class Deny(val reason: String) : Verdict()
    }

    private val backOutWords = Regex("\\b(cancel|dismiss|close|back|no|abort|decline|skip)\\b", RegexOption.IGNORE_CASE)
    private val harmlessTerms = Regex(
        """^(?:orders?|order\s+(?:by|history|list)|posts?|bookings?|payments?|shared|move\s+(?:up|down)|purchases?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val riskyTerms = Regex(
        "(?:" +
            "\\b(?:send|delete|remove|erase|trash|discard|uninstall|wipe|destroy|reset\\s+(?:all|everything|device|factory)|format|" +
            "pay(?:ment)?|buy|purchase|checkout|place\\s+order|complete\\s+order|transfer|withdraw|donate|subscribe|book\\s+(?:now|ticket|flight|room)|" +
            "confirm|submit|post|publish|share|invite|logout|log\\s+out|sign\\s+out|allow|authorize|authorise|approve|grant|" +
            "password|passcode|pin|otp|cvv|card\\s+number|" +
            "enviar|eliminar|pagar|comprar|borrar|publicar|compartir|envoyer|payer|acheter|supprimer|" +
            "bezahlen|kaufen|löschen|senden|teilen|pagare|acquista|elimina|betalen|kopen|verwijderen|" +
            "оплатить|купить|удалить|отправить|zapłać|kup|usuń|wyślij)\\b" +
            "|" +
            "भेजें|हटाएं|मिटाएं|भुगतान|खरीद|साझा|पंपु|పంపు|తొలగించు|చెల్లించు|" +
            "支付|付款|购买|購買|下单|结账|購入|注文|支払|결제|구매|주문|삭제|제거|보내기|전송|" +
            "删除|刪除|清空|卸载|削除|消去|发送|發送|投稿|共有|ادفع|شراء|دفع|حذف|إرسال|نشر" +
            ")",
        RegexOption.IGNORE_CASE,
    )
    private val dangerousShell = Regex(
        "(?:\\b(?:curl|wget)\\b[^\\n]*\\|\\s*(?:ba|z|da)?sh\\b)|\\brm\\s+-rf\\b|\\bmkfs\\b|\\bdd\\s+if=",
        RegexOption.IGNORE_CASE,
    )
    private val sensitiveFieldTerms = Regex(
        "\\b(password|passcode|pin|otp|cvv|ssn|secret|token|key)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val sendTargetRegex = Regex("""^(?:send|enviar|envoyer|senden|invia|отправить|भेजें|पंपु|పంపు|发送|送信|보내기)$""", RegexOption.IGNORE_CASE)

    fun evaluate(
        action: AgentAction,
        targetElement: UiTreeSummary.UiElementInfo?,
        confirmationsEnabled: Boolean,
        config: AiConfig? = null,
        decider: FastDecider? = null,
        typedPreview: String? = null,
    ): Verdict {
        when (action) {
            is AgentAction.Wait,
            is AgentAction.Done,
            is AgentAction.Ask,
            is AgentAction.Ink,
            is AgentAction.Swipe -> return Verdict.Allow

            is AgentAction.OpenUrl -> {
                return when (val parsed = AppLauncher.parseOpenTarget(action.url)) {
                    is AppLauncher.OpenTarget.Rejected -> Verdict.Deny(parsed.reason)
                    is AppLauncher.OpenTarget.Url -> {
                        if (parsed.uri.startsWith("mailto:", ignoreCase = true) && confirmationsEnabled) {
                            Verdict.Confirm("Open email draft (${parsed.uri.take(40)})?", "mail_draft")
                        } else {
                            Verdict.Allow
                        }
                    }
                    is AppLauncher.OpenTarget.App -> Verdict.Allow
                }
            }

            is AgentAction.OpenApp -> return Verdict.Allow

            is AgentAction.PressKey -> {
                val k = action.key.lowercase()
                if (k == "enter" || k == "return") {
                    val label = targetElement?.label.orEmpty() + " " + targetElement?.shortId.orEmpty()
                    if (confirmationsEnabled && isRiskyText(label)) {
                        return Verdict.Confirm("Press $k on \"${targetElement?.label?.ifEmpty { targetElement.shortId } ?: "button"}\"?", "risky_submit")
                    }
                }
                return Verdict.Allow
            }

            is AgentAction.TypeText -> {
                if (dangerousShell.containsMatchIn(action.text)) {
                    return Verdict.Deny("Blocked potentially dangerous shell command")
                }
                val fieldDesc = "${action.target} ${targetElement?.label.orEmpty()} ${targetElement?.shortId.orEmpty()}"
                if (sensitiveFieldTerms.containsMatchIn(fieldDesc)) {
                    return if (confirmationsEnabled) {
                        Verdict.Confirm("Type into sensitive field \"${targetElement?.label?.ifEmpty { targetElement.shortId } ?: action.target}\"?", "sensitive_field")
                    } else {
                        Verdict.Allow
                    }
                }
                // Fast path: plain single-line text into an ordinary named non-risky text/search field.
                val hasNewline = action.text.contains('\n') || action.text.contains('\r')
                if (targetElement != null && targetElement.editable && !hasNewline && !isRiskyText(fieldDesc) && !action.submit) {
                    return Verdict.Allow
                }
                if (confirmationsEnabled && (hasNewline || action.submit) && isRiskyText(fieldDesc)) {
                    return Verdict.Confirm("Type and submit \"${action.text.take(30)}\"?", "submit_text")
                }
                return Verdict.Allow
            }

            is AgentAction.Tap,
            is AgentAction.DoubleTap,
            is AgentAction.LongPress -> {
                val actionTarget = when (action) {
                    is AgentAction.Tap -> action.target
                    is AgentAction.DoubleTap -> action.target
                    is AgentAction.LongPress -> action.target
                    else -> ""
                }
                val actionEffect = when (action) {
                    is AgentAction.Tap -> action.effect
                    is AgentAction.DoubleTap -> action.effect
                    is AgentAction.LongPress -> action.effect
                    else -> ""
                }
                val label = targetElement?.label?.ifEmpty { actionTarget } ?: actionTarget
                val shortId = targetElement?.shortId.orEmpty()
                val combined = "$label $shortId".trim()
                val explicitRisk = if (actionEffect in setOf("send", "pay", "delete", "agree")) actionEffect else null
                val localRisk = explicitRisk ?: if (isRiskyText(combined)) "risky_target" else null
                val actionDesc = "${action.javaClass.simpleName}(${label.ifEmpty { shortId }})"
                val risky = if (localRisk != null) true
                else if (config != null && decider != null && combined.isNotEmpty()) {
                    decider.assessRisk(config, actionDesc, combined, null)
                } else {
                    false
                }
                if (risky && confirmationsEnabled) {
                    val display = label.ifEmpty { shortId }.ifEmpty { "selected button" }.take(36)
                    val isSend = actionEffect == "send" || sendTargetRegex.containsMatchIn(label.trim())
                    val msgSuffix = if (isSend && !typedPreview.isNullOrBlank()) {
                        " · \"${typedPreview.take(40)}\""
                    } else {
                        ""
                    }
                    return Verdict.Confirm("Allow tap on \"$display\"$msgSuffix?", localRisk ?: "decider_risky")
                }
                return Verdict.Allow
            }
        }
    }

    internal fun isRiskyText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (harmlessTerms.matches(clean)) return false
        if (backOutWords.containsMatchIn(clean) && !riskyTerms.containsMatchIn(clean)) return false
        return riskyTerms.containsMatchIn(clean)
    }
}
