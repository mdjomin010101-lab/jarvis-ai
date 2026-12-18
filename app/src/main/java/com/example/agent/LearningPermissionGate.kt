package com.example.agent

enum class LearningPermissionStep {
    NONE,
    AWAITING_FIRST_YES,
    AWAITING_SECOND_YES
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
 * Enforces a strict two-step permission check before every browser code-learning session:
 * 1) "Do you want me to go learn code now?"
 * 2) "Are you sure? I will open the browser and start learning."
 * Saying "no" at either stage cancels without starting.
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

    fun handleReply(isYes: Boolean, isNo: Boolean): LearningGateDecision {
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
                val open = pendingOpenBrowser
                currentStep = LearningPermissionStep.NONE
                LearningGateDecision.ApprovedToStart(openBrowser = open)
            }
        }
    }

    fun reset() {
        currentStep = LearningPermissionStep.NONE
    }

    companion object {
        const val FIRST_PERMISSION_PROMPT = "Do you want me to go learn code now?"
        const val SECOND_PERMISSION_PROMPT = "Are you sure? I will open the browser and start learning."
        const val CANCELLED_MESSAGE = "Okay, browser code learning will not start."
    }
}
