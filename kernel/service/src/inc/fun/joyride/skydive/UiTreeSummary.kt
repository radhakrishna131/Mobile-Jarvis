package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Builds a multi-window, cycle-guarded, privacy-safe summary of visible UI elements
 * with numbered element IDs (#1..#N), bounds, and capture pixel coordinates, plus 750ms grace caching.
 */
internal object UiTreeSummary {
    data class UiElementInfo(
        val id: Int,
        val label: String,
        val shortId: String,
        val editable: Boolean,
        val clickable: Boolean,
        val centerX: Int,
        val centerY: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val selected: Boolean = false,
        val role: String = if (editable) "field" else if (checkable) "switch" else "button",
    )

    data class UiSnapshot(
        val text: String,
        val elements: Map<Int, UiElementInfo>,
        val focusedApp: String = "",
    ) {
        val elementCenters: Map<Int, Pair<Int, Int>>
            get() = elements.mapValues { (_, e) -> e.centerX to e.centerY }

        fun findElementAt(x: Int, y: Int): UiElementInfo? =
            elements.values
                .filter { x in it.left..it.right && y in it.top..it.bottom }
                .minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top).toLong() }
    }

    private const val MAX_DEPTH = 32
    private const val MAX_NODES_SCANNED = 420
    private const val MAX_ELEMENTS = 80
    private const val STALE_GRACE_MS = 750L

    private var cachedApp: String? = null
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedAtMs = 0L
    private var cachedSnapshot: UiSnapshot? = null

    fun summarizeWindows(
        ownPackage: String,
        activeRoot: AccessibilityNodeInfo?,
        windows: List<AccessibilityWindowInfo>?,
        focusedApp: String?,
        screen: Rect,
        captureWidth: Int,
        captureHeight: Int,
    ): UiSnapshot {
        val roots = resolveRoots(ownPackage, activeRoot, windows)
        return summarizeRoots(roots, focusedApp, screen, captureWidth, captureHeight)
    }

    fun summarize(
        root: AccessibilityNodeInfo?,
        focusedApp: String?,
        screen: Rect,
        captureWidth: Int,
        captureHeight: Int,
    ): UiSnapshot {
        val roots = if (root != null) listOf(root) else emptyList()
        return summarizeRoots(roots, focusedApp, screen, captureWidth, captureHeight)
    }

    private fun resolveRoots(
        ownPackage: String,
        activeRoot: AccessibilityNodeInfo?,
        windows: List<AccessibilityWindowInfo>?,
    ): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = mutableSetOf<Int>()

        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString()
            if (pkg != ownPackage) {
                roots.add(activeRoot)
                if (activeRoot.windowId != -1) seenWindowIds.add(activeRoot.windowId)
            }
        }

        if (windows != null) {
            windows
                .filter {
                    it.displayId == 0 &&
                        (it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                            it.type == AccessibilityWindowInfo.TYPE_SYSTEM)
                }
                .sortedByDescending { it.layer }
                .forEach { win ->
                    if (win.id != -1 && win.id in seenWindowIds) return@forEach
                    val root = runCatching { win.root }.getOrNull() ?: return@forEach
                    val pkg = root.packageName?.toString() ?: return@forEach
                    if (pkg == ownPackage || !navigationAllowed(win.type, pkg, root)) return@forEach
                    if (roots.none { it === root }) {
                        roots.add(root)
                        if (win.id != -1) seenWindowIds.add(win.id)
                    }
                }
        }
        return roots
    }

    private fun summarizeRoots(
        roots: List<AccessibilityNodeInfo>,
        focusedApp: String?,
        screen: Rect,
        captureWidth: Int,
        captureHeight: Int,
    ): UiSnapshot {
        val header = buildString {
            if (!focusedApp.isNullOrBlank()) append("Focused app: ").append(focusedApp).append('\n')
            append("Screen: ").append(captureWidth).append('x').append(captureHeight)
        }
        if (roots.isEmpty() || screen.width() <= 0 || screen.height() <= 0) {
            return reuseCachedIfFresh(focusedApp, captureWidth, captureHeight)
                ?: UiSnapshot(header, emptyMap())
        }

        val lines = mutableListOf<String>()
        val elements = LinkedHashMap<Int, UiElementInfo>()
        var scanned = 0
        var nextId = 1
        val bounds = Rect()
        val visited = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())

        data class Frame(val node: AccessibilityNodeInfo, val depth: Int)
        val queue = ArrayDeque<Frame>()
        for (root in roots) {
            if (visited.add(root)) queue.add(Frame(root, 0))
        }

        while (queue.isNotEmpty() && scanned < MAX_NODES_SCANNED && lines.size < MAX_ELEMENTS) {
            val (node, depth) = queue.removeFirst()
            scanned++
            if (depth > MAX_DEPTH) continue
            if (!node.isVisibleToUser) continue
            if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) continue

            val label = sequenceOf(
                node.text?.toString(),
                node.contentDescription?.toString(),
                node.hintText?.toString(),
                if (Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString() else null,
            ).mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() }

            val shortId = node.viewIdResourceName?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val interactive = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isCheckable || node.isScrollable

            if (interactive || label != null) {
                node.getBoundsInScreen(bounds)
                if (isVisibleOnScreen(bounds, screen) && bounds.width() > 4 && bounds.height() > 4) {
                    val cl = maxOf(bounds.left, screen.left)
                    val ct = maxOf(bounds.top, screen.top)
                    val cr = minOf(bounds.right, screen.right)
                    val cb = minOf(bounds.bottom, screen.bottom)
                    val sx = captureWidth.toFloat() / screen.width()
                    val sy = captureHeight.toFloat() / screen.height()
                    val pl = ((cl - screen.left) * sx).toInt().coerceIn(0, (captureWidth - 1).coerceAtLeast(0))
                    val pt = ((ct - screen.top) * sy).toInt().coerceIn(0, (captureHeight - 1).coerceAtLeast(0))
                    val pr = ((cr - screen.left) * sx).toInt().coerceIn(pl, (captureWidth - 1).coerceAtLeast(0))
                    val pb = ((cb - screen.top) * sy).toInt().coerceIn(pt, (captureHeight - 1).coerceAtLeast(0))
                    val px = (pl + pr) / 2
                    val py = (pt + pb) / 2

                    val tags = buildList {
                        if (node.isEditable) add("editable")
                        if (node.isClickable) add("tap")
                        if (node.isLongClickable) add("longTap")
                        if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                        if (node.isScrollable) add("scroll")
                        if (node.isFocused) add("focused")
                        if (node.isSelected) add("selected")
                        if (!node.isEnabled) add("disabled")
                    }
                    if (tags.isNotEmpty() || label != null) {
                        val id = nextId++
                        val safeLabel = cleanLabel(label?.replace("\n", " ").orEmpty()).take(96)
                        val role = resolveRole(node.className?.toString(), node.isEditable, node.isCheckable)
                        elements[id] = UiElementInfo(
                            id = id,
                            label = safeLabel,
                            shortId = shortId,
                            editable = node.isEditable,
                            clickable = node.isClickable || node.isLongClickable,
                            centerX = px,
                            centerY = py,
                            left = pl,
                            top = pt,
                            right = pr,
                            bottom = pb,
                            checkable = node.isCheckable,
                            checked = node.isChecked,
                            selected = node.isSelected,
                            role = role,
                        )
                        val tagStr = if (tags.isEmpty()) "text" else tags.joinToString(",")
                        val idPart = if (shortId.isNotEmpty()) " id:$shortId" else ""
                        val labelPart = if (safeLabel.isNotEmpty()) " \"$safeLabel\"" else ""
                        lines.add("#$id [$tagStr]$labelPart$idPart @($px, $py)")
                    }
                }
            }

            if (depth < MAX_DEPTH) {
                val count = runCatching { node.childCount }.getOrDefault(0)
                for (i in 0 until count) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    if (visited.add(child)) queue.addLast(Frame(child, depth + 1))
                }
            }
        }

        if (lines.isEmpty()) {
            return reuseCachedIfFresh(focusedApp, captureWidth, captureHeight)
                ?: UiSnapshot(header, emptyMap(), focusedApp.orEmpty())
        }

        val snapshot = UiSnapshot(
            text = header + "\nVisible UI elements:\n" + lines.joinToString("\n"),
            elements = elements,
            focusedApp = focusedApp.orEmpty(),
        )
        cachedApp = focusedApp
        cachedWidth = captureWidth
        cachedHeight = captureHeight
        cachedAtMs = SystemClock.uptimeMillis()
        cachedSnapshot = snapshot
        return snapshot
    }

    private val tokenScrubRegex = Regex(
        """(?i)(?:sk-[a-z0-9_-]{8,}|gh[pousr]_[a-z0-9]{10,}|xox[baprs]-[a-z0-9-]{8,}|AIza[0-9A-Za-z_-]{12,}|bearer\s+\S+|\b(?:password|passcode|secret|token|api[ _-]?key|verification code|otp)\b[:\s=]*\S*)""",
    )
    private val emailScrubRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val digitsRunRegex = Regex("""(?<!\d)(?:\d[\s-]?){6,}(?!\d)""")
    private val controlCharsRegex = Regex("""[\p{Cc}\p{Cf}]""")

    /** Strips secrets, tokens, emails, OTPs, and long digit runs before UI labels leave the device. */
    internal fun cleanLabel(raw: String): String {
        val stripped = controlCharsRegex.replace(raw, " ").trim()
        if (stripped.isEmpty()) return ""
        return if (
            tokenScrubRegex.containsMatchIn(stripped) ||
            emailScrubRegex.containsMatchIn(stripped) ||
            digitsRunRegex.containsMatchIn(stripped)
        ) {
            "[redacted]"
        } else {
            stripped.replace(Regex("\\s+"), " ")
        }
    }

    private fun resolveRole(className: String?, editable: Boolean, checkable: Boolean): String {
        if (editable) return "field"
        if (checkable) return "switch"
        val lower = className?.lowercase().orEmpty()
        return when {
            lower.contains("tab") -> "tab"
            lower.contains("switch") || lower.contains("toggle") -> "switch"
            lower.contains("checkbox") -> "checkbox"
            lower.contains("radio") -> "radio"
            lower.contains("menu") -> "menuitem"
            else -> "button"
        }
    }

    private fun reuseCachedIfFresh(
        focusedApp: String?,
        captureWidth: Int,
        captureHeight: Int,
    ): UiSnapshot? {
        val prev = cachedSnapshot ?: return null
        val age = SystemClock.uptimeMillis() - cachedAtMs
        if (age in 0L..STALE_GRACE_MS &&
            cachedApp == focusedApp &&
            cachedWidth == captureWidth &&
            cachedHeight == captureHeight
        ) {
            return prev
        }
        return null
    }

    internal fun isVisibleOnScreen(rect: Rect, screen: Rect): Boolean =
        isVisibleBounds(rect.left, rect.top, rect.right, rect.bottom, screen.left, screen.top, screen.right, screen.bottom)

    internal fun isVisibleBounds(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        screenLeft: Int,
        screenTop: Int,
        screenRight: Int,
        screenBottom: Int,
    ): Boolean {
        val width = (right - left).toLong()
        val height = (bottom - top).toLong()
        val totalArea = width * height
        if (width <= 0L || height <= 0L || totalArea <= 0L) return false
        val vl = maxOf(left, screenLeft)
        val vt = maxOf(top, screenTop)
        val vr = minOf(right, screenRight)
        val vb = minOf(bottom, screenBottom)
        val vw = maxOf(0, vr - vl).toLong()
        val vh = maxOf(0, vb - vt).toLong()
        return vw * vh * 100L >= totalArea
    }
}
