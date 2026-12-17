package com.example.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import java.net.URLEncoder

data class PhoneActionResult(
    val success: Boolean,
    val message: String
)

class PhoneControlBridge(private val context: Context) {
    private val appContext = context.applicationContext

    fun isAccessibilityEnabled(): Boolean = JarvisAccessibilityService.instance != null

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
    }

    fun openBrowser(urlOrQuery: String): PhoneActionResult {
        JarvisAccessibilityService.markAgentAction(2000L)
        val trimmed = urlOrQuery.trim()
        val url = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.isBlank() -> "https://www.google.com"
            else -> "https://www.google.com/search?q=${URLEncoder.encode(trimmed, "UTF-8")}"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            PhoneActionResult(true, "ব্রাউজার খোলা হয়েছে: $url")
        }.getOrElse { err ->
            PhoneActionResult(false, "ব্রাউজার খোলা যায়নি: ${err.localizedMessage ?: "অজানা ত্রুটি"}")
        }
    }

    fun openYouTube(searchQuery: String = ""): PhoneActionResult {
        JarvisAccessibilityService.markAgentAction(2000L)
        val targetUrl = if (searchQuery.isBlank()) {
            "https://www.youtube.com"
        } else {
            "https://www.youtube.com/results?search_query=${URLEncoder.encode(searchQuery.trim(), "UTF-8")}"
        }

        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            setPackage("com.google.android.youtube")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val launchedApp = runCatching { appContext.startActivity(appIntent) }.isSuccess
        if (launchedApp) {
            return PhoneActionResult(true, "ইউটিউব খোলা হয়েছে।")
        }

        // Fallback to browser YouTube
        return openBrowser(targetUrl)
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
}
