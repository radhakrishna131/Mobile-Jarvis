package inc.`fun`.joyride.skydive

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Ported from jiwa's `controls/map.js` + `visual-target.js`:
 * - `nameScore` / `aim()`: snaps VLM coordinates to the true center of the matched accessibility control
 * - `ordered()`: groups controls in visual row order and filters out Sponsored / Ad / Shorts noise for ordinals
 * - `findLabel()`: resolves unique controls by visible label or role.
 */
internal object UiTargetResolver {
    data class AimResult(
        val x: Int,
        val y: Int,
        val element: UiTreeSummary.UiElementInfo,
        val namedMatch: Boolean,
    )

    private val nonWordRegex = Regex("""[^\p{L}\p{N}]+""")
    private val shortcutSuffixRegex = Regex("""\s+\((?:ctrl|alt|cmd|command|shift)\+[a-z0-9+ ]+\)$""", RegexOption.IGNORE_CASE)
    private val adOrShortRegex = Regex("""\b(?:sponsored|promoted|ad\b|shorts?|advertisement)\b""", RegexOption.IGNORE_CASE)

    fun normalizeWords(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        return nonWordRegex.replace(nfkc, " ").trim()
    }

    fun nameScore(name: String?, target: String?): Int {
        val a = normalizeWords(name)
        val b = normalizeWords(target)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 3
        if ((b.length >= 2 && (" $a ").contains(" $b ")) || (a.length >= 2 && (" $b ").contains(" $a "))) {
            return 2
        }
        return if (b.length >= 3 && (a.contains(b) || b.contains(a))) 1 else 0
    }

    fun findLabel(
        elements: Collection<UiTreeSummary.UiElementInfo>,
        label: String,
    ): UiTreeSummary.UiElementInfo? {
        fun cleanQuery(s: String): String =
            Normalizer.normalize(s, Normalizer.Form.NFC)
                .lowercase()
                .trim()
                .let { shortcutSuffixRegex.replace(it, "") }
                .removeSuffix("...")
                .removeSuffix("…")
                .trim()

        val q = cleanQuery(label)
        if (q.isEmpty()) return null
        val matches = elements.filter { el ->
            val full = cleanQuery(el.label)
            full == q || "$full ${el.role}" == q
        }
        if (matches.size == 1) return matches.first()
        val nonFields = matches.filter { !it.editable }
        return if (nonFields.size == 1) nonFields.first() else null
    }

    /**
     * Snaps a tap coordinate `(x, y)` onto the matching accessibility control within `10%` of screen
     * size (or unique exact-name match within `20%`). Inside editable fields, keeps AI's `x` if already inside bounds.
     */
    fun aim(
        elements: Collection<UiTreeSummary.UiElementInfo>,
        targetLabel: String?,
        x: Int,
        y: Int,
        captureWidth: Int,
        captureHeight: Int,
    ): AimResult? {
        if (elements.isEmpty()) return null
        val items = elements.filter { it.clickable || it.editable || it.checkable || it.label.isNotEmpty() }
        if (items.isEmpty()) return null

        fun gap(c: UiTreeSummary.UiElementInfo): Double {
            val dx = max(0, max(c.left - x, x - c.right)).toDouble()
            val dy = max(0, max(c.top - y, y - c.bottom)).toDouble()
            return hypot(dx, dy)
        }

        fun area(c: UiTreeSummary.UiElementInfo): Long =
            max(1, c.right - c.left).toLong() * max(1, c.bottom - c.top).toLong()

        fun pointFor(c: UiTreeSummary.UiElementInfo): Pair<Int, Int> {
            return if (c.editable && x in (c.left + 2)..(c.right - 2) && gap(c) == 0.0) {
                x to c.centerY
            } else {
                c.centerX to c.centerY
            }
        }

        val reach = 0.10 * max(captureWidth, captureHeight).toDouble()
        val cleanTarget = targetLabel?.trim().orEmpty()
        if (cleanTarget.isNotEmpty()) {
            var bestScore = 0
            val candidates = mutableListOf<UiTreeSummary.UiElementInfo>()
            for (c in items) {
                val score = nameScore(c.label, cleanTarget)
                if (score == 0 || gap(c) > reach) continue
                if (score > bestScore) {
                    bestScore = score
                    candidates.clear()
                }
                if (score == bestScore) candidates.add(c)
            }
            candidates.sortWith(compareBy<UiTreeSummary.UiElementInfo> { gap(it) }.thenBy { area(it) })
            val first = candidates.getOrNull(0)
            val second = candidates.getOrNull(1)
            // If two different targets are tied equally near an inexact click, keep AI's point.
            if (first != null && !(second != null && gap(second) - gap(first) < 4.0 && gap(first) > 0.0)) {
                val (px, py) = pointFor(first)
                return AimResult(px, py, first, namedMatch = true)
            }

            // Fallback within 20% for exact normalized names when model missed the control width.
            if (candidates.isEmpty()) {
                val far = items
                    .filter { nameScore(it.label, cleanTarget) >= 3 && gap(it) <= 2.0 * reach }
                    .sortedWith(compareBy<UiTreeSummary.UiElementInfo> { gap(it) }.thenBy { area(it) })
                val near = far.getOrNull(0)
                val other = far.getOrNull(1)
                if (near != null && !(other != null && gap(other) < 2.0 * gap(near))) {
                    val (px, py) = pointFor(near)
                    return AimResult(px, py, near, namedMatch = true)
                }
            }
        }

        // Otherwise snap to smallest interactive control directly under (x, y).
        val under = items
            .filter { gap(it) == 0.0 && (it.clickable || it.editable || it.checkable) }
            .minByOrNull { area(it) } ?: return null
        val (px, py) = pointFor(under)
        return AimResult(px, py, under, namedMatch = false)
    }

    /**
     * Groups elements into visual rows (`|y1 - y2| <= 45% * min(h1, h2)`) sorted left-to-right,
     * optionally filtering out Sponsored/Ad/Shorts cards.
     */
    fun ordered(
        elements: Collection<UiTreeSummary.UiElementInfo>,
        filterAds: Boolean = true,
    ): List<UiTreeSummary.UiElementInfo> {
        val interactive = elements
            .filter { (it.clickable || it.checkable || it.role == "button") && it.label.isNotEmpty() }
            .filter { !filterAds || !adOrShortRegex.containsMatchIn(it.label) }
            .sortedWith(compareBy<UiTreeSummary.UiElementInfo> { it.centerY }.thenBy { it.centerX })

        if (interactive.isEmpty()) return emptyList()
        val rows = mutableListOf<MutableList<UiTreeSummary.UiElementInfo>>()
        for (el in interactive) {
            val h = max(12, el.bottom - el.top)
            val lastRow = rows.lastOrNull()
            if (lastRow == null) {
                rows.add(mutableListOf(el))
            } else {
                val ref = lastRow[0]
                val refH = max(12, ref.bottom - ref.top)
                if (abs(el.centerY - ref.centerY) <= min(h, refH) * 0.45) {
                    lastRow.add(el)
                } else {
                    rows.add(mutableListOf(el))
                }
            }
        }
        return rows.flatMap { row -> row.sortedBy { it.centerX } }
    }
}
