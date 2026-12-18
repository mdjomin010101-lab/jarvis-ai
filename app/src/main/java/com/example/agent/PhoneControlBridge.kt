package com.example.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder

data class PhoneActionResult(
    val success: Boolean,
    val message: String,
    val openedUrl: String = ""
)

class PhoneControlBridge(
    private val context: Context,
    private val websiteSafetyChecker: WebsiteSafetyChecker? = null
) {
    private val appContext = context.applicationContext

    fun isAccessibilityEnabled(): Boolean = JarvisAccessibilityService.instance != null

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
    }

    /**
     * Mandatory checked browser open: ALWAYS checks EVERY website (even famous/trusted ones,
     * and even if the user requested skipping the check) before opening.
     * Speaks out loud whether each checked site is safe or unsafe, and switches to another
     * site if unsafe. Never downloads or installs files.
     */
    suspend fun openBrowserChecked(
        urlOrQuery: String,
        learningPurpose: String = "learning or browsing",
        onVoiceNotice: ((String) -> Unit)? = null
    ): PhoneActionResult {
        val checker = websiteSafetyChecker
            ?: return PhoneActionResult(false, "Website safety checker is required before opening external websites.")

        val primaryUrl = checker.normalizeInputToCandidateUrl(urlOrQuery)
        val candidates = buildAlternateCandidates(primaryUrl, urlOrQuery)

        val failures = mutableListOf<String>()
        for (candidateUrl in candidates) {
            val safety = checker.checkWebsiteBeforeOpening(candidateUrl, learningPurpose)
            if (safety.isVerifiedHttpsSafe) {
                onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                return launchVerifiedHttpsUrl(safety)
            } else {
                onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                failures.add("${safety.checkedUrl}: ${safety.reason}")
            }
        }

        val summary = failures.firstOrNull() ?: "No safe website found."
        return PhoneActionResult(
            success = false,
            message = "নিরাপত্তা যাচাইয়ে সাইটটি নিরাপদ পাওয়া যায়নি, তাই ওপেন করা হয়নি ($summary)"
        )
    }

    suspend fun openYouTubeChecked(
        searchQuery: String = "",
        onVoiceNotice: ((String) -> Unit)? = null
    ): PhoneActionResult {
        val cleanQuery = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(searchQuery)
        val targetUrl = if (cleanQuery.isBlank()) {
            "https://www.youtube.com"
        } else {
            "https://www.youtube.com/results?search_query=${URLEncoder.encode(cleanQuery, "UTF-8")}"
        }

        val checker = websiteSafetyChecker
            ?: return PhoneActionResult(false, "Website safety checker is required before opening external websites.")

        val primarySafety = checker.checkWebsiteBeforeOpening(targetUrl, "YouTube")
        if (primarySafety.isVerifiedHttpsSafe) {
            onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
            JarvisAccessibilityService.markAgentAction(2000L)
            val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse(primarySafety.checkedUrl)).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launchedApp = runCatching { appContext.startActivity(appIntent) }.isSuccess
            if (launchedApp) {
                return PhoneActionResult(true, "সাইটটি নিরাপদ—ইউটিউব খোলা হয়েছে।", openedUrl = primarySafety.checkedUrl)
            }
            return launchVerifiedHttpsUrl(primarySafety)
        }

        onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
        // Pick another site and check it too
        val altSearch = if (cleanQuery.isBlank()) {
            "https://duckduckgo.com"
        } else {
            "https://duckduckgo.com/?q=${URLEncoder.encode(cleanQuery, "UTF-8")}"
        }
        val altSafety = checker.checkWebsiteBeforeOpening(altSearch, "search alternative")
        if (altSafety.isVerifiedHttpsSafe) {
            onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
            return launchVerifiedHttpsUrl(altSafety)
        }

        onVoiceNotice?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
        return PhoneActionResult(false, "নিরাপত্তা যাচাইয়ে সাইটটি নিরাপদ না হওয়ায় খোলা হয়নি: ${primarySafety.reason}")
    }

    /**
     * Opens ONLY a URL that already holds a valid [WebsiteSafetyResult] proof token.
     */
    fun openVerifiedSafeUrl(safetyResult: WebsiteSafetyResult): PhoneActionResult {
        if (!safetyResult.isVerifiedHttpsSafe) {
            return PhoneActionResult(false, "Blocked unverified or unsafe URL: ${safetyResult.reason}")
        }
        return launchVerifiedHttpsUrl(safetyResult)
    }

    /**
     * Legacy synchronous signature — blocks unverified external websites when a safety checker
     * is present so no external site can ever bypass pre-open security verification.
     */
    fun openBrowser(urlOrQuery: String): PhoneActionResult {
        if (websiteSafetyChecker != null) {
            return PhoneActionResult(
                false,
                "Mandatory security check required before opening any website. Use openBrowserChecked()."
            )
        }
        JarvisAccessibilityService.markAgentAction(2000L)
        val trimmed = urlOrQuery.trim()
        val url = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> {
                return PhoneActionResult(false, "নিরাপত্তার জন্য শুধুমাত্র HTTPS ওয়েবসাইট অনুমোদিত।")
            }
            trimmed.isBlank() -> "https://www.google.com"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(trimmed, "UTF-8")}"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            PhoneActionResult(true, "ব্রাউজার খোলা হয়েছে: $url", openedUrl = url)
        }.getOrElse { err ->
            PhoneActionResult(false, "ব্রাউজার খোলা যায়নি: ${err.localizedMessage ?: "অজানা ত্রুটি"}")
        }
    }

    suspend fun openAlternateSearchUrlChecked(
        query: String,
        onVoiceNotice: ((String) -> Unit)? = null
    ): PhoneActionResult {
        val clean = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(query)
        val url = if (clean.isBlank()) {
            "https://duckduckgo.com"
        } else {
            "https://duckduckgo.com/?q=${URLEncoder.encode(clean, "UTF-8")}"
        }
        return openBrowserChecked(url, learningPurpose = "search", onVoiceNotice = onVoiceNotice)
    }

    private fun launchVerifiedHttpsUrl(safety: WebsiteSafetyResult): PhoneActionResult {
        if (!safety.isVerifiedHttpsSafe) {
            return PhoneActionResult(false, "Blocked unsafe website: ${safety.reason}")
        }
        JarvisAccessibilityService.markAgentAction(2000L)
        val uri = Uri.parse(safety.checkedUrl)
        val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.android.chrome")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launchedChrome = runCatching { appContext.startActivity(chromeIntent) }.isSuccess
        if (launchedChrome) {
            return PhoneActionResult(true, "নিরাপদ সাইট Chrome-এ খোলা হয়েছে: ${safety.checkedUrl}", openedUrl = safety.checkedUrl)
        }
        val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(fallbackIntent)
            PhoneActionResult(true, "নিরাপদ সাইট খোলা হয়েছে: ${safety.checkedUrl}", openedUrl = safety.checkedUrl)
        }.getOrElse { err ->
            PhoneActionResult(false, "ব্রাউজার খোলা যায়নি: ${err.localizedMessage ?: "অজানা ত্রুটি"}")
        }
    }

    private fun buildAlternateCandidates(primaryUrl: String, rawQuery: String): List<String> {
        val cleaned = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(rawQuery)
        val parsed = cleaned.toHttpUrlOrNull() ?: primaryUrl.toHttpUrlOrNull()
        val searchTopic = if (parsed != null) {
            parsed.queryParameter("q")?.takeIf { it.isNotBlank() }
                ?: parsed.queryParameter("query")?.takeIf { it.isNotBlank() }
                ?: parsed.pathSegments
                    .filter { it.isNotBlank() && !it.equals("search", ignoreCase = true) }
                    .joinToString(" ")
                    .ifBlank { "programming documentation" }
        } else {
            cleaned.ifBlank { "programming documentation" }
        }
        val candidates = mutableListOf(primaryUrl)
        val encoded = URLEncoder.encode(searchTopic, "UTF-8")
        candidates.add("https://duckduckgo.com/?q=$encoded")
        candidates.add("https://developer.mozilla.org/en-US/search?q=$encoded")
        candidates.add("https://en.wikipedia.org/wiki/Special:Search?search=$encoded")
        return candidates.distinct()
    }

    fun readScreen(): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(
                false,
                "স্ক্রিন পড়ার জন্য ফোনের Settings > Accessibility থেকে \"JARVIS AI Phone Control\" চালু করুন।"
            )
        val snapshot = service.refreshSnapshot()
            ?: return PhoneActionResult(false, "এই মুহূর্তে স্ক্রিনের তথ্য পাওয়া যাচ্ছে না।")
        return PhoneActionResult(true, snapshot.toReadableSummary())
    }

    fun tapElement(targetText: String): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(
                false,
                "ট্যাপ করার জন্য Accessibility অনুমতি (JARVIS AI Phone Control) চালু করুন।"
            )
        val ok = service.performTapByText(targetText)
        return if (ok) {
            PhoneActionResult(true, "\"$targetText\"-এ ট্যাপ করা হয়েছে।")
        } else {
            PhoneActionResult(false, "স্ক্রিনে \"$targetText\" খুঁজে পাওয়া যায়নি।")
        }
    }

    fun typeText(text: String, fieldHint: String? = null): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(
                false,
                "টাইপ করার জন্য Accessibility অনুমতি (JARVIS AI Phone Control) চালু করুন।"
            )
        val ok = service.performTypeText(text, fieldHint)
        return if (ok) {
            PhoneActionResult(true, "\"$text\" টাইপ করা হয়েছে।")
        } else {
            PhoneActionResult(false, "স্ক্রিনে কোনো লেখার ঘর (input field) পাওয়া যায়নি।")
        }
    }

    fun navigateBack(): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(false, "Accessibility অনুমতি চালু নেই।")
        return if (service.pressBackButton()) {
            PhoneActionResult(true, "পেছনে ফেরা হয়েছে।")
        } else {
            PhoneActionResult(false, "Back করা যায়নি।")
        }
    }

    fun navigateHome(): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(false, "Accessibility অনুমতি চালু নেই।")
        return if (service.pressHomeButton()) {
            PhoneActionResult(true, "হোম স্ক্রিনে যাওয়া হয়েছে।")
        } else {
            PhoneActionResult(false, "হোম স্ক্রিনে যাওয়া যায়নি।")
        }
    }

    fun captureScreenDigest(): String = JarvisAccessibilityService.instance?.captureScreenDigest().orEmpty()

    fun readScreenSummaryOrEmpty(): String =
        JarvisAccessibilityService.instance?.refreshSnapshot()?.toReadableSummary(12).orEmpty()

    fun scrollScreenDown(): PhoneActionResult {
        val service = JarvisAccessibilityService.instance
            ?: return PhoneActionResult(false, "Accessibility অনুমতি চালু নেই।")
        return if (service.performScrollForward()) {
            PhoneActionResult(true, "স্ক্রিন নিচে স্ক্রল করা হয়েছে।")
        } else {
            PhoneActionResult(false, "স্ক্রল করা যায়নি।")
        }
    }

    fun findAlternativeTarget(targetText: String, requireEditable: Boolean = false): String? =
        JarvisAccessibilityService.instance?.findFuzzyMatchingLabel(targetText, requireEditable)
}
