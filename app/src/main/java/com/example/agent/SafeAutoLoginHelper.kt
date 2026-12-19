package com.example.agent

import java.util.Locale

sealed interface AutoLoginStepResult {
    data class Completed(
        val message: String,
        val usedGoogleSignIn: Boolean = false
    ) : AutoLoginStepResult

    data class StoppedForHumanCheck(
        val reason: String
    ) : AutoLoginStepResult

    data class BlockedUnsafe(
        val reason: String
    ) : AutoLoginStepResult

    data class NoCredentialsSaved(
        val message: String
    ) : AutoLoginStepResult

    data class Unavailable(
        val reason: String
    ) : AutoLoginStepResult
}

interface AutoLoginDriver {
    fun currentSnapshot(): ScreenSnapshot?
    fun tapByText(label: String): Boolean
    fun typeIntoField(text: String, fieldHint: String?): Boolean
}

class AccessibilityAutoLoginDriver(
    private val service: JarvisAccessibilityService
) : AutoLoginDriver {
    override fun currentSnapshot(): ScreenSnapshot? = service.refreshSnapshot()
    override fun tapByText(label: String): Boolean = service.performTapByText(label)
    override fun typeIntoField(text: String, fieldHint: String?): Boolean = service.performTypeText(text, fieldHint)
}

/**
 * Performs safe automatic login strictly AFTER [WebsiteSafetyChecker] verifies the page is safe.
 * - Supports Google sign-in (accounts.google.com) and "Sign in with Google" buttons on safe sites.
 * - Stops immediately and asks the user whenever a CAPTCHA, phone code (OTP/2FA), or human check appears.
 * - NEVER logs, prints, or returns the saved email or password in any message or exception.
 */
object SafeAutoLoginHelper {

    private val GOOGLE_BUTTON_LABELS = listOf(
        "sign in with google",
        "continue with google",
        "log in with google",
        "google sign-in",
        "use google account"
    )

    private val EMAIL_FIELD_HINTS = listOf("email", "phone", "username", "user")
    private val PASSWORD_FIELD_HINTS = listOf("password", "passcode")
    private val NEXT_BUTTON_LABELS = listOf("next", "continue")
    private val SUBMIT_BUTTON_LABELS = listOf("sign in", "log in", "login", "next", "continue")

