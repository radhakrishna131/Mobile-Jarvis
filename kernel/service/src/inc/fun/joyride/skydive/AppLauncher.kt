package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.net.URI

/** Resolves installed apps and validates safe http/https/mailto links for 1-step direct opening. */
internal object AppLauncher {
    sealed class OpenTarget {
        data class Url(val uri: String) : OpenTarget()
        data class App(val name: String) : OpenTarget()
        data class Rejected(val reason: String) : OpenTarget()
    }

    private val schemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val domainRegex = Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+([a-z]{2,24})(?::\\d{1,5})?(?:[/?#].*)?$", RegexOption.IGNORE_CASE)
    private val commonTlds = setOf(
        "com", "org", "net", "edu", "gov", "io", "ai", "app", "dev", "co", "me", "in", "uk", "us",
        "de", "fr", "jp", "ca", "au", "tv", "fm", "ly", "gg", "sh", "xyz", "info", "biz", "tech", "news",
    )
    private val fileOrPkgPrefix = listOf("com.", "org.", "net.", "io.", "in.")
    private val fileSuffixes = listOf(".apk", ".txt", ".md", ".pdf", ".csv", ".json", ".jpg", ".png")

    private val shortAliases = mapOf(
        "insta" to "instagram",
        "ig" to "instagram",
        "yt" to "youtube",
        "wa" to "whatsapp",
        "fb" to "facebook",
        "tg" to "telegram",
        "gpay" to "google pay",
        "paytm" to "paytm",
        "phonepe" to "phonepe",
        "playstore" to "play store",
        "google play" to "play store",
        "calc" to "calculator",
        "cam" to "camera",
        "gallery" to "photos",
        "msg" to "messages",
        "sms" to "messages",
        "clock" to "clock",
        "alarm" to "clock",
        "maps" to "maps",
        "google maps" to "maps",
        "chrome" to "chrome",
        "browser" to "chrome",
        "setting" to "settings",
    )

    fun parseOpenTarget(raw: String): OpenTarget {
        val name = raw.trim().trim('"', '\'')
        if (name.isEmpty()) return OpenTarget.Rejected("Empty target")

        if (schemeRegex.containsMatchIn(name)) {
            val scheme = name.substringBefore(':').lowercase()
            if (scheme !in setOf("http", "https", "mailto")) {
                return OpenTarget.Rejected("Blocked unsafe URL scheme: $scheme")
            }
            return validateUrl(name)
        }

        val hostOnly = name.substringBefore('/').substringBefore('?').substringBefore('#')
        val looksLikePackage = fileOrPkgPrefix.any { hostOnly.lowercase().startsWith(it) } &&
            hostOnly.count { it == '.' } >= 2
        val looksLikeFile = fileSuffixes.any { hostOnly.lowercase().endsWith(it) }
        val domainMatch = domainRegex.matchEntire(name)
        if (!looksLikePackage && !looksLikeFile && domainMatch != null) {
            val tld = domainMatch.groupValues[1].lowercase()
            if (tld in commonTlds) {
                return validateUrl("https://$name")
            }
        }
        return OpenTarget.App(name)
    }

    private fun validateUrl(raw: String): OpenTarget {
        if (raw.length > 2048 || raw.any { it.isWhitespace() || it.isISOControl() }) {
            return OpenTarget.Rejected("Invalid URL characters")
        }
        return runCatching {
            val parsed = URI(raw)
            val scheme = parsed.scheme?.lowercase().orEmpty()
            if (scheme == "mailto") {
                val path = parsed.rawSchemeSpecificPart.substringBefore('?')
                if (raw.substring(7).startsWith("//") || !Regex("^[^@/:,;?&%]+@[\\w.-]+$").matches(path)) {
                    return OpenTarget.Rejected("Invalid mailto address")
                }
                val query = parsed.rawQuery.orEmpty()
                if (query.isNotEmpty() && query.split('&').any {
                        val key = it.substringBefore('=').lowercase()
                        '=' !in it || (key != "subject" && key != "body")
                    }
                ) {
                    return OpenTarget.Rejected("Unsupported mailto parameter")
                }
                OpenTarget.Url(raw)
            } else {
                val host = parsed.host
                if (host.isNullOrBlank() || "@" in (parsed.authority.orEmpty())) {
                    OpenTarget.Rejected("Invalid URL host")
                } else {
                    OpenTarget.Url(raw)
                }
            }
        }.getOrElse { OpenTarget.Rejected("Malformed URL") }
    }

    fun openUrl(context: Context, url: String): Boolean {
        val launcherCtx = SkydiveWindows.instance ?: context
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launcherCtx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openApp(context: Context, appQuery: String): String? {
        val pm = context.packageManager
        val matched = resolveLaunchIntent(pm, appQuery) ?: return null
        // Prefer AccessibilityService context so Android 10–15 BAL rules never block the launch.
        val launcherCtx = SkydiveWindows.instance ?: context
        return runCatching {
            launcherCtx.startActivity(matched.second)
            matched.first
        }.getOrElse {
            runCatching {
                context.startActivity(matched.second)
                matched.first
            }.getOrNull()
        }
    }

    internal fun normalizeAppQuery(raw: String): String {
        val lower = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        return shortAliases[lower] ?: lower
    }

    private fun compact(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097F\\u0C00-\\u0C7F]+"), "")

    fun resolveLaunchIntent(pm: PackageManager, query: String): Pair<String, Intent>? {
        val needle = normalizeAppQuery(query)
        val needleCompact = compact(needle)
        if (needle.isEmpty() || needleCompact.isEmpty()) return null

        val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)

        data class Candidate(val score: Int, val label: String, val pkg: String)
        var best: Candidate? = null

        for (info in activities) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(pm).toString().trim()
            val labelLower = label.lowercase()
            val labelCompact = compact(label)
            val pkgLower = pkg.lowercase()
            val pkgLast = pkgLower.substringAfterLast('.')
            val pkgLastCompact = compact(pkgLast)

            val score = when {
                labelLower == needle || pkgLower == needle || labelCompact == needleCompact -> 100
                pkgLast == needle || pkgLastCompact == needleCompact -> 95
                labelLower.startsWith(needle) || labelCompact.startsWith(needleCompact) -> 85
                needleCompact.length >= 3 && labelCompact.contains(needleCompact) -> 70
                needleCompact.length >= 4 && pkgLower.contains(needleCompact) -> 60
                needleCompact.length >= 3 && labelCompact.length >= 4 && needleCompact.contains(labelCompact) -> 50
                else -> 0
            }
            if (score > (best?.score ?: 0)) {
                best = Candidate(score, label.ifEmpty { pkg }, pkg)
            }
        }

        val winner = best ?: return null
        val launch = pm.getLaunchIntentForPackage(winner.pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return null
        return winner.label to launch
    }
}
