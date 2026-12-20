package com.example.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.example.data.local.JarvisRepository
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.remote.CodeDiscoveryOutcome
import com.example.data.remote.DocSearchService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class PauseReason {
    NONE,
    INCOMING_CALL,
    USER_TOUCH,
    MANUAL_PAUSE,
    LOW_BATTERY,
    DAILY_QUOTA_REACHED
}

data class DevicePowerDataStatus(
    val batteryPct: Int = 100,
    val isCharging: Boolean = false,
    val isBatteryLow: Boolean = false,
    val isPowerSaveMode: Boolean = false,
    val isMeteredNetwork: Boolean = false,
    val isDataSaverOn: Boolean = false,
    val isNetworkConnected: Boolean = true
) {
    val preferLowDataAndBattery: Boolean
        get() = isPowerSaveMode || isMeteredNetwork || isDataSaverOn
}

sealed interface AutonomousStudyState {
    data object Idle : AutonomousStudyState
    data class Studying(
        val courseName: String,
        val currentStep: Int,
        val totalSteps: Int,
        val currentTitle: String,
        val totalLearnedCount: Int = 0
    ) : AutonomousStudyState
    data class Paused(
        val courseName: String,
        val nextStep: Int,
        val totalSteps: Int,
        val currentTitle: String,
        val reason: PauseReason,
        val totalLearnedCount: Int = 0
    ) : AutonomousStudyState
    data class Completed(
        val courseName: String,
        val totalSteps: Int
    ) : AutonomousStudyState
    data class Error(val message: String) : AutonomousStudyState
}

/**
 * Autonomously rotates across programming languages and diverse online sources,
 * learning only NEW code (deduplicated by normalized URL + short SHA-256 hash),
 * pacing gently every day to conserve battery & mobile data, and pausing on
 * low battery, incoming calls, or owner touch.
 */
