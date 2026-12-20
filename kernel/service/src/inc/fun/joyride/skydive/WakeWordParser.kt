package inc.`fun`.joyride.skydive

/** Matches the "jarvis" wake word (including common STT phonetic variants) on word boundaries across N-best hypotheses. */
internal object WakeWordParser {
    data class Match(val command: String)

    private val pattern = Regex(
        """(?:^|\s)(?:(?:hey|hi|ok|okay|hello|yo|please)[\s,]+)*(?:jar\s?vis|jer\s?vis|jar\s?wis|jarvish|jer\s?vish|jarves|jerves|jarvas|jarvice|jarvos|javis|jarvies|charvis|darvis|garvis|yarvis|जार्विस|జార్విస్)\b[\s,.:;!?-]*(.*)$""",
        RegexOption.IGNORE_CASE,
    )

    fun match(transcript: String?): Match? {
        val text = transcript?.trim().orEmpty()
        if (text.isEmpty()) return null
        val found = pattern.find(text) ?: return null
        return Match(found.groupValues[1].trim())
    }

    fun matchAny(candidates: List<String>?): Match? {
        if (candidates.isNullOrEmpty()) return null
        for (candidate in candidates) {
            match(candidate)?.let { return it }
        }
        return null
    }
}