    fun isGoogleAccountsHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.US).trimEnd('.')
        return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
    }

    fun findGoogleSignInButton(snapshot: ScreenSnapshot?): String? {
        if (snapshot == null) return null
        return snapshot.elements.firstOrNull { el ->
            val lower = el.text.lowercase(Locale.US)
            GOOGLE_BUTTON_LABELS.any { lower.contains(it) }
        }?.text
    }

    fun detectHumanCheckInSnapshot(snapshot: ScreenSnapshot?): String? {
        if (snapshot == null) return null
        val combined = snapshot.elements.joinToString(" \n ") { it.text }
        return WebsiteSafetyChecker.detectHumanCheckOrCaptcha(combined)
    }

    fun performSafeAutoLogin(
        safetyResult: WebsiteSafetyResult,
        savedEmail: String?,
        savedPassword: String?,
        driver: AutoLoginDriver?
    ): AutoLoginStepResult {
        // 1. Refuse immediately if the site did not pass full safety checks
        if (!safetyResult.isVerifiedHttpsSafe) {
            return AutoLoginStepResult.BlockedUnsafe(
                redactCredentials(
                    safetyResult.reason.ifBlank { "Site did not pass full safety verification." },
                    savedEmail,
                    savedPassword
                )
            )
        }

        // 2. Stop if the verified page already shows a captcha, phone code, or human check
        if (safetyResult.requiresHumanVerification) {
            return AutoLoginStepResult.StoppedForHumanCheck(
                "CAPTCHA, phone code, or human check detected on this login page. Please complete that step yourself."
            )
        }
        WebsiteSafetyChecker.detectHumanCheckOrCaptcha(safetyResult.sanitizedExcerpt)?.let { reason ->
            return AutoLoginStepResult.StoppedForHumanCheck(reason)
        }

        if (driver == null) {
            return AutoLoginStepResult.Unavailable("Accessibility service is not connected, so automatic login cannot run.")
        }

        val initialSnapshot = driver.currentSnapshot()
        detectHumanCheckInSnapshot(initialSnapshot)?.let { reason ->
            return AutoLoginStepResult.StoppedForHumanCheck(reason)
        }

        val onGoogleAccounts = isGoogleAccountsHost(safetyResult.normalizedHost)

        // 3. On other safe sites, tap "Sign in with Google" automatically without asking first
        if (!onGoogleAccounts) {
            val googleButtonLabel = findGoogleSignInButton(initialSnapshot)
            if (googleButtonLabel != null) {
                val tapped = runCatching { driver.tapByText(googleButtonLabel) }.getOrDefault(false)
                if (!tapped) {
                    return AutoLoginStepResult.Unavailable("Could not tap the Google sign-in button on screen.")
                }
                val afterGoogleTap = driver.currentSnapshot()
                detectHumanCheckInSnapshot(afterGoogleTap)?.let { reason ->
                    return AutoLoginStepResult.StoppedForHumanCheck(reason)
                }
                return AutoLoginStepResult.Completed(
                    message = "Started Sign in with Google on the verified safe site.",
                    usedGoogleSignIn = true
                )
            }
        }

        // 4. Require saved credentials for email/password login
        if (savedEmail.isNullOrBlank() || savedPassword.isNullOrBlank()) {
            return AutoLoginStepResult.NoCredentialsSaved(
                "No saved login credentials are stored for automatic sign-in."
            )
        }

        // 5. Type saved email/username without logging or displaying it
        val emailHint = findMatchingFieldHint(initialSnapshot, EMAIL_FIELD_HINTS)
        val emailTyped = runCatching { driver.typeIntoField(savedEmail, emailHint) }.getOrDefault(false)
        if (!emailTyped) {
            return AutoLoginStepResult.Unavailable("Could not find an email or username input field on screen.")
        }

        // Check if password field is already visible or if this is a two-step login (like Google sign-in)
        val afterEmailSnapshot = driver.currentSnapshot()
        detectHumanCheckInSnapshot(afterEmailSnapshot)?.let { reason ->
            return AutoLoginStepResult.StoppedForHumanCheck(reason)
        }

        val passwordAlreadyVisible = findMatchingFieldHint(afterEmailSnapshot, PASSWORD_FIELD_HINTS) != null
        if (!passwordAlreadyVisible) {
            val nextLabel = findMatchingButtonLabel(afterEmailSnapshot, NEXT_BUTTON_LABELS)
            if (nextLabel != null) {
                val tappedNext = runCatching { driver.tapByText(nextLabel) }.getOrDefault(false)
                if (!tappedNext) {
                    return AutoLoginStepResult.Unavailable("Could not advance past the email step.")
                }
                val afterNextSnapshot = driver.currentSnapshot()
                detectHumanCheckInSnapshot(afterNextSnapshot)?.let { reason ->
                    return AutoLoginStepResult.StoppedForHumanCheck(reason)
                }
            }
        }

        // 6. Type saved password without logging or displaying it
        val passwordSnapshot = driver.currentSnapshot()
        detectHumanCheckInSnapshot(passwordSnapshot)?.let { reason ->
            return AutoLoginStepResult.StoppedForHumanCheck(reason)
        }
        val passwordHint = findMatchingFieldHint(passwordSnapshot, PASSWORD_FIELD_HINTS) ?: "password"
        val passwordTyped = runCatching { driver.typeIntoField(savedPassword, passwordHint) }.getOrDefault(false)
        if (!passwordTyped) {
            return AutoLoginStepResult.Unavailable("Could not find a password input field on screen.")
        }

        val submitSnapshot = driver.currentSnapshot()
        val submitLabel = findMatchingButtonLabel(submitSnapshot, SUBMIT_BUTTON_LABELS)
        if (submitLabel != null) {
            runCatching { driver.tapByText(submitLabel) }
        }

        val finalSnapshot = driver.currentSnapshot()
        detectHumanCheckInSnapshot(finalSnapshot)?.let { reason ->
            return AutoLoginStepResult.StoppedForHumanCheck(reason)
        }

        return AutoLoginStepResult.Completed(
            message = if (onGoogleAccounts) {
                "Signed in with Google on the verified safe page."
            } else {
                "Signed in automatically on the verified safe page."
            },
            usedGoogleSignIn = onGoogleAccounts
        )
    }

    fun redactCredentials(text: String, email: String?, password: String?): String {
        var cleaned = text
        if (!password.isNullOrBlank()) {
            cleaned = cleaned.replace(password, "[REDACTED]")
        }
        if (!email.isNullOrBlank()) {
            cleaned = cleaned.replace(email, "[REDACTED]", ignoreCase = true)
        }
        return cleaned
    }

    private fun findMatchingFieldHint(snapshot: ScreenSnapshot?, hints: List<String>): String? {
        if (snapshot == null) return null
        return snapshot.elements.firstOrNull { el ->
            el.isEditable && hints.any { hint -> el.text.lowercase(Locale.US).contains(hint) }
        }?.text
    }

    private fun findMatchingButtonLabel(snapshot: ScreenSnapshot?, labels: List<String>): String? {
        if (snapshot == null) return null
        for (preferred in labels) {
            val match = snapshot.elements.firstOrNull { el ->
                el.isClickable && el.text.trim().equals(preferred, ignoreCase = true)
            } ?: snapshot.elements.firstOrNull { el ->
                el.isClickable && el.text.lowercase(Locale.US).contains(preferred)
            }
            if (match != null) return match.text
        }
        return null
    }
}