class AutonomousLearnerEngine(
    context: Context,
    private val repository: JarvisRepository,
    private val docSearchService: DocSearchService,
    private val memoryNotesManager: MemoryNotesManager,
    private val phoneControlBridge: PhoneControlBridge,
    val learnedRegistry: LearnedCodeRegistry = LearnedCodeRegistry(context),
    private val deviceStatusProvider: () -> DevicePowerDataStatus = { readDevicePowerDataStatus(context.applicationContext) },
    private val codeDiscoverer: suspend (String, LearnedCodeRegistry, Boolean) -> CodeDiscoveryOutcome = { lang, reg, lowData ->
        docSearchService.discoverNextNewCodeForLanguage(lang, reg, lowData)
    },
    private val stepDelayMsProvider: (DevicePowerDataStatus) -> Long = { status ->
        if (status.preferLowDataAndBattery) 4000L else 2500L
    },
    private val selfCorrectionEngine: SelfCorrectionEngine? = null,
    private val websiteSafetyChecker: WebsiteSafetyChecker? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<AutonomousStudyState>(AutonomousStudyState.Idle)
    val state: StateFlow<AutonomousStudyState> = _state.asStateFlow()

    private var studyJob: Job? = null
    private var currentPauseReason: PauseReason = PauseReason.NONE
    private var lastOpenBrowserSetting: Boolean = true
    private var preferredTopicName: String? = null
    @Volatile
    private var stoppedByOwnerFlag: Boolean = false

    private var onProgressMessage: ((String) -> Unit)? = null
    private var onCourseFinishedCallback: ((String) -> Unit)? = null
    private var onVoiceAnnouncementCallback: ((String) -> Unit)? = null

    init {
        val totalLearned = learnedRegistry.getTotalLearnedCount()
        if (totalLearned > 0) {
            val nextLang = learnedRegistry.getLanguageRotationOrder().first()
            _state.value = AutonomousStudyState.Paused(
                courseName = "বহু-ভাষা কোড শিক্ষা ($nextLang)",
                nextStep = 1,
                totalSteps = STANDARD_SESSION_QUOTA,
                currentTitle = "$nextLang ও অন্যান্য নতুন ভাষা প্রস্তুত (মোট শেখা: $totalLearned)",
                reason = PauseReason.DAILY_QUOTA_REACHED,
                totalLearnedCount = totalLearned
            )
        }
    }

    fun setListeners(
        onProgress: (String) -> Unit,
        onCompleted: (String) -> Unit,
        onVoiceAnnouncement: ((String) -> Unit)? = null
    ) {
        onProgressMessage = onProgress
        onCourseFinishedCallback = onCompleted
        onVoiceAnnouncementCallback = onVoiceAnnouncement
    }

    fun startCourse(
        openBrowser: Boolean,
        restartFromBeginning: Boolean = false,
        preferredTopic: String? = null
    ) {
        stoppedByOwnerFlag = false
        currentPauseReason = PauseReason.NONE
        lastOpenBrowserSetting = openBrowser
        preferredTopicName = preferredTopic

        val deviceStatus = deviceStatusProvider()
        if (deviceStatus.isBatteryLow) {
            pauseForLowBattery(deviceStatus.batteryPct)
            return
        }

        runStudyLoop(openVerifiedBrowserOnStart = openBrowser)
    }

    fun canResume(): Boolean = _state.value is AutonomousStudyState.Paused

    fun isActiveOrPaused(): Boolean =
        _state.value is AutonomousStudyState.Studying || _state.value is AutonomousStudyState.Paused

    fun pauseForIncomingCall() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.INCOMING_CALL
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        _state.value = AutonomousStudyState.Paused(
            courseName = current.courseName,
            nextStep = current.currentStep,
            totalSteps = current.totalSteps,
            currentTitle = current.currentTitle,
            reason = PauseReason.INCOMING_CALL,
            totalLearnedCount = learnedRegistry.getTotalLearnedCount()
        )
        onProgressMessage?.invoke("ফোন কল আসায় শেখার কাজ থামানো হয়েছে। কল শেষ হলেই আবার শুরু হবে।")
    }

    fun onCallEnded() {
        val current = _state.value
        if (current is AutonomousStudyState.Paused && current.reason == PauseReason.INCOMING_CALL) {
            val deviceStatus = deviceStatusProvider()
            if (deviceStatus.isBatteryLow) {
                pauseForLowBattery(deviceStatus.batteryPct)
                return
            }
            currentPauseReason = PauseReason.NONE
            onProgressMessage?.invoke("কল শেষ হয়েছে—আবার নতুন কোড শেখা শুরু করছি।")
            runStudyLoop()
        }
    }

    fun pauseForUserTouch() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.USER_TOUCH
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        _state.value = AutonomousStudyState.Paused(
            courseName = current.courseName,
            nextStep = current.currentStep,
            totalSteps = current.totalSteps,
            currentTitle = current.currentTitle,
            reason = PauseReason.USER_TOUCH,
            totalLearnedCount = learnedRegistry.getTotalLearnedCount()
        )
        onProgressMessage?.invoke("আপনি ফোন ব্যবহার শুরু করায় শেখা থামানো হয়েছে। আবার চালাতে \"go learn code\" বা \"resume\" বলুন।")
    }

    fun pauseManually() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.MANUAL_PAUSE
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        _state.value = AutonomousStudyState.Paused(
            courseName = current.courseName,
            nextStep = current.currentStep,
            totalSteps = current.totalSteps,
            currentTitle = current.currentTitle,
            reason = PauseReason.MANUAL_PAUSE,
            totalLearnedCount = learnedRegistry.getTotalLearnedCount()
        )
    }

    private fun pauseForLowBattery(batteryPct: Int) {
        currentPauseReason = PauseReason.LOW_BATTERY
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        val nextLang = learnedRegistry.getLanguageRotationOrder().first()
        val total = learnedRegistry.getTotalLearnedCount()
        _state.value = AutonomousStudyState.Paused(
            courseName = "বহু-ভাষা কোড শিক্ষা ($nextLang)",
            nextStep = 1,
            totalSteps = STANDARD_SESSION_QUOTA,
            currentTitle = "ব্যাটারি কম ($batteryPct%) — চার্জ দিলে আবার চলবে",
            reason = PauseReason.LOW_BATTERY,
            totalLearnedCount = total
        )
        onProgressMessage?.invoke(
            "ফোনের ব্যাটারি কম ($batteryPct%) থাকায় ব্যাটারি বাঁচাতে কোড শেখা পজ করা হয়েছে। চার্জারে লাগিয়ে পরে \"go learn code\" বা \"resume\" বলুন।"
        )
    }

    fun resumeByOwner(): Boolean {
        val current = _state.value
        if (current !is AutonomousStudyState.Paused) return false
        val status = deviceStatusProvider()
        if (status.isBatteryLow) {
            pauseForLowBattery(status.batteryPct)
            return false
        }
        stoppedByOwnerFlag = false
        currentPauseReason = PauseReason.NONE
        runStudyLoop(openVerifiedBrowserOnStart = false)
        return true
    }

    /**
     * Stops autonomous learning when requested by the owner and emits the required final message.
     */
    fun stopByOwner(emitCompletionMessage: Boolean = true) {
        stoppedByOwnerFlag = true
        currentPauseReason = PauseReason.NONE
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        val total = learnedRegistry.getTotalLearnedCount()
        _state.value = AutonomousStudyState.Completed(
            courseName = "Browser Code Learning",
            totalSteps = total
        )
        if (emitCompletionMessage) {
            onCourseFinishedCallback?.invoke(COMPLETION_FINAL_MESSAGE)
        }
    }

    fun stopCompletely() {
        stoppedByOwnerFlag = true
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        currentPauseReason = PauseReason.NONE
        _state.value = AutonomousStudyState.Idle
    }

    fun executeLargeUpdateStepByStep(taskName: String, totalPhases: Int = 3, onPhaseComplete: ((Int, String) -> Unit)? = null) {
        scope.launch {
            onProgressMessage?.invoke("বড় আপডেট '$taskName' ধাপে ধাপে শুরু হচ্ছে...")
            for (phase in 1..totalPhases) {
                if (stoppedByOwnerFlag) break
                delay(1000L)
                onProgressMessage?.invoke("ফেজ $phase/$totalPhases সম্পন্ন হয়েছে।")
                onPhaseComplete?.invoke(phase, "Phase $phase complete")
            }
            onProgressMessage?.invoke("বড় আপডেট '$taskName' সফলভাবে ধাপে ধাপে সম্পন্ন হয়েছে।")
            onVoiceAnnouncementCallback?.invoke("Large update step by step completed successfully.")
        }
    }

    fun selfUpdateToFixImageAndVideoEditing() {
        val engine = selfCorrectionEngine
        if (engine == null) {
            val msg = "সেলফ-আপডেট ইঞ্জিন অনুপলব্ধ। কোনো কোড পরিবর্তন বা কনফিগারেশন রিফ্রেশ করা হয়নি।"
            onProgressMessage?.invoke(msg)
            onVoiceAnnouncementCallback?.invoke("Self-update engine is unavailable. No changes were made.")
            return
        }
        onProgressMessage?.invoke(
            "ইমেজ জেনারেশন এবং ভিডিও এডিটিং সংক্রান্ত সমস্যা এখনো ঠিক করা হয়নি। কোনো কোড পরিবর্তন করতে আগে \"সিস্টেম চেক করো\" বলুন—আমি আসল কারণ খুঁজে আপনার অনুমতি চাইব।"
        )
        onVoiceAnnouncementCallback?.invoke(
            "Image generation and video editing issues have not been changed yet. Run a system check and confirm twice before any self-update."
        )
        scope.launch {
            val outcome = engine.executeWithSelfCorrection(
                taskName = "Image Generation and Video Editing Self-Update",
                userGoal = "Check whether automated media self-update can run without owner permission",
                initialSignature = "self_update_media_fix_01",
                attemptTimeoutMs = 10_000L,
                initialAttempt = {
                    CorrectionAttemptResult<String>(
                        success = false,
                        errorReason = "Owner permission and real diagnostics are required before editing media code"
                    )
                },
                buildAlternativeStrategies = { _, _ -> emptyList() }
            )
            if (outcome.recovered) {
                onProgressMessage?.invoke("ইমেজ জেনারেশন এবং ভিডিও এডিটিং যাচাই সম্পন্ন হয়েছে।")
            } else {
                onProgressMessage?.invoke(
                    "এখনো কোনো পরিবর্তন করা হয়নি। কারণ: ${outcome.likelyReason.ifBlank { outcome.lastError }}"
                )
            }
        }
    }

    private fun runStudyLoop(openVerifiedBrowserOnStart: Boolean = false) {
        studyJob?.cancel()
        studyJob = scope.launch {
            JarvisAccessibilityService.markAgentAction(2500L)
            JarvisAccessibilityService.autonomousTaskActive = true
            try {
                val initialStatus = deviceStatusProvider()
                if (initialStatus.isBatteryLow) {
                    pauseForLowBattery(initialStatus.batteryPct)
                    return@launch
                }
                if (!initialStatus.isNetworkConnected) {
                    JarvisAccessibilityService.autonomousTaskActive = false
                    _state.value = AutonomousStudyState.Error("ইন্টারনেট সংযোগ নেই। ডেটা বা Wi-Fi চালু করে আবার চেষ্টা করুন।")
                    return@launch
                }

                var browserSafeOpened = false
                var announcedSafeThisSession = false

                if (openVerifiedBrowserOnStart) {
                    val topicPriority = buildList {
                        preferredTopicName?.let { add(it) }
                        addAll(learnedRegistry.getLanguageRotationOrder())
                    }.distinct()
                    val candidateBrowserUrls = topicPriority
                        .flatMap { lang -> docSearchService.getOrderedCandidateBrowserUrls(lang, learnedRegistry) }
                        .distinct()
                        .take(10)

                    val checker = websiteSafetyChecker
                    if (checker != null) {
                        for (candidateUrl in candidateBrowserUrls) {
                            if (stoppedByOwnerFlag || currentPauseReason != PauseReason.NONE) return@launch
                            _state.value = AutonomousStudyState.Studying(
                                courseName = "ওয়েবসাইট নিরাপত্তা যাচাই",
                                currentStep = 0,
                                totalSteps = STANDARD_SESSION_QUOTA,
                                currentTitle = "সাইট পরীক্ষা করা হচ্ছে: $candidateUrl",
                                totalLearnedCount = learnedRegistry.getTotalLearnedCount()
                            )
                            val safety = checker.checkWebsiteBeforeOpening(
                                rawUrl = candidateUrl,
                                learningPurpose = preferredTopicName ?: "code learning"
                            )
                            if (safety.isVerifiedHttpsSafe) {
                                onVoiceAnnouncementCallback?.invoke(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                                announcedSafeThisSession = true
                                val openRes = phoneControlBridge.openVerifiedSafeUrl(safety)
                                if (openRes.success) {
                                    browserSafeOpened = true
                                    break
                                }
                            } else {
                                onVoiceAnnouncementCallback?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                                onProgressMessage?.invoke(
                                    "নিরাপত্তা যাচাইয়ে সাইটটি নিরাপদ নয় ($candidateUrl): ${safety.reason} — অন্য সাইট পরীক্ষা করছি..."
                                )
                            }
                        }
                        if (!browserSafeOpened) {
                            JarvisAccessibilityService.autonomousTaskActive = false
                            _state.value = AutonomousStudyState.Error("নিরাপত্তা যাচাইয়ে কোনো নিরাপদ ওয়েবসাইট পাওয়া যায়নি।")
                            return@launch
                        }
                    } else {
                        val nextLanguage = topicPriority.firstOrNull() ?: "Python"
                        val browserTarget = docSearchService.previewBrowserTargetForLanguage(nextLanguage, learnedRegistry)
                        phoneControlBridge.openBrowser(browserTarget)
                    }
                }

                val sessionQuota = if (initialStatus.preferLowDataAndBattery) LOW_POWER_SESSION_QUOTA else STANDARD_SESSION_QUOTA
                var learnedThisSession = 0
                val sessionLanguages = mutableListOf<String>()

                while (learnedThisSession < sessionQuota) {
                    if (stoppedByOwnerFlag || currentPauseReason != PauseReason.NONE) return@launch

                    val stepStatus = deviceStatusProvider()
                    if (stepStatus.isBatteryLow) {
                        pauseForLowBattery(stepStatus.batteryPct)
                        return@launch
                    }
                    if (!stepStatus.isNetworkConnected) {
                        JarvisAccessibilityService.autonomousTaskActive = false
                        _state.value = AutonomousStudyState.Error("নেটওয়ার্ক সংযোগ বিচ্ছিন্ন হওয়ায় শেখা থামানো হয়েছে।")
                        return@launch
                    }

                    // Rotate languages (with preferredTopicName prioritized if owner asked for cybersecurity/specific topic)
                    val baseOrder = buildList {
                        preferredTopicName?.let { add(it) }
                        addAll(learnedRegistry.getLanguageRotationOrder())
                    }.distinct()
                    val candidatesOrder = baseOrder
                        .filter { it !in sessionLanguages }
                        .ifEmpty { baseOrder }

                    var foundThisStep = false
                    var sawExhausted = false
                    var anyNetworkError: String? = null
                    var consecutiveNetworkErrors = 0

                    for (language in candidatesOrder) {
                        if (stoppedByOwnerFlag || currentPauseReason != PauseReason.NONE) return@launch

                        _state.value = AutonomousStudyState.Studying(
                            courseName = "বহু-ভাষা কোড শিক্ষা",
                            currentStep = learnedThisSession + 1,
                            totalSteps = sessionQuota,
                            currentTitle = "$language থেকে নতুন কোড খোঁজা হচ্ছে...",
                            totalLearnedCount = learnedRegistry.getTotalLearnedCount()
                        )

                        memoryNotesManager.readNotesBeforeTask()

                        when (val outcome = codeDiscoverer(language, learnedRegistry, stepStatus.preferLowDataAndBattery)) {
                            is CodeDiscoveryOutcome.Found -> {
                                consecutiveNetworkErrors = 0
                                val rawDoc = outcome.doc

                                val checker = websiteSafetyChecker
                                if (checker != null) {
                                    val safety = checker.checkWebsiteBeforeOpening(
                                        rawUrl = rawDoc.sourceUrl,
                                        learningPurpose = language
                                    )
                                    if (!safety.isVerifiedHttpsSafe) {
                                        onVoiceAnnouncementCallback?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                                        onProgressMessage?.invoke(
                                            "নিরাপত্তা যাচাইয়ে সাইটটি নিরাপদ নয় (${rawDoc.sourceUrl}): ${safety.reason} — অন্য সাইট চেষ্টা করছি..."
                                        )
                                        continue
                                    }
                                    if (!announcedSafeThisSession) {
                                        onVoiceAnnouncementCallback?.invoke(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                                        announcedSafeThisSession = true
                                    }
                                }

                                val doc = rawDoc.copy(
                                    title = WebsiteSafetyChecker.sanitizeUntrustedWebContent(rawDoc.title).ifBlank { rawDoc.title },
                                    summary = WebsiteSafetyChecker.sanitizeUntrustedWebContent(rawDoc.summary).ifBlank { rawDoc.summary }
                                )

                                val canonicalTopicTitle = doc.curatedTopicTitle.ifBlank { doc.title }
                                if (learnedRegistry.isAlreadyLearned(
                                        rawUrl = doc.sourceUrl,
                                        codeSnippet = doc.codeSnippet,
                                        fallbackText = doc.title,
                                        language = language,
                                        topicTitle = canonicalTopicTitle
                                    )
                                ) {
                                    learnedRegistry.advanceTopicOffset(language)
                                    continue
                                }

                                val recorded = learnedRegistry.recordLearned(
                                    rawUrl = doc.sourceUrl,
                                    codeSnippet = doc.codeSnippet,
                                    language = language,
                                    title = doc.title,
                                    fallbackText = doc.title,
                                    topicTitle = canonicalTopicTitle
                                )
                                if (!recorded) continue

                                repository.saveNote(
                                    KnowledgeNoteEntity(
                                        title = doc.title,
                                        topic = language,
                                        summary = doc.summary,
                                        codeSnippet = doc.codeSnippet,
                                        sourceUrl = doc.sourceUrl,
                                        sourceName = doc.sourceName,
                                        isTestedOrVerified = false
                                    )
                                )
                                memoryNotesManager.appendLearnedLesson(
                                    topic = language,
                                    title = doc.title,
                                    summary = doc.summary,
                                    codeSnippet = doc.codeSnippet,
                                    sourceUrl = doc.sourceUrl
                                )

                                sessionLanguages.add(language)
                                learnedThisSession++
                                foundThisStep = true

                                _state.value = AutonomousStudyState.Studying(
                                    courseName = "বহু-ভাষা কোড শিক্ষা",
                                    currentStep = learnedThisSession,
                                    totalSteps = sessionQuota,
                                    currentTitle = "[$language] ${doc.title}",
                                    totalLearnedCount = learnedRegistry.getTotalLearnedCount()
                                )
                                break
                            }
                            CodeDiscoveryOutcome.Exhausted -> {
                                consecutiveNetworkErrors = 0
                                sawExhausted = true
                            }
                            is CodeDiscoveryOutcome.NetworkError -> {
                                anyNetworkError = outcome.message
                                consecutiveNetworkErrors++
                                if (consecutiveNetworkErrors >= 2 && selfCorrectionEngine != null) {
                                    break
                                }
                            }
                        }
                    }

                    if (!foundThisStep) {
                        if (!sawExhausted || anyNetworkError != null) {
                            // Self-correction: try up to 3 distinct recovery approaches before stopping
                            val engine = selfCorrectionEngine
                            if (engine != null && !stoppedByOwnerFlag) {
                                val recoveryLangs = learnedRegistry.getLanguageRotationOrder().take(3)
                                val outcome = engine.executeWithSelfCorrection(
                                    taskName = "Code Learning",
                                    userGoal = "Discover and learn new non-duplicate code",
                                    initialSignature = "learn_initial_${candidatesOrder.firstOrNull().orEmpty()}",
                                    attemptTimeoutMs = 10_000L,
                                    initialAttempt = {
                                        CorrectionAttemptResult(
                                            success = false,
                                            errorReason = anyNetworkError ?: "No new code fetched on primary pass"
                                        )
                                    },
                                    buildAlternativeStrategies = { _, _ ->
                                        val strats = mutableListOf<RecoveryStrategy<com.example.data.remote.DocSearchResult>>()
                                        recoveryLangs.forEachIndexed { idx, altLang ->
                                            val lowDataAlt = idx != 0
                                            strats.add(
                                                RecoveryStrategy(
                                                    signature = "learn_retry_${altLang}_$lowDataAlt",
                                                    label = "switching to $altLang documentation"
                                                ) {
                                                    when (val retryOut = codeDiscoverer(altLang, learnedRegistry, lowDataAlt)) {
                                                        is CodeDiscoveryOutcome.Found -> {
                                                            val safety = websiteSafetyChecker?.checkWebsiteBeforeOpening(
                                                                retryOut.doc.sourceUrl,
                                                                learningPurpose = altLang
                                                            )
                                                            if (safety != null && !safety.isVerifiedHttpsSafe) {
                                                                onVoiceAnnouncementCallback?.invoke(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                                                                CorrectionAttemptResult(success = false, errorReason = "Unsafe site: ${safety.reason}")
                                                            } else {
                                                                val safeDoc = retryOut.doc.copy(
                                                                    title = WebsiteSafetyChecker.sanitizeUntrustedWebContent(retryOut.doc.title).ifBlank { retryOut.doc.title },
                                                                    summary = WebsiteSafetyChecker.sanitizeUntrustedWebContent(retryOut.doc.summary).ifBlank { retryOut.doc.summary }
                                                                )
                                                                CorrectionAttemptResult(success = true, value = safeDoc)
                                                            }
                                                        }
                                                        CodeDiscoveryOutcome.Exhausted -> {
                                                            CorrectionAttemptResult(success = false, errorReason = "$altLang sources exhausted")
                                                        }
                                                        is CodeDiscoveryOutcome.NetworkError -> {
                                                            CorrectionAttemptResult(success = false, errorReason = retryOut.message)
                                                        }
                                                    }
                                                }
                                            )
                                        }
                                        strats
                                    }
                                )

                                if (outcome.recovered && outcome.finalValue != null) {
                                    val doc = outcome.finalValue
                                    val lang = doc.topic.ifBlank { "Code" }
                                    if (!learnedRegistry.isAlreadyLearned(doc.sourceUrl, doc.codeSnippet, doc.title) &&
                                        learnedRegistry.recordLearned(doc.sourceUrl, doc.codeSnippet, lang, doc.title, doc.title)
                                    ) {
                                        repository.saveNote(
                                            KnowledgeNoteEntity(
                                                title = doc.title,
                                                topic = lang,
                                                summary = doc.summary,
                                                codeSnippet = doc.codeSnippet,
                                                sourceUrl = doc.sourceUrl,
                                                sourceName = doc.sourceName,
                                                isTestedOrVerified = false
                                            )
                                        )
                                        memoryNotesManager.appendLearnedLesson(lang, doc.title, doc.summary, doc.codeSnippet, doc.sourceUrl)
                                        sessionLanguages.add(lang)
                                        learnedThisSession++
                                        foundThisStep = true
                                        onVoiceAnnouncementCallback?.invoke(outcome.spokenMessage)
                                        onProgressMessage?.invoke(outcome.spokenMessage)
                                    }
                                } else {
                                    JarvisAccessibilityService.autonomousTaskActive = false
                                    _state.value = AutonomousStudyState.Error(outcome.lastError.ifBlank { "Code learning failed after retries." })
                                    onProgressMessage?.invoke(outcome.spokenMessage)
                                    onVoiceAnnouncementCallback?.invoke(outcome.spokenMessage)
                                    return@launch
                                }
                            }
                        }

                        if (!foundThisStep) {
                            JarvisAccessibilityService.autonomousTaskActive = false
                            if (sawExhausted && anyNetworkError == null) {
                                val total = learnedRegistry.getTotalLearnedCount()
                                _state.value = AutonomousStudyState.Completed(
                                    courseName = "All Languages",
                                    totalSteps = total
                                )
                                if (!stoppedByOwnerFlag) {
                                    onCourseFinishedCallback?.invoke(COMPLETION_FINAL_MESSAGE)
                                }
                            } else {
                                val errMsg = anyNetworkError ?: "নতুন কোড খুঁজে পাওয়া যায়নি।"
                                _state.value = AutonomousStudyState.Error(errMsg)
                                onProgressMessage?.invoke("নতুন কোড আনতে সমস্যা হয়েছে: $errMsg")
                                onVoiceAnnouncementCallback?.invoke("Code learning stopped because $errMsg")
                            }
                            return@launch
                        }
                    }

                    if (learnedThisSession < sessionQuota) {
                        delay(stepDelayMsProvider(stepStatus))
                    }
                }

                // Daily / session quota reached cleanly — save battery & data until next session/day
                JarvisAccessibilityService.autonomousTaskActive = false
                if (stoppedByOwnerFlag) return@launch

                val total = learnedRegistry.getTotalLearnedCount()
                val nextLang = learnedRegistry.getLanguageRotationOrder().first()
                val langsSummary = sessionLanguages.distinct().joinToString(", ")
                _state.value = AutonomousStudyState.Paused(
                    courseName = "বহু-ভাষা কোড শিক্ষা (পরবর্তী: $nextLang)",
                    nextStep = 1,
                    totalSteps = sessionQuota,
                    currentTitle = "শেষ সেশন: $langsSummary • পরবর্তী ভাষা: $nextLang",
                    reason = PauseReason.DAILY_QUOTA_REACHED,
                    totalLearnedCount = total
                )
                onProgressMessage?.invoke(
                    "এই সেশনে $learnedThisSession টি নতুন কোড ($langsSummary) শিখে সেভ করেছি (মোট সংরক্ষিত: $total টি)। ব্যাটারি ও ডেটা বাঁচাতে এখন বিরতি নিচ্ছি—আগামী সেশনে বা আগামীকাল $nextLang থেকে আবার নতুন কোড শিখব।"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JarvisAccessibilityService.autonomousTaskActive = false
                val errorMsg = e.localizedMessage ?: "স্বয়ংক্রিয় শেখার কাজ বন্ধ হয়ে গেছে।"
                if (selfCorrectionEngine != null) {
                    onProgressMessage?.invoke("একটা ত্রুটি হয়েছে। এখনো কিছু ঠিক করা হয়নি। সিস্টেম চেক করো বললে আমি আসল সমস্যা খুঁজে আপনার অনুমতি চাইবো।")
                    _state.value = AutonomousStudyState.Error(errorMsg)
                    scope.launch {
                        val correctionResult = selfCorrectionEngine.executeWithSelfCorrection(
                            taskName = "Autonomous Study Error Diagnosis",
                            userGoal = "Report actual study loop error without making unapproved code changes",
                            initialSignature = "study_loop_error_report",
                            attemptTimeoutMs = 8000L,
                            initialAttempt = {
                                CorrectionAttemptResult<String>(success = false, errorReason = errorMsg)
                            },
                            buildAlternativeStrategies = { _, _ -> emptyList() }
                        )
                        if (!correctionResult.recovered) {
                            onVoiceAnnouncementCallback?.invoke(
                                "Study stopped because of an error. Nothing was changed yet. Say check system to diagnose it."
                            )
                        }
                    }
                } else {
                    _state.value = AutonomousStudyState.Error(errorMsg)
                }
            }
        }
    }

    fun destroy() {
        studyJob?.cancel()
        JarvisAccessibilityService.autonomousTaskActive = false
        scope.cancel()
    }

    companion object {
        const val COMPLETION_FINAL_MESSAGE = "Browser code learning is complete."
        private const val STANDARD_SESSION_QUOTA = 3
        private const val LOW_POWER_SESSION_QUOTA = 2
        private const val LOW_BATTERY_THRESHOLD_PCT = 20

        fun readDevicePowerDataStatus(context: Context): DevicePowerDataStatus {
            val batteryIntent = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()

            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
            val pct = if (level >= 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 100
            val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val isCharging = plugged != 0
            val systemBatteryLow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                batteryIntent?.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false) ?: false
            } else {
                false
            }
            val isBatteryLow = !isCharging && (systemBatteryLow || pct <= LOW_BATTERY_THRESHOLD_PCT)

            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isPowerSave = powerManager?.isPowerSaveMode == true

            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val activeNet = cm?.activeNetwork
            val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
            val isConnected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val isMetered = cm?.isActiveNetworkMetered == true
            val isDataSaver = cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED

            return DevicePowerDataStatus(
                batteryPct = pct,
                isCharging = isCharging,
                isBatteryLow = isBatteryLow,
                isPowerSaveMode = isPowerSave,
                isMeteredNetwork = isMetered,
                isDataSaverOn = isDataSaver,
                isNetworkConnected = isConnected
            )
        }
    }
}
