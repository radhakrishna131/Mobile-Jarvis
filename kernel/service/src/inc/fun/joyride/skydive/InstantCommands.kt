package inc.`fun`.joyride.skydive

import java.text.Normalizer

/**
 * Zero-LLM fast path for common single-intent commands (scroll, back, home, click, type, open, ordinal tap).
 * Enhanced with jiwa's Unicode NFC normalization + Hindi/Hinglish/multilingual shortcuts & app aliases.
 */
internal class InstantCommands(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class InstantMatch(
        val action: AgentAction,
        val summary: String,
    )

    private data class LastScroll(
        val direction: String,
        val fraction: Float,
        val atMs: Long,
    )

    private var lastScroll: LastScroll? = null

    fun parse(
        rawInput: String,
        width: Int,
        height: Int,
        cursor: Pair<Int, Int>? = null,
        elements: Collection<UiTreeSummary.UiElementInfo> = emptyList(),
    ): InstantMatch? {
        var text = Normalizer.normalize(rawInput, Normalizer.Form.NFC).trim()
        if (text.isEmpty() || text.length > 240) return null
        text = politePrefix.replace(text, "").trim()
        text = politeSuffix.replace(text, "").trim()
        text = text.trimEnd('.', '!', '?', '।', '。')
        if (text.isEmpty()) return null

        val lower = text.lowercase()

        // Explicit `type ...` or Hinglish `likho ...` accepts arbitrary payload text before tasky check.
        typeRegex.matchEntire(text)?.let { m ->
            val content = m.groupValues[1].trim().let { raw ->
                if ((raw.startsWith('"') && raw.endsWith('"') && raw.length >= 2) ||
                    (raw.startsWith('\'') && raw.endsWith('\'') && raw.length >= 2)
                ) raw.substring(1, raw.length - 1)
                else raw
            }
            if (content.isNotEmpty()) {
                return InstantMatch(
                    AgentAction.TypeText("Instant type", "Typing", "", content),
                    "type \"${content.take(24)}\"",
                )
            }
        }

        // Ordinal visual tap ("tap/click/play the second result/video/button")
        if (elements.isNotEmpty()) {
            ordinalTap(lower, elements)?.let { return it }
        }

        // Repeat last scroll ("again", "a little more", "thoda aur").
        when (lower) {
            "again", "one more", "another", "another one", "ek baar aur", "phir se" -> {
                val prev = lastScroll?.takeIf { nowMs() - it.atMs <= REPEAT_WINDOW_MS }
                if (prev != null) return makeScroll(prev.direction, prev.fraction, width, height)
            }
            "a little more", "little more", "scroll a little more", "thoda aur", "aur thoda", "थोड़ा और" -> {
                val prev = lastScroll?.takeIf { nowMs() - it.atMs <= REPEAT_WINDOW_MS }
                if (prev != null) return makeScroll(prev.direction, (prev.fraction * 0.5f).coerceAtLeast(0.15f), width, height)
            }
            "another page", "next page" -> {
                val prev = lastScroll?.takeIf { nowMs() - it.atMs <= REPEAT_WINDOW_MS }
                if (prev != null) return makeScroll(prev.direction, 1.0f, width, height)
            }
        }

        // Hinglish / Hindi scroll commands ("neeche scroll karo", "upar karo", "नीचे स्क्रॉल करो")
        hinglishScrollRegex.matchEntire(lower)?.let { m ->
            val dirWord = m.groupValues[1].lowercase()
            val dir = if (dirWord in setOf("upar", "up", "ऊपर")) "up" else "down"
            return makeScroll(dir, 1.0f, width, height)
        }

        // Reject multi-step/complex sentences so they go to the AI model.
        if (taskyRegex.containsMatchIn(text)) return null

        // Scroll & page navigation
        pageScrollRegex.matchEntire(lower)?.let { m ->
            val dir = m.groupValues[1]
            val fraction = if (m.groupValues[2].isNotEmpty()) 0.5f else parseNum(m.groupValues[3]).coerceIn(1, 5).toFloat()
            return makeScroll(dir, fraction, width, height)
        }
        scrollRegex.matchEntire(lower)?.let { m ->
            val dir = m.groupValues[1]
            val modNum = m.groupValues[2].toIntOrNull()
            val modWord = m.groupValues[3].lowercase()
            val fraction = when {
                modNum != null -> modNum.coerceIn(1, 5).toFloat()
                modWord.contains("little") || modWord == "more" -> 0.45f
                modWord.contains("lot") -> 1.6f
                else -> 1.0f
            }
            return makeScroll(dir, fraction, width, height)
        }
        pageKeyRegex.matchEntire(lower)?.let { m ->
            return makeScroll(m.groupValues[1], 1.0f, width, height)
        }

        // System navigation (English, Spanish, Hindi/Hinglish)
        if (backRegex.matches(lower)) {
            return InstantMatch(AgentAction.PressKey("Instant back", "Going back", "", "back"), "back")
        }
        if (homeRegex.matches(lower)) {
            return InstantMatch(AgentAction.PressKey("Instant home", "Going home", "", "home"), "home")
        }
        if (recentsRegex.matches(lower)) {
            return InstantMatch(AgentAction.PressKey("Instant recents", "Opening recents", "", "recents"), "recents")
        }
        if (drawerRegex.matches(lower)) {
            return InstantMatch(AgentAction.PressKey("Instant drawer", "Opening app drawer", "", "apps"), "apps")
        }

        // Cursor-based clicks ("click", "double click", "right click")
        clickRegex.matchEntire(lower)?.let { m ->
            val pt = cursor ?: ((width / 2) to (height / 2))
            val kind = m.groupValues[1].lowercase()
            val action = when (kind) {
                "double" -> AgentAction.DoubleTap("Instant double tap", "", "", pt.first, pt.second)
                "right", "long" -> AgentAction.LongPress("Instant long press", "", "", pt.first, pt.second)
                else -> AgentAction.Tap("Instant tap", "", "", pt.first, pt.second)
            }
            return InstantMatch(action, "${if (kind.isEmpty()) "tap" else "$kind tap"}(${pt.first},${pt.second})")
        }

        // Direct open: both "open <target>" and Hindi/Hinglish "<target> kholo" / "kholo <target>"
        val openTargetRaw = openRegex.matchEntire(text)?.groupValues?.get(1)
            ?: hinglishOpenSuffixRegex.matchEntire(text)?.groupValues?.get(1)
            ?: hinglishOpenPrefixRegex.matchEntire(text)?.groupValues?.get(1)

        openTargetRaw?.let { rawName ->
            val cleaned = articleRegex.replace(rawName.trim(), "").trim()
            if (cleaned.isNotEmpty() && cleaned.split(' ').size <= 4) {
                val mapped = normalizeAppAlias(cleaned)
                return when (val parsed = AppLauncher.parseOpenTarget(mapped)) {
                    is AppLauncher.OpenTarget.Url ->
                        InstantMatch(AgentAction.OpenUrl("Instant open URL", "Opening $mapped", "", parsed.uri), "open_url($mapped)")
                    is AppLauncher.OpenTarget.App ->
                        InstantMatch(AgentAction.OpenApp("Instant open app", "Opening ${parsed.name}", "", parsed.name), "open_app(${parsed.name})")
                    is AppLauncher.OpenTarget.Rejected -> null
                }
            }
        }

        return null
    }

    private fun ordinalTap(
        lower: String,
        elements: Collection<UiTreeSummary.UiElementInfo>,
    ): InstantMatch? {
        val m = ordinalRegex.matchEntire(lower) ?: return null
        val ordIdx = ordinalIndex(m.groupValues[1]) ?: return null
        val kindHint = m.groupValues[2].lowercase()
        val ordered = UiTargetResolver.ordered(elements, filterAds = true)
        val filtered = when {
            kindHint in setOf("switch", "toggle", "checkbox") -> ordered.filter { it.checkable }
            kindHint in setOf("tab") -> ordered.filter { it.role == "tab" }
            kindHint in setOf("button", "btn") -> ordered.filter { it.role == "button" || it.clickable }
            else -> ordered
        }
        val chosen = if (ordIdx == -1) filtered.lastOrNull() else filtered.getOrNull(ordIdx)
        chosen ?: return null
        return InstantMatch(
            AgentAction.Tap("Ordinal item #${chosen.id}", "Tapping ${chosen.label}", "", chosen.centerX, chosen.centerY, chosen.id, chosen.label),
            "tap #${chosen.id} (${chosen.label.take(24)})",
        )
    }

    private fun ordinalIndex(word: String): Int? = when (word.lowercase()) {
        "1st", "first", "pahla", "pehle" -> 0
        "2nd", "second", "doosra", "dusra" -> 1
        "3rd", "third", "teesra", "tisra" -> 2
        "4th", "fourth", "chautha" -> 3
        "5th", "fifth", "panchva" -> 4
        "last", "aakhiri", "akhiri" -> -1
        else -> null
    }

    private fun makeScroll(direction: String, fraction: Float, width: Int, height: Int): InstantMatch {
        lastScroll = LastScroll(direction, fraction, nowMs())
        val cx = width / 2
        val cy = height / 2
        val dx = (width * 0.35f * fraction).toInt().coerceAtLeast(40)
        val dy = (height * 0.50f * fraction).toInt().coerceAtLeast(60)
        fun clampX(v: Int) = v.coerceIn(0, (width - 1).coerceAtLeast(0))
        fun clampY(v: Int) = v.coerceIn(0, (height - 1).coerceAtLeast(0))
        val (fx, fy, tx, ty) = when (direction.lowercase()) {
            "up" -> listOf(cx, clampY(cy - dy), cx, clampY(cy + dy))
            "left" -> listOf(clampX(cx - dx), cy, clampX(cx + dx), cy)
            "right" -> listOf(clampX(cx + dx), cy, clampX(cx - dx), cy)
            else -> listOf(cx, clampY(cy + dy), cx, clampY(cy - dy))
        }
        return InstantMatch(
            AgentAction.Swipe("Instant scroll $direction", "", "", fx, fy, tx, ty),
            "scroll $direction",
        )
    }

    private fun parseNum(token: String): Int = when (token.lowercase()) {
        "a", "one" -> 1
        "two" -> 2
        "three" -> 3
        "four" -> 4
        "five" -> 5
        else -> token.toIntOrNull() ?: 1
    }

    private fun normalizeAppAlias(raw: String): String {
        val key = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        return appAliases[key] ?: raw
    }

    companion object {
        private const val REPEAT_WINDOW_MS = 15_000L
        private val politePrefix = Regex("^(?:please\\s+|hey\\s+jarvis[,\\s]+|jarvis[,\\s]+|can you\\s+|could you\\s+|zara\\s+|भाई\\s+)+", RegexOption.IGNORE_CASE)
        private val politeSuffix = Regex("\\s+(?:please|kijiye|kar de)[.!।]*$", RegexOption.IGNORE_CASE)
        private val taskyRegex = Regex("\\b(and|then|aur|phir|in|into|on|onto|to|with|for|from|at|about|after|before|until|so|that|which|if|mein|me|ke)\\b|[,;!?]", RegexOption.IGNORE_CASE)
        private val articleRegex = Regex("^(?:the|my|a|an)\\s+", RegexOption.IGNORE_CASE)
        private val typeRegex = Regex("^(?:type|likho|लिखो)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val scrollRegex = Regex("^(?:scroll|swipe)\\s+(up|down|left|right)(?:\\s+(?:by\\s+)?(\\d{1,2})|\\s+(a\\s+(?:little\\s+)?bit|a\\s+little|a\\s+lot|more))?$", RegexOption.IGNORE_CASE)
        private val hinglishScrollRegex = Regex("^(?:page\\s+ko\\s+|is\\s+page\\s+ko\\s+)?(neeche|upar|नीचे|ऊपर)\\s+(?:scroll|स्क्रॉल)(?:\\s+(?:karo|करो|kar\\s+do))?$", RegexOption.IGNORE_CASE)
        private val pageScrollRegex = Regex("^(?:scroll|go|move)\\s+(up|down)\\s+(?:by\\s+)?(?:(half)\\s+(?:a\\s+|of\\s+a\\s+)?|(a|one|two|three|four|five|\\d{1,2})\\s+(?:full\\s+|whole\\s+)?)(?:page|screen)s?$", RegexOption.IGNORE_CASE)
        private val pageKeyRegex = Regex("^page\\s+(up|down)$", RegexOption.IGNORE_CASE)
        private val backRegex = Regex("^(?:go\\s+)?back|peeche\\s+jao|wapas\\s+jao|पीछे\\s+जाओ|वापस|atr[aá]s|volver$", RegexOption.IGNORE_CASE)
        private val homeRegex = Regex("^(?:go\\s+)?(?:to\\s+)?home(?:\\s+screen)?|home\\s+jao|होम\\s+जाओ$", RegexOption.IGNORE_CASE)
        private val recentsRegex = Regex("^(?:open\\s+)?(?:recents|recent\\s+apps|app\\s+switcher)$", RegexOption.IGNORE_CASE)
        private val drawerRegex = Regex("^(?:open\\s+)?(?:app\\s+drawer|all\\s+apps|spotlight)$", RegexOption.IGNORE_CASE)
        private val clickRegex = Regex("^(?:(double|right|long)[\\s-]+)?(?:click|tap|press)(?:\\s+(?:here|there|it|that))?$", RegexOption.IGNORE_CASE)
        private val openRegex = Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val hinglishOpenSuffixRegex = Regex("^(.+?)\\s+(?:kholo|khol\\s+do|chalu\\s+karo|खोलो)$", RegexOption.IGNORE_CASE)
        private val hinglishOpenPrefixRegex = Regex("^(?:kholo|खोलो)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val ordinalRegex = Regex("^(?:tap|click|open|play|select)\\s+(?:the\\s+)?(1st|first|2nd|second|3rd|third|4th|fourth|5th|fifth|last|pahla|pehle|doosra|dusra|teesra|tisra|chautha|panchva)\\s+(result|video|item|button|btn|tab|switch|toggle|checkbox|link|one)$", RegexOption.IGNORE_CASE)

        private val appAliases = mapOf(
            "क्रोम" to "Chrome",
            "यूट्यूब" to "YouTube",
            "व्हाट्सएप" to "WhatsApp",
            "वॉट्सऐप" to "WhatsApp",
            "सेटिंग्स" to "Settings",
            "कैलकुलेटर" to "Calculator",
            "नोटपैड" to "Notes",
            "गैलरी" to "Photos",
            "कैमरा" to "Camera",
            "म्यूजिक" to "YouTube Music",
            "browser" to "Chrome",
        )
    }
}
