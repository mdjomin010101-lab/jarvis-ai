package com.example.agent

enum class LearningPermissionStep {
    NONE,
    AWAITING_FIRST_YES,
    AWAITING_SECOND_YES,
    AWAITING_SCREEN_TAP
}

sealed interface LearningGateDecision {
    data class AskPrompt(
        val step: LearningPermissionStep,
        val promptText: String
    ) : LearningGateDecision

    data class ApprovedToStart(
        val openBrowser: Boolean
    ) : LearningGateDecision

    data class Cancelled(
        val message: String
    ) : LearningGateDecision

    data object NotHandled : LearningGateDecision
}

/**
 * Enforces a strict permission check before every Chrome/browser learning session:
 * 1) "I want to go to the browser to learn. Do you give permission?"
 * 2) Second confirmation: "Are you sure you want to go to the browser to learn? ..."
 * 3) Mandatory on-screen tap by the user before the browser can ever open
 * Saying "no" at any stage cancels without opening the browser.
 */
class LearningPermissionGate {
    var currentStep: LearningPermissionStep = LearningPermissionStep.NONE
        private set

    private var pendingOpenBrowser: Boolean = true

    fun isAwaitingPermission(): Boolean = currentStep != LearningPermissionStep.NONE

    fun requestSessionStart(openBrowser: Boolean = true): LearningGateDecision.AskPrompt {
        pendingOpenBrowser = openBrowser
        currentStep = LearningPermissionStep.AWAITING_FIRST_YES
        return LearningGateDecision.AskPrompt(
            step = currentStep,
            promptText = FIRST_PERMISSION_PROMPT
        )
    }

    fun handleReply(
        isYes: Boolean,
        isNo: Boolean,
        fromScreenTap: Boolean = false
    ): LearningGateDecision {
        if (currentStep == LearningPermissionStep.NONE) {
            return LearningGateDecision.NotHandled
        }
        if (isNo) {
            currentStep = LearningPermissionStep.NONE
            return LearningGateDecision.Cancelled(CANCELLED_MESSAGE)
        }
        if (!isYes) {
            return LearningGateDecision.NotHandled
        }

        return when (currentStep) {
            LearningPermissionStep.NONE -> LearningGateDecision.NotHandled
            LearningPermissionStep.AWAITING_FIRST_YES -> {
                currentStep = LearningPermissionStep.AWAITING_SECOND_YES
                LearningGateDecision.AskPrompt(
                    step = currentStep,
                    promptText = SECOND_PERMISSION_PROMPT
                )
            }
            LearningPermissionStep.AWAITING_SECOND_YES -> {
                currentStep = LearningPermissionStep.AWAITING_SCREEN_TAP
                LearningGateDecision.AskPrompt(
                    step = currentStep,
                    promptText = TAP_SCREEN_PROMPT
                )
            }
            LearningPermissionStep.AWAITING_SCREEN_TAP -> {
                if (!fromScreenTap) {
                    // Never open browser from voice or text alone without a physical screen tap
                    LearningGateDecision.AskPrompt(
                        step = currentStep,
                        promptText = TAP_SCREEN_PROMPT
                    )
                } else {
                    val open = pendingOpenBrowser
                    currentStep = LearningPermissionStep.NONE
                    LearningGateDecision.ApprovedToStart(openBrowser = open)
                }
            }
        }
    }

    fun reset() {
        currentStep = LearningPermissionStep.NONE
    }

    companion object {
        const val FIRST_PERMISSION_PROMPT = "I want to go to the browser to learn. Do you give permission?"
        const val SECOND_PERMISSION_PROMPT = "Are you sure you want to go to the browser to learn? Confirm once more, then tap the screen to open Chrome."
        const val TAP_SCREEN_PROMPT = "Confirmed. Now tap the 'Tap to Open Browser' button on your screen to go to Chrome."
        const val CANCELLED_MESSAGE = "Okay, I will not open the browser."
    }
}
