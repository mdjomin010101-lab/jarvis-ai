package com.example.ui

import android.app.Application
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AppDiagnosticsMonitor
import com.example.agent.AutonomousLearnerEngine
import com.example.agent.AutonomousStudyState
import com.example.agent.BackupRecord
import com.example.agent.BigGameBuildEvent
import com.example.agent.BigGameBuildStatus
import com.example.agent.BigGameBuilder
import com.example.agent.BuiltWebProject
import com.example.agent.GameApkBuildState
import com.example.agent.GameApkPublisher
import com.example.agent.GameProjectExtras
import com.example.agent.CallAndInterruptMonitor
import com.example.agent.CleanableFileItem
import com.example.agent.CorrectionAttemptResult
import com.example.agent.DetectedProblem
import com.example.agent.FeatureSuggestion
import com.example.agent.GitHubApkResolution
import com.example.agent.GitHubSelfSyncClient
import com.example.agent.JarvisAccessibilityService
import com.example.agent.LearningGateDecision
import com.example.agent.LearningPermissionGate
import com.example.agent.LearningPermissionStep
import com.example.agent.MaintenanceStatus
import com.example.agent.MemoryNotesManager
import com.example.agent.PendingProblemFixRequest
import com.example.agent.PendingUpdateRequest
import com.example.agent.PhoneActionResult
import com.example.agent.PhoneControlBridge
import com.example.agent.PreUpdateDiagnosticReport
import com.example.agent.ProblemPermissionDecision
import com.example.agent.RecoveryStrategy
import com.example.agent.AccessibilityAutoLoginDriver
import com.example.agent.AutoLoginStepResult
import com.example.agent.SafeAutoLoginHelper
import com.example.agent.SelfCorrectionEngine
import com.example.agent.SelfMaintenanceEngine
import com.example.agent.StorageCleanupManager
import com.example.agent.StorageStatus
import com.example.agent.UpdatePermissionDecision
import com.example.agent.VerifiedUpdateRecord
import com.example.agent.WebBuildEvent
import com.example.agent.WebProjectBuilder
import com.example.agent.WebsiteSafetyChecker
import com.example.agent.WebsiteSafetyResult
import com.example.data.ai.AiReply
import com.example.data.ai.AiRepository
import com.example.data.ai.AiStreamEvent
import com.example.data.ai.ChatAttachmentPayload
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.ai.JarvisModelTools
import com.example.data.local.AppPreferences
import com.example.data.local.ChatMessageEntity
import com.example.data.local.GitHubCredentialStore
import com.example.data.local.GitHubRepoConfig
import com.example.data.local.JarvisDatabase
import com.example.data.local.JarvisRepository
import com.example.data.local.LoginCredentialStore
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.local.MediaAttachmentHelper
import com.example.data.local.PendingAttachment
import com.example.data.local.SecureKeyStore
import com.example.data.local.UserSettings
import com.example.data.remote.DocSearchResult
import com.example.data.remote.DocSearchService
import com.example.voice.BanglaTtsManager
import com.example.voice.BanglaVoiceInputManager
import com.example.voice.GeminiLiveVoiceManager
import com.example.voice.JarvisVoiceForegroundService
import com.example.voice.LiveVoiceState
import com.example.voice.SpeechCoordinator
import com.example.voice.TtsStatus
import com.example.voice.VoiceFinalTranscript
import com.example.voice.VoiceInputState
import com.example.voice.VoiceTimingLogger
import com.example.voice.VoiceTurnTimingMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

enum class MediaActionMode {
    AUTO,
    ASK_ABOUT_MEDIA,
    EDIT_IMAGE,
    CREATE_VIDEO,
    CREATE_IMAGE
}

sealed interface ApiKeyVerificationState {
    data object Idle : ApiKeyVerificationState
    data object Verifying : ApiKeyVerificationState
    data class Success(val message: String, val modelId: String) : ApiKeyVerificationState
    data class Error(val message: String) : ApiKeyVerificationState
}

sealed interface GitHubTestState {
    data object Idle : GitHubTestState
    data object Testing : GitHubTestState
    data class Success(val message: String) : GitHubTestState
    data class Error(val message: String) : GitHubTestState
}

sealed interface GitHubApkUiState {
    data object Hidden : GitHubApkUiState
    data object Checking : GitHubApkUiState
    data class NeedsRepoSetup(val message: String = "") : GitHubApkUiState
    data class VerifiedReleasePrompt(
        val releasePageUrl: String,
        val directApkUrl: String,
        val releaseTag: String,
        val apkFileName: String,
        val sizeBytes: Long,
        val downloadVerified: Boolean
    ) : GitHubApkUiState
    data class ActionsBuildPrompt(
        val actionsRunUrl: String,
        val artifactName: String,
        val sizeBytes: Long
    ) : GitHubApkUiState
}

@OptIn(ExperimentalCoroutinesApi::class)
class JarvisViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = JarvisRepository(JarvisDatabase.getInstance(application).jarvisDao())
    private val preferences = AppPreferences(application)
    private val secureKeyStore = SecureKeyStore(application)
    private val loginCredentialStore = LoginCredentialStore(application)
    val websiteSafetyChecker = WebsiteSafetyChecker(application, secureKeyStore, preferences)
    private val offlineDocCache = com.example.data.local.OfflineDocCache(application)
    private val docSearchService = DocSearchService(
        websiteSafetyChecker = websiteSafetyChecker,
        offlineCache = offlineDocCache,
        isOnlineProvider = {
            val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    )
    private val mediaAttachmentHelper = MediaAttachmentHelper(application)
    internal var aiRepository: AiRepository = GeminiDirectAiRepository(
        secureKeyStore = secureKeyStore,
        preferences = preferences,
        outputMediaDir = File(application.filesDir, "generated_media")
    )

    internal fun setTestApiKeyForTest(rawKey: String) {
        secureKeyStore.setApiKeyForTest(rawKey)
    }

    // Autonomous Agent, Memory, Diagnostics & Self-Maintenance Managers
    val memoryNotesManager = MemoryNotesManager(application)
    val gitHubStore = GitHubCredentialStore(application)
    private val gitHubSyncClient = GitHubSelfSyncClient()
    val diagnosticsMonitor = AppDiagnosticsMonitor(application)
    val phoneControlBridge = PhoneControlBridge(application, websiteSafetyChecker)
    val storageCleanupManager = StorageCleanupManager(application)
    val webProjectBuilder = WebProjectBuilder(application, secureKeyStore, preferences, memoryNotesManager)
    val bigGameBuilder = BigGameBuilder(webProjectBuilder, secureKeyStore, preferences, memoryNotesManager)
    val gameApkPublisher = GameApkPublisher(application, gitHubSyncClient, gitHubStore, secureKeyStore, preferences)
    val selfMaintenance = SelfMaintenanceEngine(
        context = application,
        secureKeyStore = secureKeyStore,
        preferences = preferences,
        gitHubStore = gitHubStore,
        memoryNotesManager = memoryNotesManager,
        diagnosticsMonitor = diagnosticsMonitor
    )
    val selfCorrectionEngine = SelfCorrectionEngine(application, secureKeyStore, preferences)
    val autonomousLearner = AutonomousLearnerEngine(
        context = application,
        repository = repository,
        docSearchService = docSearchService,
        memoryNotesManager = memoryNotesManager,
        phoneControlBridge = phoneControlBridge,
        selfCorrectionEngine = selfCorrectionEngine,
        websiteSafetyChecker = websiteSafetyChecker
    )

    val voiceInputManager = BanglaVoiceInputManager(application)
    val ttsManager = BanglaTtsManager(application)
    val liveVoiceManager = GeminiLiveVoiceManager(application, secureKeyStore, preferences)
    val speechCoordinator = SpeechCoordinator(
        ttsManager = ttsManager,
        isLiveVoiceActiveProvider = ::isLiveChatActive,
        isLiveVoiceSpeakingProvider = { liveVoiceManager.isSpeaking() },
        isLiveAudioReadyProvider = { liveVoiceManager.isLiveAudioReady() },
        liveNoticeSender = { liveVoiceManager.speakSystemNotice(it) },
        liveInterruptHandler = { liveVoiceManager.interruptAssistantAndListen() },
        onBeforeLocalTtsSpeak = {
            if (!isLiveChatActive()) {
                voiceInputManager.pauseForAssistantOutput()
            }
        }
    )

    val hasApiKey: StateFlow<Boolean> = secureKeyStore.hasApiKey
    val userSettings: StateFlow<UserSettings> = preferences.settings
    val voiceInputState: StateFlow<VoiceInputState> = voiceInputManager.state
    val ttsStatus: StateFlow<TtsStatus> = speechCoordinator.status
    val liveVoiceState: StateFlow<LiveVoiceState> = liveVoiceManager.state
    val liveUserTranscript: StateFlow<String> = liveVoiceManager.liveUserTranscript
    val liveAssistantTranscript: StateFlow<String> = liveVoiceManager.liveAssistantTranscript

    // Agent Workspace & Maintenance States
    val isAccessibilityConnected: StateFlow<Boolean> = JarvisAccessibilityService.isConnected
    val studyState: StateFlow<AutonomousStudyState> = autonomousLearner.state
    private val learningPermissionGate = LearningPermissionGate()
    private var pendingStudyPreferredTopic: String? = null
    private val _learningPermissionStep = MutableStateFlow(LearningPermissionStep.NONE)
    val learningPermissionStep: StateFlow<LearningPermissionStep> = _learningPermissionStep.asStateFlow()
    val memoryNotesText: StateFlow<String> = memoryNotesManager.notesText
    val builtProjects: StateFlow<List<BuiltWebProject>> = webProjectBuilder.projects
    val maintenanceStatus: StateFlow<MaintenanceStatus> = selfMaintenance.status
    val detectedProblems: StateFlow<List<DetectedProblem>> = diagnosticsMonitor.problems
    val pendingProblemFix: StateFlow<DetectedProblem?> = selfMaintenance.pendingProblemFix
    val pendingProblemApproval: StateFlow<PendingProblemFixRequest?> = selfMaintenance.pendingProblemApproval
    val pendingSuggestion: StateFlow<FeatureSuggestion?> = selfMaintenance.pendingSuggestion
    val pendingUpdateApproval: StateFlow<PendingUpdateRequest?> = selfMaintenance.pendingUpdateApproval
    val verifiedUpdates: StateFlow<List<VerifiedUpdateRecord>> = selfMaintenance.verifiedUpdates
    val lastPreUpdateDiagnosis: StateFlow<PreUpdateDiagnosticReport?> = selfMaintenance.lastPreUpdateDiagnosis
    val maintenanceBackups: StateFlow<List<BackupRecord>> = selfMaintenance.backups
    val gitHubConfig: StateFlow<GitHubRepoConfig> = gitHubStore.config

    private val _gitHubTestState = MutableStateFlow<GitHubTestState>(GitHubTestState.Idle)
    val gitHubTestState: StateFlow<GitHubTestState> = _gitHubTestState.asStateFlow()

    private val _gitHubApkUiState = MutableStateFlow<GitHubApkUiState>(GitHubApkUiState.Hidden)
    val gitHubApkUiState: StateFlow<GitHubApkUiState> = _gitHubApkUiState.asStateFlow()

    private val _screenSummary = MutableStateFlow("")
    val screenSummary: StateFlow<String> = _screenSummary.asStateFlow()

    private val _isBuildingWebProject = MutableStateFlow(false)
    val isBuildingWebProject: StateFlow<Boolean> = _isBuildingWebProject.asStateFlow()

    private val _streamingGameCode = MutableStateFlow("")
    val streamingGameCode: StateFlow<String> = _streamingGameCode.asStateFlow()

    private val _bigGameBuildStatus = MutableStateFlow(BigGameBuildStatus())
    val bigGameBuildStatus: StateFlow<BigGameBuildStatus> = _bigGameBuildStatus.asStateFlow()

    private val _gameExtrasMap = MutableStateFlow<Map<String, GameProjectExtras>>(emptyMap())
    val gameExtrasMap: StateFlow<Map<String, GameProjectExtras>> = _gameExtrasMap.asStateFlow()

    private val _resumableGameProjects = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val resumableGameProjects: StateFlow<List<Pair<String, String>>> = _resumableGameProjects.asStateFlow()

    private val _storageStatus = MutableStateFlow(storageCleanupManager.getStorageStatus())
    val storageStatus: StateFlow<StorageStatus> = _storageStatus.asStateFlow()

    private val _disposableFiles = MutableStateFlow<List<CleanableFileItem>>(emptyList())
    val disposableFiles: StateFlow<List<CleanableFileItem>> = _disposableFiles.asStateFlow()

    private val _pendingDeleteFile = MutableStateFlow<CleanableFileItem?>(null)
    val pendingDeleteFile: StateFlow<CleanableFileItem?> = _pendingDeleteFile.asStateFlow()

    private val _pendingImageBrowserFallback = MutableStateFlow(false)

    private val ignoredFilesForSession = mutableSetOf<String>()
    private var wasLiveActiveBeforeCall = false

    private val callMonitor = CallAndInterruptMonitor(
        context = application,
        onCallStarted = {
            autonomousLearner.pauseForIncomingCall()
            if (liveVoiceManager.isActive()) {
                wasLiveActiveBeforeCall = true
                liveVoiceManager.stopSession()
            } else {
                wasLiveActiveBeforeCall = false
            }
            voiceInputManager.stopSession()
            ttsManager.stop()
        },
        onCallEnded = {
            autonomousLearner.onCallEnded()
            if (wasLiveActiveBeforeCall && hasApiKey.value) {
                wasLiveActiveBeforeCall = false
                startLiveVoiceSessionWithMemory()
            }
        }
    )
    val isCallActive: StateFlow<Boolean> = callMonitor.isCallActive

    val messages: StateFlow<List<ChatMessageEntity>> = repository.messages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _generationStatusText = MutableStateFlow("")
    val generationStatusText: StateFlow<String> = _generationStatusText.asStateFlow()

    private val _streamingReplyText = MutableStateFlow("")
    val streamingReplyText: StateFlow<String> = _streamingReplyText.asStateFlow()

    private val _assistantError = MutableStateFlow<String?>(null)
    val assistantError: StateFlow<String?> = _assistantError.asStateFlow()

    private val _pendingAttachment = MutableStateFlow<PendingAttachment?>(null)
    val pendingAttachment: StateFlow<PendingAttachment?> = _pendingAttachment.asStateFlow()

    private val _mediaActionMode = MutableStateFlow(MediaActionMode.AUTO)
    val mediaActionMode: StateFlow<MediaActionMode> = _mediaActionMode.asStateFlow()

    private val _backgroundVoiceActive = MutableStateFlow(false)
    val backgroundVoiceActive: StateFlow<Boolean> = _backgroundVoiceActive.asStateFlow()

    private val _apiKeyVerification = MutableStateFlow<ApiKeyVerificationState>(ApiKeyVerificationState.Idle)
    val apiKeyVerification: StateFlow<ApiKeyVerificationState> = _apiKeyVerification.asStateFlow()

    private var activeGenerationJob: Job? = null

    // Dedicated background task scope so heavy agent/coding/search/update work NEVER blocks voice chat
    private val backgroundTaskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backgroundTasksMutex = Mutex()
    private val _activeBackgroundTasks = MutableStateFlow<List<String>>(emptyList())
    val activeBackgroundTasks: StateFlow<List<String>> = _activeBackgroundTasks.asStateFlow()

    // Dedicated fast voice conversation tracking, dedup, cancellation, and stage latency telemetry
    private val _voiceTurnTiming = MutableStateFlow<VoiceTurnTimingMetrics?>(null)
    val voiceTurnTiming: StateFlow<VoiceTurnTimingMetrics?> = _voiceTurnTiming.asStateFlow()

    @Volatile
    private var cachedMessagesSnapshot: List<ChatMessageEntity> = emptyList()
    private val voiceRequestCounter = AtomicLong(0L)

    @Volatile
    private var activeVoiceRequestId: Long = 0L

    @Volatile
    private var activeVoiceReplyJob: Job? = null

    @Volatile
    private var lastVoiceUtteranceNormalized: String = ""

    @Volatile
    private var lastVoiceUtteranceDispatchedMs: Long = 0L

    // Speculative partial-speech streaming cache so classic voice replies start right as user stops speaking
    private val speculativeLock = Mutex()
    private var speculativeJob: Job? = null
    private var speculativeQuery: String = ""
    private var speculativeEvents: MutableList<AiStreamEvent> = mutableListOf()
    private var speculativeCompletedSignal: CompletableDeferred<Unit>? = null
    private var speculativeLastStartedMs: Long = 0L

    // Knowledge Vault & Search state
    private val _vaultSearchQuery = MutableStateFlow("")
    val vaultSearchQuery: StateFlow<String> = _vaultSearchQuery.asStateFlow()

    private val _selectedTopic = MutableStateFlow("All")
    val selectedTopic: StateFlow<String> = _selectedTopic.asStateFlow()

    val filteredNotes: StateFlow<List<KnowledgeNoteEntity>> = combine(
        _vaultSearchQuery.flatMapLatest { q -> repository.searchNotes(q) },
        _selectedTopic
    ) { notes, topic ->
        if (topic == "All") notes else notes.filter { it.topic.equals(topic, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allTopics: StateFlow<List<String>> = repository.allNotes
        .combine(_selectedTopic) { notes, _ ->
            listOf("All") + notes.map { it.topic }.filter { it.isNotBlank() }.distinct().sorted()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), listOf("All"))

    // Online documentation search state
    private val _onlineQuery = MutableStateFlow("")
    val onlineQuery: StateFlow<String> = _onlineQuery.asStateFlow()

    private val _isSearchingOnline = MutableStateFlow(false)
    val isSearchingOnline: StateFlow<Boolean> = _isSearchingOnline.asStateFlow()

    private val _onlineResults = MutableStateFlow<List<DocSearchResult>>(emptyList())
    val onlineResults: StateFlow<List<DocSearchResult>> = _onlineResults.asStateFlow()

    private val _onlineSearchError = MutableStateFlow<String?>(null)
    val onlineSearchError: StateFlow<String?> = _onlineSearchError.asStateFlow()

    // Explicit permission dialog triggers
    private val _pendingOnlineSearchQuery = MutableStateFlow<String?>(null)
    val pendingOnlineSearchQuery: StateFlow<String?> = _pendingOnlineSearchQuery.asStateFlow()

    private val _pendingExternalUrl = MutableStateFlow<String?>(null)
    val pendingExternalUrl: StateFlow<String?> = _pendingExternalUrl.asStateFlow()

    private val _pendingExternalActionDescription = MutableStateFlow<String?>(null)
    val pendingExternalActionDescription: StateFlow<String?> = _pendingExternalActionDescription.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    init {
        refreshGameExtras()
        speechCoordinator.setSpeechRate(preferences.settings.value.speechRate)
        voiceInputManager.setSensitivity(preferences.settings.value.voiceSensitivity)
        voiceInputManager.setPatientListeningEnabled(preferences.settings.value.patientListeningEnabled)
        liveVoiceManager.onLiveAudioStarted = { speechCoordinator.onLiveVoiceActivated() }
        speechCoordinator.setOnFirstAudioStartedListener { _, startedAtMs ->
            onTtsFirstAudioStarted(startedAtMs)
        }
        speechCoordinator.setOnFirstSentenceQueuedListener { replyId, queuedAtMs ->
            if (replyId == "voice_$activeVoiceRequestId" || replyId.startsWith("voice_${activeVoiceRequestId}_")) {
                onFirstSentenceQueued(queuedAtMs)
            }
        }
        speechCoordinator.setOnQueueIdleListener {
            if (!isLiveChatActive() && voiceInputManager.state.value is VoiceInputState.PausedForReply) {
                voiceInputManager.resumeAfterAssistantOutput()
            }
        }
        voiceInputManager.setBargeInHandler(
            isAssistantSpeaking = {
                speechCoordinator.isSpeakingOrRecent(graceMs = 350L) || activeVoiceReplyJob?.isActive == true
            },
            isLikelySelfEcho = { candidate ->
                isLikelySelfEchoText(
                    candidate = candidate,
                    spokenReference = "${speechCoordinator.getLastSpokenSummary()} ${_streamingReplyText.value}"
                )
            },
            onBargeIn = { trigger ->
                cancelActiveVoiceReplyForBargeIn(trigger)
            }
        )
        viewModelScope.launch {
            repository.messages.collect { latest ->
                cachedMessagesSnapshot = latest
            }
        }
        aiRepository.prewarmVoiceConnection()
        liveVoiceManager.prewarm()
        callMonitor.start()
        diagnosticsMonitor.installUncaughtExceptionMonitor()

        // Monitor autonomous study progress, completion & self-correction voice outcomes
        autonomousLearner.setListeners(
            onProgress = { msg ->
                postAssistantSystemNote(msg, speak = false)
            },
            onCompleted = { msg ->
                postAssistantSystemNote(msg, speak = canUseLocalTts())
            },
            onVoiceAnnouncement = { spokenMsg ->
                speakOutLoudAlways(spokenMsg)
            }
        )

        // Immediately pause autonomous work if owner touches/uses the phone manually
        viewModelScope.launch {
            JarvisAccessibilityService.userTouchEvents.collect {
                autonomousLearner.pauseForUserTouch()
            }
        }

        // Notification Stop button listener for Background Voice Foreground Service
        viewModelScope.launch {
            JarvisVoiceForegroundService.stopRequested.collect {
                stopBanglaVoiceInput()
            }
        }

        // Keep Android Foreground Service & visible Stop notification synchronized with active voice
        viewModelScope.launch {
            combine(liveVoiceState, voiceInputState, ttsStatus) { live, classic, tts ->
                val liveActive = liveVoiceManager.isActive() ||
                    (live !is LiveVoiceState.Idle && live !is LiveVoiceState.Error)
                val classicActive = classic !is VoiceInputState.Idle && classic !is VoiceInputState.Error
                val active = liveActive || classicActive
                val statusLabel = when {
                    live is LiveVoiceState.Speaking -> "Speaking & guiding in background — tap Stop to turn off"
                    live is LiveVoiceState.Reconnecting -> "Reconnecting live voice (${live.attempt}) — tap Stop to turn off"
                    live is LiveVoiceState.Connecting -> "Connecting live voice — tap Stop to turn off"
                    live is LiveVoiceState.Listening -> "Listening in background — tap Stop to turn off"
                    tts is TtsStatus.Speaking && classicActive -> "Speaking & guiding in background — tap Stop to turn off"
                    classic is VoiceInputState.Listening || classic is VoiceInputState.PausedForReply ->
                        "Listening in background — tap Stop to turn off"
                    else -> JarvisVoiceForegroundService.DEFAULT_STATUS_TEXT
                }
                active to statusLabel
            }.collect { (active, statusLabel) ->
                _backgroundVoiceActive.value = active
                if (active) {
                    JarvisVoiceForegroundService.startOrUpdate(getApplication(), statusLabel)
                } else {
                    JarvisVoiceForegroundService.stopService(getApplication())
                }
            }
        }

        // First-launch-only greeting (never runs automatic system checks on startup!)
        viewModelScope.launch {
            if (!preferences.settings.value.hasShownWelcome) {
                val existing = repository.getAllMessagesOnce()
                if (existing.isEmpty()) {
                    repository.saveMessage(
                        ChatMessageEntity(
                            role = "assistant",
                            text = "স্বাগতম! আমি জার্ভিস এআই। বাংলায় প্রশ্ন বলুন বা লিখুন, আমি আপনার কথোপকথন মনে রেখে সরাসরি উত্তর দেব।"
                        )
                    )
                }
                preferences.markWelcomeShown()
            }
        }
    }

    fun saveAndVerifyGeminiApiKey(rawKey: String): Boolean {
        val result = secureKeyStore.saveApiKey(rawKey)
        return result.fold(
            onSuccess = {
                _assistantError.value = null
                preferences.setVerifiedModelId("")
                _snackbarMessage.value = "Key সংরক্ষিত হয়েছে, যাচাই করা হচ্ছে..."
                verifyGeminiApiKey()
                true
            },
            onFailure = { err ->
                val msg = err.message ?: "API Key সংরক্ষণ করা যায়নি।"
                _apiKeyVerification.value = ApiKeyVerificationState.Error(msg)
                _snackbarMessage.value = msg
                false
            }
        )
    }

    fun verifyGeminiApiKey() {
        viewModelScope.launch {
            _apiKeyVerification.value = ApiKeyVerificationState.Verifying
            val check = aiRepository.verifyApiKeyAndDiscoverModels()
            check.onSuccess { info ->
                _assistantError.value = null
                _apiKeyVerification.value = ApiKeyVerificationState.Success(
                    message = info.message,
                    modelId = info.verifiedModelId
                )
            }.onFailure { err ->
                _apiKeyVerification.value = ApiKeyVerificationState.Error(
                    err.message ?: "API Key যাচাই ব্যর্থ হয়েছে।"
                )
            }
        }
    }

    fun clearGeminiApiKey() {
        secureKeyStore.clearApiKey()
        preferences.setVerifiedModelId("")
        _apiKeyVerification.value = ApiKeyVerificationState.Idle
        _snackbarMessage.value = "Gemini API Key মুছে ফেলা হয়েছে।"
    }

    fun startOrInterruptVoiceSession() {
        if (!hasApiKey.value) {
            _assistantError.value = "Settings-এ API Key দিন"
            liveVoiceManager.stopSession()
            voiceInputManager.stopSession()
            return
        }

        _assistantError.value = null

        val useLiveAudio = userSettings.value.liveVoiceMode || !voiceInputManager.isAvailable()
        if (!useLiveAudio) {
            liveVoiceManager.stopSession()
            val isSpeakingOrReplying = speechCoordinator.isAnyVoiceSpeaking() ||
                activeVoiceReplyJob?.isActive == true ||
                activeGenerationJob?.isActive == true

            if (isSpeakingOrReplying) {
                // Instant barge-in: stop audio and cancel active reply, keeping warm recognizer listening
                cancelActiveVoiceReplyForBargeIn("orb_tap")
                if (voiceInputManager.state.value !is VoiceInputState.Listening) {
                    aiRepository.prewarmVoiceConnection()
                    voiceInputManager.startStreamingSession(
                        continuous = userSettings.value.continuousVoiceMode,
                        onFinalTranscript = ::submitVoiceUtterance
                    )
                }
                return
            }

            when (voiceInputManager.state.value) {
                is VoiceInputState.Listening,
                is VoiceInputState.PausedForReply -> {
                    voiceInputManager.stopSession()
                }
                is VoiceInputState.Idle,
                is VoiceInputState.Error -> {
                    voiceInputManager.clearError()
                    aiRepository.prewarmVoiceConnection()
                    voiceInputManager.startStreamingSession(
                        continuous = userSettings.value.continuousVoiceMode,
                        onFinalTranscript = ::submitVoiceUtterance
                    )
                }
            }
            return
        }

        // Barge-in / stop active classic TTS or generation when switching to Gemini Live mode
        cancelActiveVoiceReplyForBargeIn("switch_to_live")
        voiceInputManager.stopSession()

        when (liveVoiceManager.state.value) {
            is LiveVoiceState.Speaking -> {
                liveVoiceManager.interruptAssistantAndListen()
            }
            is LiveVoiceState.Listening,
            is LiveVoiceState.Connecting,
            is LiveVoiceState.Reconnecting -> {
                liveVoiceManager.stopSession()
            }
            is LiveVoiceState.Idle,
            is LiveVoiceState.Error -> {
                liveVoiceManager.clearError()
                startLiveVoiceSessionWithMemory()
            }
        }
    }

    fun stopBanglaVoiceInput() {
        cancelSpeculativePrefetch()
        cancelActiveVoiceReplyForBargeIn("stop_session")
        _backgroundVoiceActive.value = false
        liveVoiceManager.stopSession()
        voiceInputManager.stopSession()
        speechCoordinator.stopAll("stop_session")
        JarvisVoiceForegroundService.stopService(getApplication())
    }

    private fun cancelActiveVoiceReplyForBargeIn(trigger: String) {
        activeVoiceRequestId = voiceRequestCounter.incrementAndGet()
        activeVoiceReplyJob?.cancel()
        activeVoiceReplyJob = null
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        cancelSpeculativePrefetch()
        _streamingReplyText.value = ""
        _generationStatusText.value = ""
        _isGenerating.value = false
        speechCoordinator.stopAll(trigger)
        _voiceTurnTiming.value?.let { prev ->
            if (prev.firstAudioMs == 0L && !prev.cancelled) {
                _voiceTurnTiming.value = prev.copy(cancelled = true)
            }
        }
        VoiceTimingLogger.logStage(
            requestId = activeVoiceRequestId,
            stage = "barge_in_cancelled_reply",
            detail = trigger
        )
    }

    private fun onFirstSentenceQueued(queuedAtMs: Long) {
        val current = _voiceTurnTiming.value ?: return
        if (current.requestId != activeVoiceRequestId || current.firstAudioQueuedMs > 0L || current.cancelled) {
            return
        }
        val updated = current.copy(firstAudioQueuedMs = queuedAtMs)
        _voiceTurnTiming.value = updated
        VoiceTimingLogger.logStage(
            requestId = updated.requestId,
            stage = "first_audio_queued",
            deltaFromEndOfSpeechMs = (queuedAtMs - updated.endOfSpeechMs).coerceAtLeast(0L)
        )
    }

    private fun onTtsFirstAudioStarted(startedAtMs: Long) {
        val current = _voiceTurnTiming.value ?: return
        if (current.requestId != activeVoiceRequestId || current.firstAudioMs > 0L || current.cancelled) {
            return
        }
        val updated = current.copy(firstAudioMs = startedAtMs)
        _voiceTurnTiming.value = updated
        VoiceTimingLogger.logStage(
            requestId = updated.requestId,
            stage = "first_audio",
            deltaFromEndOfSpeechMs = updated.endOfSpeechToFirstAudioMs,
            detail = "total_eos_to_first_audio=${updated.endOfSpeechToFirstAudioMs}ms"
        )
        VoiceTimingLogger.logSummary(updated)
    }

    internal fun submitVoiceUtterance(transcript: VoiceFinalTranscript) {
        val cleanText = transcript.text.trim()
        if (cleanText.isBlank()) return

        // Suppress residual self-echo from TTS speaker playback
        val spokenRef = "${speechCoordinator.getLastSpokenSummary()} ${_streamingReplyText.value}"
        if (speechCoordinator.isSpeakingOrRecent(graceMs = 300L) && isLikelySelfEchoText(cleanText, spokenRef)) {
            VoiceTimingLogger.logStage(
                requestId = transcript.requestId,
                stage = "ignored_self_echo",
                detail = cleanText.take(40)
            )
            return
        }

        val nowMs = VoiceTimingLogger.nowMs()
        val normalized = normalizeVoiceDedupKey(cleanText)
        if (normalized.isNotBlank() &&
            normalized == lastVoiceUtteranceNormalized &&
            (nowMs - lastVoiceUtteranceDispatchedMs) < VOICE_DUPLICATE_DEBOUNCE_MS
        ) {
            VoiceTimingLogger.logStage(
                requestId = transcript.requestId,
                stage = "ignored_duplicate_utterance",
                detail = cleanText.take(40)
            )
            return
        }

        if (!hasApiKey.value) {
            _assistantError.value = "Settings-এ API Key দিন"
            voiceInputManager.stopSession()
            return
        }

        lastVoiceUtteranceNormalized = normalized
        lastVoiceUtteranceDispatchedMs = nowMs

        // Assign unique requestId and cancel any in-flight voice request + active TTS immediately
        val reqId = voiceRequestCounter.incrementAndGet()
        activeVoiceRequestId = reqId
        activeVoiceReplyJob?.cancel()
        activeVoiceReplyJob = null
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        cancelSpeculativePrefetch()
        speechCoordinator.stopAll("new_utterance")
        _assistantError.value = null
        _streamingReplyText.value = ""
        _generationStatusText.value = ""

        val eosMs = transcript.endOfSpeechMs.takeIf { it > 0L } ?: transcript.transcriptReadyMs
        val transcriptMs = transcript.transcriptReadyMs.takeIf { it > 0L } ?: nowMs
        _voiceTurnTiming.value = VoiceTurnTimingMetrics(
            requestId = reqId,
            mode = "fast_streaming",
            utterancePreview = cleanText,
            endOfSpeechMs = eosMs,
            transcriptReadyMs = transcriptMs,
            connectionWarm = preferences.settings.value.verifiedModelId.isNotBlank()
        )
        VoiceTimingLogger.logStage(
            requestId = reqId,
            stage = "transcript_ready",
            deltaFromEndOfSpeechMs = (transcriptMs - eosMs).coerceAtLeast(0L),
            detail = cleanText.take(48)
        )

        val lower = cleanText.lowercase()

        // 1. Instant handling of pending owner YES/NO approvals
        if (handlePendingOwnerApproval(cleanText, saveUserTurn = true)) {
            return
        }

        // 2. If user asks about running background tasks, reply immediately without waiting!
        val runningTasks = _activeBackgroundTasks.value
        if (runningTasks.isNotEmpty() && isBackgroundStatusQuestion(lower)) {
            val instantStatus = "I'm still working on ${runningTasks.joinToString(", ")} in the background. You can keep chatting meanwhile."
            speakFastImmediateNotice(
                reqId = reqId,
                eosMs = eosMs,
                userText = cleanText,
                replyText = instantStatus
            )
            return
        }

        // 3. Heavy agent/coding/self-update tasks go to backgroundTaskScope; voice answers right away!
        if (isHeavyBackgroundVoiceCommand(lower)) {
            val launched = dispatchVoiceCommandToBackground(cleanText, lower)
            if (launched) {
                val ack = "কাজটা শুরু করেছি। এখনো শেষ হয়নি। শেষ হলে আসল ফলাফল জানাবো।"
                speakFastImmediateNotice(
                    reqId = reqId,
                    eosMs = eosMs,
                    userText = cleanText,
                    replyText = ack
                )
                return
            }
        }

        // 4. Quick phone/memory/stop commands handled directly without full LLM roundtrip
        if (isStopBackgroundVoiceIntent(lower)) {
            viewModelScope.launch(Dispatchers.IO) {
                repository.saveMessage(ChatMessageEntity(role = "user", text = cleanText))
            }
            stopBanglaVoiceInput()
            return
        }
        if (isMemoryDeleteIntent(lower) || isVerifiedAdditionsQueryIntent(lower) ||
            lower.contains("read screen") || lower.contains("what's on screen") ||
            lower.startsWith("open youtube") || lower.startsWith("open browser") ||
            lower.startsWith("open chrome") || isDirectWebsiteOpenIntent(lower) ||
            lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("type ") ||
            lower == "go back" || lower == "press back" || lower == "go home" || lower == "press home"
        ) {
            if (handleAutonomousOwnerCommand(cleanText)) {
                return
            }
        }

        // 5. Fast streaming LLM -> first-sentence TTS path (zero Room/disk I/O before request dispatch!)
        val recentSnapshot = cachedMessagesSnapshot.takeLast(6)
        val memHintSnapshot = memoryNotesManager.notesText.value.take(700)
        val shouldSpeak = canUseLocalTts()

        activeVoiceReplyJob = viewModelScope.launch {
            val sentenceBuffer = StringBuilder()
            var ttsStarted = false
            var firstTokenRecorded = false
            var firstSentenceRecorded = false
            var sentenceIndex = 0
            val dispatchedMs = VoiceTimingLogger.nowMs()

            _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
                requestDispatchedMs = dispatchedMs
            )
            VoiceTimingLogger.logStage(
                requestId = reqId,
                stage = "request_dispatched",
                deltaFromEndOfSpeechMs = (dispatchedMs - eosMs).coerceAtLeast(0L)
            )

            val replyId = "voice_$reqId"
            try {
                if (shouldSpeak && reqId == activeVoiceRequestId) {
                    ttsStarted = speechCoordinator.beginReply(replyId)
                }

                aiRepository.streamFastVoiceReply(
                    userQuery = cleanText,
                    recentHistory = recentSnapshot,
                    activeBackgroundTasks = runningTasks,
                    memoryHint = memHintSnapshot
                ).collect { event ->
                    if (reqId != activeVoiceRequestId) return@collect

                    when (event) {
                        is AiStreamEvent.StatusUpdate -> Unit

                        is AiStreamEvent.TextDelta -> {
                            if (!firstTokenRecorded && event.delta.isNotBlank()) {
                                firstTokenRecorded = true
                                val tokenMs = VoiceTimingLogger.nowMs()
                                _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
                                    modelFirstTokenMs = tokenMs
                                )
                                VoiceTimingLogger.logStage(
                                    requestId = reqId,
                                    stage = "model_first_token",
                                    deltaFromEndOfSpeechMs = (tokenMs - eosMs).coerceAtLeast(0L),
                                    detail = event.delta.take(24)
                                )
                            }
                            _streamingReplyText.value = event.accumulatedRaw

                            if (shouldSpeak && reqId == activeVoiceRequestId) {
                                sentenceBuffer.append(event.delta)
                                drainCompletedSentences(sentenceBuffer) { sentence ->
                                    if (reqId != activeVoiceRequestId) return@drainCompletedSentences
                                    if (!firstSentenceRecorded) {
                                        firstSentenceRecorded = true
                                        val sentenceMs = VoiceTimingLogger.nowMs()
                                        _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
                                            firstSentenceReadyMs = sentenceMs
                                        )
                                        VoiceTimingLogger.logStage(
                                            requestId = reqId,
                                            stage = "first_sentence_ready",
                                            deltaFromEndOfSpeechMs = (sentenceMs - eosMs).coerceAtLeast(0L),
                                            detail = sentence.take(40)
                                        )
                                    }
                                    sentenceIndex++
                                    speechCoordinator.enqueueSentence(replyId, sentence, "voice_${reqId}_$sentenceIndex")
                                }
                            }
                        }

                        is AiStreamEvent.Completed -> {
                            if (reqId != activeVoiceRequestId) return@collect
                            val reply = event.reply
                            _streamingReplyText.value = ""
                            _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
                                modelUsed = reply.modelUsed
                            )

                            if (shouldSpeak && reqId == activeVoiceRequestId) {
                                val remaining = sentenceBuffer.toString().trim()
                                if (remaining.isNotBlank() && !remaining.contains("```")) {
                                    if (!firstSentenceRecorded) {
                                        firstSentenceRecorded = true
                                        val sentenceMs = VoiceTimingLogger.nowMs()
                                        _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
                                            firstSentenceReadyMs = sentenceMs
                                        )
                                        VoiceTimingLogger.logStage(
                                            requestId = reqId,
                                            stage = "first_sentence_ready",
                                            deltaFromEndOfSpeechMs = (sentenceMs - eosMs).coerceAtLeast(0L),
                                            detail = remaining.take(40)
                                        )
                                    }
                                    sentenceIndex++
                                    speechCoordinator.enqueueSentence(replyId, remaining, "voice_${reqId}_$sentenceIndex")
                                }
                                speechCoordinator.finishReply(replyId)
                            }

                            // Persist conversation cleanly in background so audio starts unobstructed
                            backgroundTaskScope.launch {
                                memoryNotesManager.appendOwnerInstruction(cleanText)
                                repository.saveMessage(ChatMessageEntity(role = "user", text = cleanText))
                                repository.saveMessage(
                                    ChatMessageEntity(
                                        role = "assistant",
                                        text = reply.banglaText,
                                        isSamplePlaceholder = false
                                    )
                                )
                                memoryNotesManager.appendConversationTurn(cleanText, reply.banglaText)
                            }
                        }

                        is AiStreamEvent.Error -> {
                            if (reqId != activeVoiceRequestId) return@collect
                            _streamingReplyText.value = ""
                            if (ttsStarted) speechCoordinator.cancelReply(replyId)
                            _assistantError.value = event.message
                        }
                    }
                }
            } catch (e: CancellationException) {
                _streamingReplyText.value = ""
                if (ttsStarted && reqId != activeVoiceRequestId) {
                    speechCoordinator.cancelReply(replyId)
                }
                throw e
            } catch (e: Exception) {
                _streamingReplyText.value = ""
                if (ttsStarted) speechCoordinator.cancelReply(replyId)
                _assistantError.value = e.localizedMessage ?: "ভয়েস উত্তর তৈরি করা যায়নি।"
            }
        }
    }

    private fun speakFastImmediateNotice(
        reqId: Long,
        eosMs: Long,
        userText: String,
        replyText: String
    ) {
        val now = VoiceTimingLogger.nowMs()
        _voiceTurnTiming.value = _voiceTurnTiming.value?.takeIf { it.requestId == reqId }?.copy(
            requestDispatchedMs = now,
            modelFirstTokenMs = now,
            firstSentenceReadyMs = now,
            modelUsed = "local-fast-path"
        )
        VoiceTimingLogger.logStage(
            requestId = reqId,
            stage = "first_sentence_ready",
            deltaFromEndOfSpeechMs = (now - eosMs).coerceAtLeast(0L),
            detail = replyText.take(40)
        )
        backgroundTaskScope.launch {
            repository.saveMessage(ChatMessageEntity(role = "user", text = userText))
            repository.saveMessage(
                ChatMessageEntity(role = "assistant", text = replyText, isSamplePlaceholder = false)
            )
        }
        if (canUseLocalTts() && reqId == activeVoiceRequestId) {
            val replyId = "voice_${reqId}_status"
            if (speechCoordinator.beginReply(replyId)) {
                speechCoordinator.enqueueSentence(replyId, replyText, replyId)
                speechCoordinator.finishReply(replyId)
            }
        }
    }

    private fun isHeavyBackgroundVoiceCommand(lower: String): Boolean {
        return isSelfUpdateIntent(lower) ||
            isBuildWebProjectIntent(lower) ||
            isCodingStudyIntent(lower) ||
            isSuggestionCheckIntent(lower) ||
            isDiagnosticsCheckIntent(lower)
    }

    private fun dispatchVoiceCommandToBackground(cleanText: String, lower: String): Boolean {
        return when {
            isSelfUpdateIntent(lower) -> {
                requestSelfUpdate(cleanText)
                true
            }
            isBuildWebProjectIntent(lower) -> {
                buildWebProject(cleanText)
                true
            }
            isCodingStudyIntent(lower) -> {
                launchBackgroundTask("Coding Study") {
                    memoryNotesManager.appendOwnerInstruction(cleanText)
                    memoryNotesManager.readNotesBeforeTask()
                    initiateBrowserCodeLearning(
                        openBrowser = !lower.contains("without browser"),
                        speakPrompt = false,
                        preferredTopic = inferStudyPreferredTopic(lower)
                    )
                }
                true
            }
            isSuggestionCheckIntent(lower) -> {
                checkFeatureSuggestionNow()
                true
            }
            isDiagnosticsCheckIntent(lower) -> {
                runAppDiagnosticsNow()
                true
            }
            else -> false
        }
    }

    private fun isBackgroundStatusQuestion(lower: String): Boolean {
        val statusPhrases = listOf(
            "are you done", "is it done", "still working", "how is it going", "any progress",
            "status", "what happened", "did you finish", "finished yet", "done yet",
            "কাজ শেষ", "কাজ কতদূর", "হয়েছে", "হয়েছে", "শেষ হয়েছে", "শেষ হয়েছে", "কী অবস্থা"
        )
        return statusPhrases.any { lower.contains(it) }
    }

    private fun <T> launchBackgroundTask(label: String, block: suspend () -> T): Job {
        return backgroundTaskScope.launch {
            backgroundTasksMutex.withLock {
                _activeBackgroundTasks.value = (_activeBackgroundTasks.value + label).distinct()
            }
            try {
                block()
            } finally {
                backgroundTasksMutex.withLock {
                    _activeBackgroundTasks.value = _activeBackgroundTasks.value - label
                }
            }
        }
    }

    private fun normalizeVoiceDedupKey(raw: String): String {
        return raw
            .trim()
            .lowercase()
            .replace(Regex("[\\p{P}\\p{S}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isLikelySelfEchoText(candidate: String, spokenReference: String): Boolean {
        val normCandidate = normalizeVoiceDedupKey(candidate)
        val normSpoken = normalizeVoiceDedupKey(spokenReference)
        if (normCandidate.isBlank() || normSpoken.isBlank()) return false
        if (normSpoken.contains(normCandidate) && normCandidate.length >= 4) return true
        val cWords = normCandidate.split(' ').filter { it.length >= 2 }
        if (cWords.isEmpty()) return false
        val sWords = normSpoken.split(' ').toSet()
        val overlap = cWords.count { it in sWords }.toFloat() / cWords.size.toFloat()
        return overlap >= 0.75f
    }

    fun clearVoiceError() {
        voiceInputManager.clearError()
        liveVoiceManager.clearError()
    }

    fun attachMediaUri(uri: Uri) {
        viewModelScope.launch {
            mediaAttachmentHelper.importUri(uri)
                .onSuccess { attachment ->
                    _pendingAttachment.value = attachment
                    _mediaActionMode.value = MediaActionMode.AUTO
                    _assistantError.value = null
                    // Immediately push uploaded photos/videos into active Live Chat so the Live model sees them right away
                    if (isLiveChatActive()) {
                        liveVoiceManager.sendAttachmentToSession(
                            ChatAttachmentPayload(
                                filePath = attachment.filePath,
                                mimeType = attachment.mimeType,
                                displayName = attachment.displayName,
                                kind = attachment.kind
                            )
                        )
                    }
                }
                .onFailure { err ->
                    val msg = err.message ?: "ফাইলটি যুক্ত করা যায়নি।"
                    _assistantError.value = msg
                    _snackbarMessage.value = msg
                }
        }
    }

    fun clearPendingAttachment() {
        _pendingAttachment.value = null
        _mediaActionMode.value = MediaActionMode.AUTO
    }

    fun setMediaActionMode(mode: MediaActionMode) {
        _mediaActionMode.value = mode
    }

    fun saveMessageMedia(message: ChatMessageEntity) {
        val path = message.attachmentPath ?: return
        val mime = message.attachmentMimeType ?: "application/octet-stream"
        val name = message.attachmentName ?: "jarvis_media_${message.id}"
        viewModelScope.launch {
            mediaAttachmentHelper.saveToDeviceGallery(path, mime, name)
                .onSuccess { msg -> _snackbarMessage.value = msg }
                .onFailure { err -> _snackbarMessage.value = err.message ?: "ফাইল সেভ করা যায়নি।" }
        }
    }

    fun buildShareMediaIntent(message: ChatMessageEntity): Intent? {
        val path = message.attachmentPath ?: return null
        val mime = message.attachmentMimeType ?: "*/*"
        val title = message.attachmentName ?: "JARVIS Media"
        return mediaAttachmentHelper.buildShareIntent(path, mime, title)
    }

    fun buildOpenMediaIntent(message: ChatMessageEntity): Intent? {
        val path = message.attachmentPath ?: return null
        val mime = message.attachmentMimeType ?: "*/*"
        return mediaAttachmentHelper.buildOpenFileIntent(path, mime)
    }

    fun sendUserMessage(rawText: String, overrideMode: MediaActionMode? = null) {
        val attachment = _pendingAttachment.value
        val text = rawText.trim()
        if (text.isBlank() && attachment == null) return

        val selectedMode = overrideMode ?: _mediaActionMode.value
        val lower = text.lowercase()

        // Rule 10 (Permission Rule — above all rules): Handle pending YES/NO approvals first when no attachment
        if (attachment == null && selectedMode == MediaActionMode.AUTO &&
            handlePendingOwnerApproval(text, saveUserTurn = true)
        ) {
            return
        }

        // Determine if user is asking for media editing / video / image generation
        val isVideoRequest = selectedMode == MediaActionMode.CREATE_VIDEO ||
            (selectedMode == MediaActionMode.AUTO && isVideoCreationIntent(lower, hasImage = attachment?.kind == "image"))
        val isImageEditRequest = !isVideoRequest && (
            selectedMode == MediaActionMode.EDIT_IMAGE ||
                (selectedMode == MediaActionMode.AUTO && attachment?.kind == "image" && isImageEditIntent(lower))
            )
        val isImageCreateRequest = !isVideoRequest && !isImageEditRequest && (
            selectedMode == MediaActionMode.CREATE_IMAGE ||
                (selectedMode == MediaActionMode.AUTO && attachment == null && isImageCreationIntent(lower))
            )

        // Handle direct autonomous & self-maintenance commands only when not attaching/editing media
        if (attachment == null && !isVideoRequest && !isImageEditRequest && !isImageCreateRequest &&
            selectedMode == MediaActionMode.AUTO && handleAutonomousOwnerCommand(text)
        ) {
            return
        }

        if (!hasApiKey.value) {
            _assistantError.value = "Settings-এ API Key দিন"
            voiceInputManager.stopSession()
            return
        }

        // Consume pending attachment & mode before async launch
        _pendingAttachment.value = null
        _mediaActionMode.value = MediaActionMode.AUTO

        // Interrupt any prior generation/TTS cleanly
        activeGenerationJob?.cancel()
        speechCoordinator.stopAll("new_chat_message")
        if (!isLiveChatActive()) {
            voiceInputManager.pauseForAssistantOutput()
        }

        _assistantError.value = null
        _streamingReplyText.value = ""
        _generationStatusText.value = ""

        activeGenerationJob = viewModelScope.launch {
            _isGenerating.value = true
            val shouldSpeak = canUseLocalTts()
            val sentenceBuffer = StringBuilder()
            var insideCodeFence = false
            var ttsStarted = false
            var activeChatReplyId: String? = null

            try {
                val displayUserText = text.ifBlank {
                    when {
                        isVideoRequest -> "এই ছবি থেকে একটি ভিডিও তৈরি করো"
                        isImageEditRequest -> "ছবিটি পরিষ্কার ও উন্নত করে এডিট করো"
                        attachment != null -> "${attachment.displayName} ফাইলটি বিশ্লেষণ করো"
                        else -> ""
                    }
                }

                // Save owner's instruction/preference & build lossless memory context before every task
                memoryNotesManager.appendOwnerInstruction(displayUserText)
                val memoryContext = memoryNotesManager.buildMemoryPromptContext(
                    query = displayUserText,
                    maxLogChars = 6000
                )

                val historyBefore = repository.getAllMessagesOnce()
                val relevantNotes = repository.findRelevantNotes(displayUserText)
                val userMsgId = repository.saveMessage(
                    ChatMessageEntity(
                        role = "user",
                        text = displayUserText,
                        attachmentPath = attachment?.filePath,
                        attachmentMimeType = attachment?.mimeType,
                        attachmentName = attachment?.displayName,
                        attachmentKind = attachment?.kind
                    )
                )

                // Branch 1: Gemini Image Editing or Generation
                if (isImageEditRequest || isImageCreateRequest) {
                    val sourceImg = attachment?.takeIf { it.kind == "image" }
                    val fallbackHistoryImg = if (sourceImg == null && isImageEditRequest) {
                        findLatestImageMessage(historyBefore)
                    } else {
                        null
                    }
                    val srcPath = sourceImg?.filePath ?: fallbackHistoryImg?.attachmentPath
                    val srcMime = sourceImg?.mimeType ?: fallbackHistoryImg?.attachmentMimeType

                    _generationStatusText.value = if (srcPath != null) {
                        "জার্ভিস Gemini দিয়ে ছবিটি এডিট ও উন্নত করছে..."
                    } else {
                        "জার্ভিস Gemini দিয়ে ছবি তৈরি করছে..."
                    }

                    val editRes = aiRepository.editOrGenerateImage(
                        prompt = text,
                        sourceImagePath = srcPath,
                        sourceMimeType = srcMime
                    )
                    editRes.onSuccess { media ->
                        val savedId = repository.saveMessage(
                            ChatMessageEntity(
                                role = "assistant",
                                text = media.captionText,
                                attachmentPath = media.filePath,
                                attachmentMimeType = media.mimeType,
                                attachmentName = media.displayName,
                                attachmentKind = "generated_image"
                            )
                        )
                        if (shouldSpeak && !isLiveChatActive()) {
                            speechCoordinator.speakOnce("msg_$savedId", media.captionText)
                        }
                    }.onFailure { err ->
                        _assistantError.value = err.message ?: "ছবি এডিট বা তৈরি করা যায়নি।"
                    }
                    return@launch
                }

                // Branch 2: Gemini Video Generation (Text-to-Video or Image-to-Video)
                if (isVideoRequest) {
                    val sourceImg = attachment?.takeIf { it.kind == "image" }
                    val fallbackHistoryImg = if (sourceImg == null) {
                        findLatestImageMessage(historyBefore)
                    } else {
                        null
                    }
                    val srcPath = sourceImg?.filePath ?: fallbackHistoryImg?.attachmentPath
                    val srcMime = sourceImg?.mimeType ?: fallbackHistoryImg?.attachmentMimeType

                    _generationStatusText.value = "জার্ভিস Gemini Veo দিয়ে ভিডিও তৈরি শুরু করছে..."
                    val videoRes = aiRepository.generateVideo(
                        prompt = text,
                        sourceImagePath = srcPath,
                        sourceMimeType = srcMime,
                        onProgress = { progress ->
                            _generationStatusText.value = progress
                        }
                    )
                    videoRes.onSuccess { media ->
                        val savedId = repository.saveMessage(
                            ChatMessageEntity(
                                role = "assistant",
                                text = media.captionText,
                                attachmentPath = media.filePath,
                                attachmentMimeType = media.mimeType,
                                attachmentName = media.displayName,
                                attachmentKind = "generated_video"
                            )
                        )
                        if (shouldSpeak && !isLiveChatActive()) {
                            speechCoordinator.speakOnce("msg_$savedId", media.captionText)
                        }
                    }.onFailure { err ->
                        _assistantError.value = err.message ?: "ভিডিও তৈরি করা যায়নি।"
                    }
                    return@launch
                }

                // Branch 3: Check if user asked a follow-up edit/question about a just-sent image without re-attaching
                val effectiveAttachment = if (attachment != null) {
                    ChatAttachmentPayload(
                        filePath = attachment.filePath,
                        mimeType = attachment.mimeType,
                        displayName = attachment.displayName,
                        kind = attachment.kind
                    )
                } else if (selectedMode == MediaActionMode.AUTO && isFollowUpImageEdit(lower)) {
                    val recentImg = findLatestImageMessage(historyBefore)
                    if (recentImg?.attachmentPath != null) {
                        _generationStatusText.value = "জার্ভিস আগের ছবিটি এডিট করছে..."
                        val editRes = aiRepository.editOrGenerateImage(
                            prompt = text,
                            sourceImagePath = recentImg.attachmentPath,
                            sourceMimeType = recentImg.attachmentMimeType
                        )
                        editRes.onSuccess { media ->
                            val savedId = repository.saveMessage(
                                ChatMessageEntity(
                                    role = "assistant",
                                    text = media.captionText,
                                    attachmentPath = media.filePath,
                                    attachmentMimeType = media.mimeType,
                                    attachmentName = media.displayName,
                                    attachmentKind = "generated_image"
                                )
                            )
                            if (shouldSpeak && !isLiveChatActive()) {
                                speechCoordinator.speakOnce("msg_$savedId", media.captionText)
                            }
                        }.onFailure { err ->
                            _assistantError.value = err.message ?: "ছবি এডিট করা যায়নি।"
                        }
                        return@launch
                    } else {
                        null
                    }
                } else {
                    null
                }

                // Branch 4: Standard & Multimodal Gemini Streaming Chat (Text + Image/Video/Audio/Files + Tool Calling)
                val chatReplyId = "stream_$userMsgId"
                activeChatReplyId = chatReplyId
                var chatSentenceIndex = 0
                if (shouldSpeak) {
                    ttsStarted = speechCoordinator.beginReply(chatReplyId)
                }

                var completed = false
                val useSpeculative = effectiveAttachment == null &&
                    shouldPromoteSpeculativeStream(displayUserText)

                val streamFlow = if (useSpeculative) {
                    consumeSpeculativeOrFallbackFlow(
                        userQuery = displayUserText,
                        history = historyBefore,
                        matchedNotes = relevantNotes,
                        memoryNotesContext = memoryContext
                    )
                } else {
                    cancelSpeculativePrefetch()
                    aiRepository.streamBanglaReply(
                        userQuery = displayUserText,
                        history = historyBefore,
                        matchedNotes = relevantNotes,
                        memoryNotesContext = memoryContext,
                        attachment = effectiveAttachment,
                        toolExecutor = ::executeModelToolCall
                    )
                }

                streamFlow.collect { event ->
                    when (event) {
                        is AiStreamEvent.StatusUpdate -> {
                            _generationStatusText.value = event.message
                        }

                        is AiStreamEvent.TextDelta -> {
                            _generationStatusText.value = ""
                            _streamingReplyText.value = event.accumulatedRaw
                            if (shouldSpeak) {
                                // Track code fences so code blocks aren't read character-by-character
                                val fenceCount = Regex("```").findAll(event.accumulatedRaw).count()
                                insideCodeFence = (fenceCount % 2) == 1
                                if (!insideCodeFence) {
                                    sentenceBuffer.append(event.delta)
                                    drainCompletedSentences(sentenceBuffer) { sentence ->
                                        chatSentenceIndex++
                                        speechCoordinator.enqueueSentence(chatReplyId, sentence, "${chatReplyId}_$chatSentenceIndex")
                                    }
                                }
                            }
                        }

                        is AiStreamEvent.Completed -> {
                            completed = true
                            _streamingReplyText.value = ""
                            _generationStatusText.value = ""
                            val reply = event.reply
                            memoryNotesManager.appendConversationTurn(displayUserText, reply.banglaText)
                            val savedMsgId = repository.saveMessage(
                                ChatMessageEntity(
                                    role = "assistant",
                                    text = reply.banglaText,
                                    codeSnippet = reply.kotlinCode,
                                    referencedNoteTitles = reply.usedNotes.joinToString(", ") { it.title },
                                    isSamplePlaceholder = false
                                )
                            )
                            if (shouldSpeak && !isLiveChatActive()) {
                                val remaining = sentenceBuffer.toString().trim()
                                if (remaining.isNotBlank() && !remaining.contains("```")) {
                                    chatSentenceIndex++
                                    speechCoordinator.enqueueSentence(chatReplyId, remaining, "msg_${savedMsgId}_$chatSentenceIndex")
                                }
                                speechCoordinator.finishReply(chatReplyId)
                            } else if (!isLiveChatActive()) {
                                voiceInputManager.resumeAfterAssistantOutput()
                            }
                        }

                        is AiStreamEvent.Error -> {
                            _streamingReplyText.value = ""
                            _generationStatusText.value = ""
                            if (ttsStarted) speechCoordinator.cancelReply(chatReplyId)
                            _assistantError.value = event.message
                            // Log genuine runtime API errors in diagnostics without silent fixing (Rule 9)
                            if (hasApiKey.value && !event.message.contains("ইন্টারনেট সংযোগ নেই")) {
                                diagnosticsMonitor.reportProblem(
                                    key = "gemini_stream_error",
                                    title = "Gemini API সমস্যা",
                                    simpleExplanation = event.message,
                                    suspectedFile = "app/src/main/java/com/example/data/ai/GeminiDirectAiRepository.kt",
                                    technicalDetail = event.message
                                )
                            }
                            // Stop continuous mic on unrecoverable API/key error so user sees the error clearly
                            voiceInputManager.stopSession()
                        }
                    }
                }

                if (!completed && _assistantError.value == null) {
                    if (ttsStarted) speechCoordinator.finishReply(chatReplyId)
                    if (!isLiveChatActive()) {
                        voiceInputManager.resumeAfterAssistantOutput()
                    }
                }
            } catch (e: CancellationException) {
                _streamingReplyText.value = ""
                _generationStatusText.value = ""
                val replyIdToCancel = activeChatReplyId
                if (ttsStarted && replyIdToCancel != null) {
                    speechCoordinator.cancelReply(replyIdToCancel)
                }
                throw e
            } catch (e: Exception) {
                _streamingReplyText.value = ""
                _generationStatusText.value = ""
                if (ttsStarted) speechCoordinator.stopAll("chat_error")
                _assistantError.value = e.localizedMessage ?: "উত্তর তৈরি করতে সমস্যা হয়েছে।"
                voiceInputManager.stopSession()
            } finally {
                _isGenerating.value = false
                _generationStatusText.value = ""
            }
        }
    }

    private fun findLatestImageMessage(history: List<ChatMessageEntity>): ChatMessageEntity? {
        return history.asReversed().firstOrNull { msg ->
            (msg.attachmentKind == "image" || msg.attachmentKind == "generated_image") &&
                !msg.attachmentPath.isNullOrBlank() &&
                File(msg.attachmentPath).exists()
        }
    }

    private fun isVideoCreationIntent(lower: String, hasImage: Boolean): Boolean {
        val explicitPhrases = listOf(
            "create video", "create a video", "make video", "make a video",
            "generate video", "generate a video", "video from", "turn into video",
            "animate this", "animate the image", "animate image",
            "ভিডিও বানা", "ভিডিও তৈরি", "ভিডিও করে দাও", "ভিডিও বানিয়ে", "ভিডিও বানিয়ে", "ভিডিও করো"
        )
        if (explicitPhrases.any { lower.contains(it) }) return true
        if (hasImage && (lower.contains("video") || lower.contains("ভিডিও")) &&
            !lower.contains("what") && !lower.contains("explain") && !lower.contains("কী")
        ) {
            return true
        }
        return false
    }

    private fun isImageEditIntent(lower: String): Boolean {
        val editKeywords = listOf(
            "remove noise", "denoise", "noise", "clearer", "make it clear", "sharpen",
            "enhance", "improve quality", "better quality", "upscale", "restore",
            "edit", "change", "replace", "remove background", "add ", "make the",
            "filter", "retouch", "brighten", "fix the photo", "fix this photo",
            "নয়েজ", "নয়েজ", "পরিষ্কার", "ক্লিয়ার", "ক্লিয়ার", "কোয়ালিটি", "কোয়ালিটি",
            "সুন্দর করো", "এডিট", "বদলে", "পরিবর্তন", "ব্যাকগ্রাউন্ড", "ঝকঝকে", "উন্নত"
        )
        return editKeywords.any { lower.contains(it) }
    }

    private fun isFollowUpImageEdit(lower: String): Boolean {
        val strictFollowUp = listOf(
            "remove noise", "denoise", "make it clearer", "improve quality", "enhance the image",
            "edit the image", "নয়েজ রিমুভ", "নয়েজ রিমুভ", "ছবিটি পরিষ্কার", "ছবি পরিষ্কার",
            "ছবিটি এডিট", "ছবির কোয়ালিটি", "ছবির কোয়ালিটি"
        )
        return strictFollowUp.any { lower.contains(it) }
    }

    private fun isImageCreationIntent(lower: String): Boolean {
        val createKeywords = listOf(
            "generate image", "generate an image", "create image", "create an image",
            "create a picture", "generate a picture", "draw a picture", "draw an image",
            "ছবি আঁকো", "ছবি আকো", "ছবি বানাও", "ছবি তৈরি করো", "ছবি বানিয়ে দাও", "ছবি বানিয়ে দাও"
        )
        return createKeywords.any { lower.contains(it) }
    }

    private fun findLatestAttachmentMessage(
        history: List<ChatMessageEntity>,
        mediaKind: String = "auto"
    ): ChatMessageEntity? {
        val kindLower = mediaKind.lowercase().trim()
        return history.asReversed().firstOrNull { msg ->
            val path = msg.attachmentPath
            if (path.isNullOrBlank() || !File(path).exists()) return@firstOrNull false
            val k = msg.attachmentKind.orEmpty().lowercase()
            when (kindLower) {
                "image" -> k == "image" || k == "generated_image"
                "video" -> k == "video" || k == "generated_video"
                "audio" -> k == "audio"
                "file" -> k == "file"
                else -> true
            }
        }
    }

    private fun drainCompletedSentences(
        buffer: StringBuilder,
        onSentenceReady: (String) -> Unit
    ) {
        while (true) {
            val content = buffer.toString()
            val boundaryIdx = findSentenceBoundary(content) ?: break
            val sentence = content.substring(0, boundaryIdx + 1).trim()
            buffer.delete(0, boundaryIdx + 1)
            if (sentence.length >= 2 && !sentence.contains("```")) {
                onSentenceReady(sentence)
            }
        }
    }

    private fun findSentenceBoundary(text: String): Int? {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '।' || ch == '?' || ch == '!' || ch == '\n') {
                if (i >= 2) return i
            } else if ((ch == '.' || ch == ',' || ch == ';') && i >= 10) {
                val next = text.getOrNull(i + 1)
                if (next == null || next.isWhitespace()) {
                    return i
                }
            }
        }
        // If no punctuation yet, flush first clause at word boundary around 32 chars so speech starts immediately
        if (text.length >= 32) {
            val spaceIdx = text.indexOf(' ', startIndex = 18)
            if (spaceIdx > 0) return spaceIdx
        }
        return null
    }

    private fun handleClassicVoicePartialSpeech(partial: String) {
        val clean = partial.trim()
        if (clean.length < 8 || clean.split(Regex("\\s+")).size < 2) return
        if (!hasApiKey.value || _isGenerating.value || _pendingAttachment.value != null) return
        if (_learningPermissionStep.value != LearningPermissionStep.NONE) return

        val lower = clean.lowercase()
        val hasSideEffectIntent = isCodingStudyIntent(lower) ||
            isSelfUpdateIntent(lower) ||
            isBuildWebProjectIntent(lower) ||
            isVideoCreationIntent(lower, hasImage = false) ||
            isImageEditIntent(lower) ||
            isImageCreationIntent(lower) ||
            isDiagnosticsCheckIntent(lower) ||
            isDirectWebsiteOpenIntent(lower) ||
            isMemoryDeleteIntent(lower) ||
            lower.contains("browser") || lower.contains("chrome") ||
            lower.contains("ব্রাউজার") ||
            lower.contains("youtube") || lower.contains("ইউটিউব") ||
            lower.contains("screen") || lower.contains("স্ক্রিন") ||
            lower.contains("tap ") || lower.contains("click ") ||
            lower.contains("backup") || lower.contains("restore") ||
            lower.contains("storage") || lower.contains("স্টোরেজ") ||
            lower.contains("remember") || lower.contains("মনে রাখ") ||
            lower == "yes" || lower == "no" || lower == "হ্যাঁ" || lower == "না"
        if (hasSideEffectIntent) return

        val now = System.currentTimeMillis()
        if (clean == speculativeQuery || (now - speculativeLastStartedMs) < 420L) return

        speculativeLastStartedMs = now
        speculativeJob?.cancel()
        val doneSignal = CompletableDeferred<Unit>()
        speculativeCompletedSignal = doneSignal
        speculativeQuery = clean
        speculativeEvents = mutableListOf()

        speculativeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val history = repository.getAllMessagesOnce()
                val notes = repository.findRelevantNotes(clean)
                val memCtx = memoryNotesManager.buildMemoryPromptContext(clean, maxLogChars = 4000)
                aiRepository.streamBanglaReply(
                    userQuery = clean,
                    history = history,
                    matchedNotes = notes,
                    memoryNotesContext = memCtx,
                    attachment = null,
                    toolExecutor = null // zero side effects while pre-streaming partial speech!
                ).collect { ev ->
                    speculativeLock.withLock {
                        speculativeEvents.add(ev)
                    }
                }
            } finally {
                doneSignal.complete(Unit)
            }
        }
    }

    private fun shouldPromoteSpeculativeStream(finalQuery: String): Boolean {
        val spec = speculativeQuery.trim()
        if (spec.isBlank() || speculativeJob == null) return false
        return isSpeculativeMatch(spec, finalQuery)
    }

    private fun consumeSpeculativeOrFallbackFlow(
        userQuery: String,
        history: List<ChatMessageEntity>,
        matchedNotes: List<KnowledgeNoteEntity>,
        memoryNotesContext: String
    ) = kotlinx.coroutines.flow.flow {
        val signal = speculativeCompletedSignal
        var cursor = 0
        var sawError = false
        while (true) {
            val batch: List<AiStreamEvent>
            val isFinished = signal == null || signal.isCompleted
            speculativeLock.withLock {
                batch = if (cursor < speculativeEvents.size) {
                    speculativeEvents.subList(cursor, speculativeEvents.size).toList()
                } else {
                    emptyList()
                }
                cursor += batch.size
            }
            for (ev in batch) {
                if (ev is AiStreamEvent.Error) {
                    sawError = true
                } else {
                    emit(ev)
                }
                if (ev is AiStreamEvent.Completed) {
                    return@flow
                }
            }
            if (isFinished) break
            delay(18L)
        }
        // Fallback if pre-fetch didn't complete cleanly
        if (sawError || cursor == 0) {
            aiRepository.streamBanglaReply(
                userQuery = userQuery,
                history = history,
                matchedNotes = matchedNotes,
                memoryNotesContext = memoryNotesContext,
                attachment = null,
                toolExecutor = ::executeModelToolCall
            ).collect { emit(it) }
        }
    }

    private fun cancelSpeculativePrefetch() {
        speculativeJob?.cancel()
        speculativeJob = null
        speculativeQuery = ""
        speculativeCompletedSignal?.complete(Unit)
        speculativeCompletedSignal = null
        speculativeEvents = mutableListOf()
    }

    /**
     * Real executor backing all registered Gemini function declarations (tools) in both
     * standard chat (`streamBanglaReply`) and Google Live Chat (`BidiGenerateContent`).
     */
    internal suspend fun executeModelToolCall(name: String, args: JSONObject): JSONObject {
        val history = repository.getAllMessagesOnce()
        val pending = _pendingAttachment.value

        return when (name) {
            JarvisModelTools.TOOL_CHECK_SYSTEM_CAPABILITIES -> {
                buildSystemCapabilitiesReport(args.optString("requested_task", "").trim())
            }

            JarvisModelTools.TOOL_ANALYZE_UPLOADED_MEDIA -> {
                val question = args.optString("question", "").trim()
                    .ifBlank { "Please analyze and describe this uploaded media or file concisely." }
                val kindReq = args.optString("media_kind", "auto").ifBlank { "auto" }
                val payload = pending?.let {
                    ChatAttachmentPayload(it.filePath, it.mimeType, it.displayName, it.kind)
                } ?: findLatestAttachmentMessage(history, kindReq)?.let { msg ->
                    ChatAttachmentPayload(
                        filePath = msg.attachmentPath.orEmpty(),
                        mimeType = msg.attachmentMimeType ?: "application/octet-stream",
                        displayName = msg.attachmentName ?: "uploaded_media",
                        kind = msg.attachmentKind ?: "file"
                    )
                }

                if (payload == null || !File(payload.filePath).exists()) {
                    JSONObject()
                        .put("ok", false)
                        .put("error", "No uploaded image, video, audio, or document was found. Ask the user to attach one using the paperclip button.")
                } else {
                    var finalReply: AiReply? = null
                    var streamErr: String? = null
                    aiRepository.streamBanglaReply(
                        userQuery = question,
                        history = emptyList(),
                        matchedNotes = emptyList(),
                        memoryNotesContext = "",
                        attachment = payload,
                        toolExecutor = null
                    ).collect { ev ->
                        when (ev) {
                            is AiStreamEvent.Completed -> finalReply = ev.reply
                            is AiStreamEvent.Error -> streamErr = ev.message
                            else -> Unit
                        }
                    }
                    val completedReply = finalReply
                    if (completedReply != null) {
                        JSONObject()
                            .put("ok", true)
                            .put("fileName", payload.displayName)
                            .put("mediaKind", payload.kind)
                            .put("analysis", completedReply.banglaText)
                    } else {
                        JSONObject()
                            .put("ok", false)
                            .put("error", streamErr ?: "Could not analyze media.")
                    }
                }
            }

            JarvisModelTools.TOOL_EDIT_IMAGE -> {
                val instruction = args.optString("instruction", "").trim()
                val sourceImg = pending?.takeIf { it.kind == "image" }
                val fallbackImg = if (sourceImg == null) findLatestImageMessage(history) else null
                val srcPath = sourceImg?.filePath ?: fallbackImg?.attachmentPath
                val srcMime = sourceImg?.mimeType ?: fallbackImg?.attachmentMimeType
                if (srcPath.isNullOrBlank()) {
                    JSONObject()
                        .put("ok", false)
                        .put("error", "No uploaded image found to edit. Ask the user to attach or upload an image first.")
                } else {
                    val res = aiRepository.editOrGenerateImage(
                        prompt = instruction,
                        sourceImagePath = srcPath,
                        sourceMimeType = srcMime
                    )
                    res.fold(
                        onSuccess = { media ->
                            repository.saveMessage(
                                ChatMessageEntity(
                                    role = "assistant",
                                    text = media.captionText,
                                    attachmentPath = media.filePath,
                                    attachmentMimeType = media.mimeType,
                                    attachmentName = media.displayName,
                                    attachmentKind = "generated_image"
                                )
                            )
                            JSONObject()
                                .put("ok", true)
                                .put("fileName", media.displayName)
                                .put("filePath", media.filePath)
                                .put("caption", media.captionText)
                        },
                        onFailure = { err ->
                            _pendingImageBrowserFallback.value = true
                            JSONObject()
                                .put("ok", false)
                                .put("error", err.message ?: "Image editing failed.")
                                .put("suggestBrowserFallback", true)
                                .put("message", "ছবি এপিআই দিয়ে বানানো যায়নি। ব্যবহারকারীকে জিজ্ঞেস করো, ব্রাউজারে গিয়ে বানাবে কি না।")
                        }
                    )
                }
            }

            JarvisModelTools.TOOL_GENERATE_IMAGE -> {
                val prompt = args.optString("prompt", "").trim()
                val res = aiRepository.editOrGenerateImage(
                    prompt = prompt,
                    sourceImagePath = null,
                    sourceMimeType = null
                )
                res.fold(
                    onSuccess = { media ->
                        repository.saveMessage(
                            ChatMessageEntity(
                                role = "assistant",
                                text = media.captionText,
                                attachmentPath = media.filePath,
                                attachmentMimeType = media.mimeType,
                                attachmentName = media.displayName,
                                attachmentKind = "generated_image"
                            )
                        )
                        JSONObject()
                            .put("ok", true)
                            .put("fileName", media.displayName)
                            .put("filePath", media.filePath)
                            .put("caption", media.captionText)
                    },
                    onFailure = { err ->
                        _pendingImageBrowserFallback.value = true
                        JSONObject()
                            .put("ok", false)
                            .put("error", err.message ?: "Image generation failed.")
                            .put("suggestBrowserFallback", true)
                            .put("message", "ছবি এপিআই দিয়ে বানানো যায়নি। ব্যবহারকারীকে জিজ্ঞেস করো, ব্রাউজারে গিয়ে বানাবে কি না।")
                    }
                )
            }

            JarvisModelTools.TOOL_IMAGE_TO_VIDEO -> {
                val prompt = args.optString("prompt", "").trim()
                val sourceImg = pending?.takeIf { it.kind == "image" }
                val fallbackImg = if (sourceImg == null) findLatestImageMessage(history) else null
                val srcPath = sourceImg?.filePath ?: fallbackImg?.attachmentPath
                val srcMime = sourceImg?.mimeType ?: fallbackImg?.attachmentMimeType
                if (srcPath.isNullOrBlank()) {
                    JSONObject()
                        .put("ok", false)
                        .put("error", "No uploaded image found for image-to-video. Ask the user to attach an image first.")
                } else {
                    val res = aiRepository.generateVideo(
                        prompt = prompt,
                        sourceImagePath = srcPath,
                        sourceMimeType = srcMime
                    )
                    res.fold(
                        onSuccess = { media ->
                            repository.saveMessage(
                                ChatMessageEntity(
                                    role = "assistant",
                                    text = media.captionText,
                                    attachmentPath = media.filePath,
                                    attachmentMimeType = media.mimeType,
                                    attachmentName = media.displayName,
                                    attachmentKind = "generated_video"
                                )
                            )
                            JSONObject()
                                .put("ok", true)
                                .put("fileName", media.displayName)
                                .put("filePath", media.filePath)
                                .put("caption", media.captionText)
                        },
                        onFailure = { err ->
                            JSONObject().put("ok", false).put("error", err.message ?: "Image-to-video failed.")
                        }
                    )
                }
            }

            JarvisModelTools.TOOL_CREATE_VIDEO -> {
                val prompt = args.optString("prompt", "").trim()
                val res = aiRepository.generateVideo(
                    prompt = prompt,
                    sourceImagePath = null,
                    sourceMimeType = null
                )
                res.fold(
                    onSuccess = { media ->
                        repository.saveMessage(
                            ChatMessageEntity(
                                role = "assistant",
                                text = media.captionText,
                                attachmentPath = media.filePath,
                                attachmentMimeType = media.mimeType,
                                attachmentName = media.displayName,
                                attachmentKind = "generated_video"
                            )
                        )
                        JSONObject()
                            .put("ok", true)
                            .put("fileName", media.displayName)
                            .put("filePath", media.filePath)
                            .put("caption", media.captionText)
                    },
                    onFailure = { err ->
                        JSONObject().put("ok", false).put("error", err.message ?: "Video creation failed.")
                    }
                )
            }

            JarvisModelTools.TOOL_BUILD_APP_OR_GAME -> {
                val prompt = args.optString("prompt", "").trim()
                if (BigGameBuilder.isBigGameRequest(prompt)) {
                    var bigBuilt: BuiltWebProject? = null
                    var bigReport = ""
                    var bigErr: String? = null
                    runBigGameBuildInternal(prompt, resumeSlug = null, saveUserMessage = false) { built, report, err ->
                        bigBuilt = built
                        bigReport = report
                        bigErr = err
                    }
                    val proj = bigBuilt
                    if (proj != null) {
                        JSONObject()
                            .put("ok", true)
                            .put("isBigGame", true)
                            .put("title", proj.title)
                            .put("playUrl", proj.url)
                            .put("downloadUrl", "${proj.url}?zip=1")
                            .put("report", bigReport)
                    } else {
                        JSONObject()
                            .put("ok", false)
                            .put("error", bigErr ?: "Big game build did not complete.")
                    }
                } else {
                    var built: BuiltWebProject? = null
                    var errMsg: String? = null
                    val done = withTimeoutOrNull(45_000L) {
                        webProjectBuilder.streamBuildWebProject(prompt).collect { ev ->
                            when (ev) {
                                is WebBuildEvent.Completed -> built = ev.project
                                is WebBuildEvent.Error -> errMsg = ev.message
                                else -> Unit
                            }
                        }
                        true
                    } ?: false
                    val builtProject = built
                    if (done && builtProject != null) {
                        refreshGameExtras()
                        JSONObject()
                            .put("ok", true)
                            .put("title", builtProject.title)
                            .put("playUrl", builtProject.url)
                            .put("downloadUrl", builtProject.downloadUrl)
                    } else {
                        JSONObject()
                            .put("ok", false)
                            .put("error", errMsg ?: "App/game build timed out.")
                    }
                }
            }

            JarvisModelTools.TOOL_GET_APP_LINKS -> {
                val itemType = args.optString("item_type", "all").lowercase()
                val query = args.optString("name_query", "").lowercase().trim()
                val items = JSONArray()
                if (itemType == "all" || itemType == "game") {
                    builtProjects.value
                        .filter { query.isBlank() || it.title.lowercase().contains(query) }
                        .take(5)
                        .forEach { proj ->
                            items.put(
                                JSONObject()
                                    .put("type", "game_or_app")
                                    .put("title", proj.title)
                                    .put("playUrl", proj.url)
                                    .put("downloadUrl", proj.downloadUrl)
                            )
                        }
                }
                if (itemType == "all" || itemType == "image" || itemType == "video") {
                    history.asReversed()
                        .filter { !it.attachmentPath.isNullOrBlank() }
                        .filter {
                            itemType == "all" || it.attachmentKind.orEmpty().contains(itemType)
                        }
                        .take(5)
                        .forEach { msg ->
                            items.put(
                                JSONObject()
                                    .put("type", msg.attachmentKind ?: "media")
                                    .put("name", msg.attachmentName ?: "media")
                                    .put("savedPath", msg.attachmentPath ?: "")
                            )
                        }
                }
                JSONObject()
                    .put("ok", true)
                    .put("count", items.length())
                    .put("items", items)
            }

            JarvisModelTools.TOOL_OPEN_BROWSER_OR_URL -> {
                val target = args.optString("target", "").trim()
                val purpose = args.optString("purpose", "browse").lowercase()
                val lowerTarget = target.lowercase()
                val isLearning = purpose == "learn" ||
                    "learn" in lowerTarget ||
                    "code" in lowerTarget ||
                    "coding" in lowerTarget ||
                    "cyber" in lowerTarget ||
                    "security" in lowerTarget
                if (isLearning) {
                    initiateBrowserCodeLearning(
                        openBrowser = true,
                        speakPrompt = false,
                        preferredTopic = inferStudyPreferredTopic(lowerTarget)
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("requiresPermission", true)
                        .put("promptShown", LearningPermissionGate.FIRST_PERMISSION_PROMPT)
                        .put("message", "Permission requested: ask user first permission, then confirm once more, and wait for user's screen tap before opening Chrome.")
                } else {
                    val prepared = requestOpenBrowserWithSafetyAndTap(target)
                    prepared
                }
            }

            JarvisModelTools.TOOL_OPEN_YOUTUBE -> {
                val query = args.optString("search_query", "").trim()
                val res = phoneControlBridge.openYouTubeChecked(query) { spoken ->
                    speakOutLoudAlways(spoken)
                }
                JSONObject()
                    .put("ok", res.success)
                    .put("message", res.message)
                    .put("openedUrl", res.openedUrl)
                    .apply { if (!res.success) put("error", res.message) }
            }

            JarvisModelTools.TOOL_CONTROL_PHONE -> {
                executeControlPhoneTool(args)
            }

            JarvisModelTools.TOOL_MANAGE_MEMORY -> {
                executeManageMemoryTool(args)
            }

            JarvisModelTools.TOOL_MANAGE_KNOWLEDGE_VAULT -> {
                executeManageKnowledgeTool(args)
            }

            JarvisModelTools.TOOL_RUN_APP_DIAGNOSTICS -> {
                executeSystemDiagnosticsTool()
            }

            JarvisModelTools.TOOL_MANAGE_BACKUPS -> {
                executeManageBackupsTool(args)
            }

            JarvisModelTools.TOOL_MANAGE_STORAGE_CLEANUP -> {
                executeManageStorageTool()
            }

            JarvisModelTools.TOOL_MANAGE_STUDY_SESSION -> {
                executeManageStudyTool(args)
            }

            JarvisModelTools.TOOL_SELF_UPDATE_APP -> {
                val featureRequest = args.optString("feature_request", "").trim()
                if (featureRequest.isBlank()) {
                    JSONObject()
                        .put("ok", false)
                        .put("verified", false)
                        .put("error", "I could not add this: no feature description was provided.")
                } else {
                    requestSelfUpdate(featureRequest)
                    JSONObject()
                        .put("ok", true)
                        .put("verified", false)
                        .put("awaitingOwnerPermission", true)
                        .put("confirmationStep", "1/2")
                        .put(
                            "message",
                            "Update has NOT started yet. A pre-update diagnostic scan was queued and JARVIS is waiting for TWO clear 'yes' confirmations (1/2 and 2/2) from the owner before editing any code."
                        )
                }
            }

            JarvisModelTools.TOOL_RESPOND_TO_OWNER_PERMISSION -> {
                executeOwnerPermissionResponseTool(args)
            }

            else -> JSONObject()
                .put("ok", false)
                .put("missing", "No built-in function named '$name' exists in this system.")
                .put("error", "Unknown function: $name")
        }
    }

    private suspend fun buildSystemCapabilitiesReport(requestedTask: String): JSONObject {
        val app = getApplication<Application>()
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netOk = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val micOk = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val accOk = JarvisAccessibilityService.instance != null
        val ghCfg = gitHubStore.config.value
        val selfUpdateReady = selfMaintenance.isWritableTargetConfigured() ||
            (ghCfg.hasRepoTarget && gitHubStore.getTokenResult().isSuccess)
        val storage = storageCleanupManager.getStorageStatus()

        val missing = JSONArray()
        if (!hasApiKey.value) missing.put("Gemini API Key (missing in Settings)")
        if (!netOk) missing.put("Internet connection")
        if (!accOk) missing.put("Android Accessibility permission ('JARVIS AI Phone Control' in Settings > Accessibility) for reading screen, tapping, typing, scrolling, back/home")
        if (!micOk) missing.put("Microphone permission (RECORD_AUDIO)")
        if (!selfUpdateReady) missing.put("Writable local Android workspace or GitHub owner/repo + token for app self-updates")

        val pendingList = JSONArray()
        if (_learningPermissionStep.value != LearningPermissionStep.NONE) {
            pendingList.put("browser_learning:${_learningPermissionStep.value.name}")
        }
        if (_pendingDeleteFile.value != null) {
            pendingList.put("delete_file:${_pendingDeleteFile.value?.name}")
        }
        if (pendingProblemFix.value != null) {
            pendingList.put("fix_problem:${pendingProblemFix.value?.title}")
        }
        if (pendingSuggestion.value != null) {
            pendingList.put("feature_suggestion:${pendingSuggestion.value?.title}")
        }
        if (pendingUpdateApproval.value != null) {
            pendingList.put("self_update:${pendingUpdateApproval.value?.description}")
        }

        val fnArray = JSONArray()
        JarvisModelTools.ALL_TOOL_NAMES.forEach { fnArray.put(it) }

        return JSONObject()
            .put("ok", true)
            .put("requestedTask", requestedTask)
            .put("registeredFunctions", fnArray)
            .put("hasApiKey", hasApiKey.value)
            .put("internetConnected", netOk)
            .put("accessibilityConnected", accOk)
            .put("micPermissionGranted", micOk)
            .put("selfUpdateReady", selfUpdateReady)
            .put("storageLow", storage.isLowStorage)
            .put("freeStorageBytes", storage.freeBytes)
            .put("builtProjectsCount", builtProjects.value.size)
            .put("savedBackupsCount", maintenanceBackups.value.size)
            .put("pendingApprovals", pendingList)
            .put("missingPrerequisites", missing)
    }

    private fun executeControlPhoneTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "").lowercase().trim()
        val targetText = args.optString("target_text", "").trim()
        val inputText = args.optString("input_text", "").trim()

        if (action == "open_accessibility_settings") {
            phoneControlBridge.openAccessibilitySettings()
            return JSONObject()
                .put("ok", true)
                .put("action", action)
                .put("message", "Opened Android Accessibility Settings so the owner can enable JARVIS AI Phone Control.")
        }

        if (!phoneControlBridge.isAccessibilityEnabled()) {
            val res = phoneControlBridge.readScreen()
            return JSONObject()
                .put("ok", false)
                .put("action", action)
                .put("missing", "Android Accessibility permission ('JARVIS AI Phone Control') is not enabled in Settings > Accessibility.")
                .put("error", res.message)
        }

        val res = when (action) {
            "read_screen" -> phoneControlBridge.readScreen()
            "tap" -> {
                if (targetText.isBlank()) {
                    PhoneActionResult(false, "Missing target_text to tap on screen.")
                } else {
                    phoneControlBridge.tapElement(targetText)
                }
            }
            "type_text" -> {
                if (inputText.isBlank()) {
                    PhoneActionResult(false, "Missing input_text to type.")
                } else {
                    phoneControlBridge.typeText(inputText, targetText.ifBlank { null })
                }
            }
            "scroll_down" -> phoneControlBridge.scrollScreenDown()
            "back" -> phoneControlBridge.navigateBack()
            "home" -> phoneControlBridge.navigateHome()
            else -> PhoneActionResult(false, "Unsupported control_phone action: '$action'. Allowed: read_screen, tap, type_text, scroll_down, back, home, open_accessibility_settings.")
        }
        if (action == "read_screen" && res.success) {
            _screenSummary.value = res.message
        }
        return JSONObject()
            .put("ok", res.success)
            .put("action", action)
            .put("message", res.message)
            .apply { if (!res.success) put("error", res.message) }
    }

    private fun executeManageMemoryTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "search").lowercase().trim()
        val contentOrQuery = args.optString("content_or_query", "").trim()
        return when (action) {
            "remember" -> {
                if (contentOrQuery.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Nothing provided to remember.")
                } else {
                    memoryNotesManager.appendOwnerInstruction(contentOrQuery)
                    JSONObject()
                        .put("ok", true)
                        .put("action", "remember")
                        .put("saved", contentOrQuery)
                }
            }
            "search" -> {
                val contextText = memoryNotesManager.buildMemoryPromptContext(contentOrQuery, maxLogChars = 2500)
                JSONObject()
                    .put("ok", true)
                    .put("action", "search")
                    .put("memoryNotes", contextText.ifBlank { "No saved memories matched yet." })
            }
            "forget" -> {
                if (contentOrQuery.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Specify what topic to forget.")
                } else {
                    val count = memoryNotesManager.forgetMatchingMemories(contentOrQuery)
                    JSONObject()
                        .put("ok", true)
                        .put("action", "forget")
                        .put("removedCount", count)
                }
            }
            "forget_all" -> {
                memoryNotesManager.clearAllNotes()
                JSONObject()
                    .put("ok", true)
                    .put("action", "forget_all")
                    .put("message", "Cleared all persistent memory notes.")
            }
            else -> JSONObject()
                .put("ok", false)
                .put("error", "Unknown manage_memory action '$action'. Use remember, search, forget, or forget_all.")
        }
    }

    private suspend fun executeManageKnowledgeTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "search_notes").lowercase().trim()
        val query = args.optString("query", "").trim()
        return when (action) {
            "search_notes" -> {
                val notes = if (query.isBlank()) {
                    repository.getAllNotesOnce().takeLast(5)
                } else {
                    repository.findRelevantNotes(query, limit = 5)
                }
                val arr = JSONArray()
                notes.forEach { n ->
                    arr.put(
                        JSONObject()
                            .put("id", n.id)
                            .put("title", n.title)
                            .put("topic", n.topic)
                            .put("summary", n.summary)
                            .put("verified", n.isTestedOrVerified)
                    )
                }
                JSONObject()
                    .put("ok", true)
                    .put("count", arr.length())
                    .put("notes", arr)
            }
            "save_note" -> {
                val title = args.optString("title", "").trim()
                val topic = args.optString("topic", "Kotlin").trim().ifBlank { "Kotlin" }
                val summary = args.optString("summary", "").trim()
                val code = args.optString("code_snippet", "").trim()
                if (title.isBlank() || summary.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Both title and summary are required for save_note.")
                } else {
                    val now = System.currentTimeMillis()
                    val noteId = repository.saveNote(
                        KnowledgeNoteEntity(
                            title = title,
                            topic = topic,
                            summary = summary,
                            codeSnippet = code,
                            sourceUrl = "",
                            sourceName = "Jarvis Assistant",
                            isTestedOrVerified = false,
                            createdAt = now,
                            updatedAt = now
                        )
                    )
                    JSONObject()
                        .put("ok", true)
                        .put("noteId", noteId)
                        .put("title", title)
                        .put("topic", topic)
                }
            }
            "search_docs" -> {
                if (query.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Search query is required for search_docs.")
                } else {
                    val res = docSearchService.searchOnlineDocs(query) { _, isSafe, _ ->
                        speakOutLoudAlways(
                            if (isSafe) WebsiteSafetyChecker.SPEECH_SITE_SAFE else WebsiteSafetyChecker.SPEECH_SITE_UNSAFE
                        )
                    }
                    res.fold(
                        onSuccess = { docs ->
                            _onlineResults.value = docs
                            val arr = JSONArray()
                            docs.take(4).forEach { d ->
                                arr.put(
                                    JSONObject()
                                        .put("title", d.title)
                                        .put("topic", d.topic)
                                        .put("summary", d.summary.take(280))
                                        .put("sourceName", d.sourceName)
                                        .put("sourceUrl", d.sourceUrl)
                                )
                            }
                            JSONObject()
                                .put("ok", true)
                                .put("count", arr.length())
                                .put("results", arr)
                        },
                        onFailure = { err ->
                            JSONObject().put("ok", false).put("error", err.message ?: "Online doc search failed.")
                        }
                    )
                }
            }
            else -> JSONObject()
                .put("ok", false)
                .put("error", "Unknown manage_knowledge_vault action '$action'. Use search_notes, save_note, or search_docs.")
        }
    }

    private suspend fun executeSystemDiagnosticsTool(): JSONObject {
        val app = getApplication<Application>()
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netOk = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val micOk = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val report = diagnosticsMonitor.runFastSystemCheck(
            hasApiKey = hasApiKey.value,
            isNetworkConnected = netOk,
            isAccessibilityConnected = isAccessibilityConnected.value,
            hasMicPermission = micOk,
            isSpeechAvailable = voiceInputManager.isAvailable(),
            memoryNotesBytes = memoryNotesManager.getFileSizeBytes()
        )
        val aiRepairSummary = if (hasApiKey.value && netOk) {
            aiRepository.autoDiagnoseAndRepairAiSystem().fold(
                onSuccess = { it.summary },
                onFailure = { it.message ?: "AI self-check failed" }
            )
        } else {
            ""
        }
        val summary = selfMaintenance.summarizeFastSystemCheck(report)
        val firstFixable = report.problems.firstOrNull {
            it.id != "no_internet" && it.id != "missing_api_key" && it.id != "missing_mic_permission"
        }
        if (firstFixable != null) {
            selfMaintenance.queueProblemForPermission(firstFixable)
        }
        return JSONObject()
            .put("ok", true)
            .put("elapsedMs", report.elapsedMs)
            .put("problemCount", report.problems.size)
            .put("summary", summary)
            .apply {
                if (aiRepairSummary.isNotBlank()) put("aiSystemSummary", aiRepairSummary)
            }
            .put("awaitingOwnerPermissionToFix", firstFixable != null)
            .apply {
                if (firstFixable != null) {
                    put("pendingFixTitle", firstFixable.title)
                    put("askOwner", "Fix '${firstFixable.title}'? Ask the owner for yes or no.")
                }
            }
    }

    private suspend fun executeManageBackupsTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "list_backups").lowercase().trim()
        val labelOrId = args.optString("label_or_id", "").trim()
        return when (action) {
            "create_backup" -> {
                val res = selfMaintenance.createBackupSnapshot(labelOrId.ifBlank { "Jarvis Voice Backup" })
                res.fold(
                    onSuccess = { bk ->
                        JSONObject()
                            .put("ok", true)
                            .put("backupId", bk.id)
                            .put("label", bk.label)
                            .put("gitBranch", bk.gitBranchName)
                    },
                    onFailure = { err ->
                        JSONObject().put("ok", false).put("error", err.message ?: "Backup creation failed.")
                    }
                )
            }
            "list_backups" -> {
                val arr = JSONArray()
                maintenanceBackups.value.forEach { bk ->
                    arr.put(
                        JSONObject()
                            .put("id", bk.id)
                            .put("label", bk.label)
                            .put("gitBranch", bk.gitBranchName)
                            .put("createdAtMs", bk.createdAtMs)
                    )
                }
                JSONObject()
                    .put("ok", true)
                    .put("count", arr.length())
                    .put("backups", arr)
            }
            "restore_backup" -> {
                val target = if (labelOrId.isBlank()) {
                    maintenanceBackups.value.firstOrNull()
                } else {
                    maintenanceBackups.value.firstOrNull {
                        it.id.equals(labelOrId, ignoreCase = true) ||
                            it.label.contains(labelOrId, ignoreCase = true)
                    }
                }
                if (target == null) {
                    JSONObject().put("ok", false).put("error", "No matching backup found to restore.")
                } else {
                    selfMaintenance.restoreBackup(target).fold(
                        onSuccess = { msg -> JSONObject().put("ok", true).put("message", msg) },
                        onFailure = { err -> JSONObject().put("ok", false).put("error", err.message ?: "Backup restore failed.") }
                    )
                }
            }
            else -> JSONObject()
                .put("ok", false)
                .put("error", "Unknown manage_backups action '$action'. Use create_backup, list_backups, or restore_backup.")
        }
    }

    private fun executeManageStorageTool(): JSONObject {
        val status = storageCleanupManager.getStorageStatus()
        _storageStatus.value = status
        val files = storageCleanupManager.scanDisposableFiles()
            .filter { it.absolutePath !in ignoredFilesForSession }
        _disposableFiles.value = files

        val first = files.firstOrNull()
        if (first != null && _pendingDeleteFile.value == null) {
            _pendingDeleteFile.value = first
        }
        return JSONObject()
            .put("ok", true)
            .put("isLowStorage", status.isLowStorage)
            .put("freeSpaceFormatted", storageCleanupManager.formatBytes(status.freeBytes))
            .put("cleanableFileCount", files.size)
            .put("awaitingOwnerPermissionToDelete", first != null)
            .apply {
                if (first != null) {
                    put("candidateFile", first.name)
                    put("candidateSize", storageCleanupManager.formatBytes(first.sizeBytes))
                    put("candidateCategory", first.category)
                    put("askOwner", "Ask owner permission ('yes' or 'no') before deleting '${first.name}'.")
                }
            }
    }

    private fun executeManageStudyTool(args: JSONObject): JSONObject {
        val action = args.optString("action", "status").lowercase().trim()
        return when (action) {
            "status" -> {
                val base = JSONObject()
                    .put("ok", true)
                    .put("learningPermissionStep", _learningPermissionStep.value.name)
                when (val st = studyState.value) {
                    is AutonomousStudyState.Idle -> base
                        .put("state", "idle")
                        .put("isRunning", false)
                        .put("isPaused", false)
                    is AutonomousStudyState.Studying -> base
                        .put("state", "studying")
                        .put("isRunning", true)
                        .put("isPaused", false)
                        .put("courseName", st.courseName)
                        .put("currentTitle", st.currentTitle)
                        .put("learnedCount", st.totalLearnedCount)
                    is AutonomousStudyState.Paused -> base
                        .put("state", "paused")
                        .put("isRunning", false)
                        .put("isPaused", true)
                        .put("courseName", st.courseName)
                        .put("currentTitle", st.currentTitle)
                        .put("learnedCount", st.totalLearnedCount)
                    is AutonomousStudyState.Completed -> base
                        .put("state", "completed")
                        .put("isRunning", false)
                        .put("isPaused", false)
                        .put("courseName", st.courseName)
                    is AutonomousStudyState.Error -> base
                        .put("state", "error")
                        .put("isRunning", false)
                        .put("isPaused", false)
                        .put("error", st.message)
                }
            }
            "pause" -> {
                pauseAutonomousStudy()
                JSONObject().put("ok", true).put("message", "Autonomous coding study paused.")
            }
            "stop" -> {
                stopAutonomousStudy(speakFinalMessage = false)
                JSONObject().put("ok", true).put("message", AutonomousLearnerEngine.COMPLETION_FINAL_MESSAGE)
            }
            "list_verified_updates" -> {
                val summary = selfMaintenance.getLatestVerifiedAdditionsSummary()
                JSONObject().put("ok", true).put("summary", summary)
            }
            else -> JSONObject()
                .put("ok", false)
                .put("error", "Unknown manage_study_session action '$action'. Use status, pause, stop, or list_verified_updates.")
        }
    }

    private suspend fun executeOwnerPermissionResponseTool(args: JSONObject): JSONObject {
        val decision = args.optString("decision", "").lowercase().trim()
        val isYes = decision in listOf("yes", "y", "approve", "approved", "true", "হ্যাঁ")
        val isNo = decision in listOf("no", "n", "cancel", "decline", "denied", "false", "না")
        if (!isYes && !isNo) {
            return JSONObject().put("ok", false).put("error", "Specify decision as 'yes' or 'no'.")
        }

        if (_pendingImageBrowserFallback.value) {
            _pendingImageBrowserFallback.value = false
            return if (isYes) {
                val res = requestOpenBrowserWithSafetyAndTap(
                    urlOrQuery = IMAGE_FALLBACK_URL,
                    fallbackCandidates = IMAGE_FALLBACK_URLS
                )
                if (!res.optBoolean("ok", false)) {
                    postAssistantSystemNote("কোনো ছবি তৈরির সাইট নিরাপদে খোলা যায়নি।", speak = canUseLocalTts())
                }
                res.put("target", "image_browser_fallback")
            } else {
                JSONObject()
                    .put("ok", true)
                    .put("target", "image_browser_fallback")
                    .put("approved", false)
            }
        }

        if (_learningPermissionStep.value != LearningPermissionStep.NONE) {
            respondToLearningPermission(approved = isYes, fromScreenTap = false)
            return JSONObject()
                .put("ok", true)
                .put("target", "browser_learning")
                .put("currentStep", _learningPermissionStep.value.name)
                .put(
                    "message",
                    if (isYes) {
                        "Owner confirmed. Still waiting for the owner's manual screen tap before opening Chrome."
                    } else {
                        "Cancelled browser learning."
                    }
                )
        }

        if (_pendingDeleteFile.value != null) {
            val targetName = _pendingDeleteFile.value?.name.orEmpty()
            if (isYes) confirmPendingFileDeletion() else declinePendingFileDeletion()
            return JSONObject()
                .put("ok", true)
                .put("target", "file_deletion")
                .put("fileName", targetName)
                .put("approved", isYes)
                .put("message", if (isYes) "Deleted '$targetName'." else "Kept '$targetName' untouched.")
        }

        val pendingProblem = pendingProblemFix.value
        if (pendingProblem != null) {
            selfMaintenance.queueProblemForPermission(pendingProblem)
            return when (val decision = selfMaintenance.respondToProblemFixPermission(approved = isYes)) {
                is ProblemPermissionDecision.Cancelled -> {
                    _snackbarMessage.value = decision.message
                    postAssistantSystemNote(decision.message, speak = false)
                    JSONObject().put("ok", true).put("target", "problem_fix").put("approved", false)
                }
                is ProblemPermissionDecision.AlreadyFixed -> {
                    _snackbarMessage.value = decision.message
                    postAssistantSystemNote(decision.message, speak = false)
                    JSONObject().put("ok", true).put("target", "problem_fix").put("alreadyFixed", true).put("message", decision.message)
                }
                is ProblemPermissionDecision.AskConfirmation -> {
                    postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
                    JSONObject()
                        .put("ok", true)
                        .put("verified", false)
                        .put("target", "problem_fix")
                        .put("confirmationStep", "2/2")
                        .put("message", decision.promptText)
                }
                is ProblemPermissionDecision.ApprovedToFix -> {
                    if (decision.problem.id == "accessibility_disabled") {
                        val backup = selfMaintenance.createBackupSnapshot("Before opening Accessibility settings").getOrNull()
                        diagnosticsMonitor.resolveProblem(decision.problem.id)
                        memoryNotesManager.appendOwnerDecision("Fix problem (${decision.problem.title})", approved = true)
                        memoryNotesManager.appendSelfUpdateLog(
                            kind = "Bug Fix (${decision.problem.title})",
                            summary = "Opened Android Accessibility settings for owner.",
                            backupRef = backup?.id.orEmpty(),
                            outcome = "Fix finished."
                        )
                        phoneControlBridge.openAccessibilitySettings()
                        JSONObject()
                            .put("ok", true)
                            .put("target", "problem_fix")
                            .put("message", "Opened Accessibility settings so the owner can enable JARVIS AI Phone Control.")
                    } else {
                        when (val res = selfMaintenance.executeApprovedProblemFix(decision.problem)) {
                            is MaintenanceStatus.Finished -> JSONObject()
                                .put("ok", true)
                                .put("verified", true)
                                .put("target", "problem_fix")
                                .put("message", res.bengaliReport.ifBlank { res.message })
                                .put("summary", res.simpleSummary)
                            is MaintenanceStatus.Failed -> JSONObject()
                                .put("ok", false)
                                .put("verified", false)
                                .put("target", "problem_fix")
                                .put("error", res.bengaliReport.ifBlank { res.message })
                            else -> JSONObject()
                                .put("ok", false)
                                .put("target", "problem_fix")
                                .put("error", "Problem fix did not complete.")
                        }
                    }
                }
                ProblemPermissionDecision.NotHandled -> JSONObject().put("ok", false).put("error", "No pending problem fix.")
            }
        }

        val pendingSug = pendingSuggestion.value
        if (pendingSug != null) {
            return if (!isYes) {
                declinePendingSuggestion()
                JSONObject().put("ok", true).put("target", "feature_suggestion").put("approved", false)
            } else {
                val promptMsg = queueAcceptedSuggestionForSecondConfirmation()
                    ?: return JSONObject().put("ok", false).put("error", "No pending feature suggestion.")
                JSONObject()
                    .put("ok", true)
                    .put("verified", false)
                    .put("target", "feature_suggestion")
                    .put("confirmationStep", "2/2")
                    .put("message", promptMsg)
            }
        }

        val pendingUpdate = pendingUpdateApproval.value
        if (pendingUpdate != null) {
            return when (val decision = selfMaintenance.respondToPendingUpdatePermission(approved = isYes)) {
                is UpdatePermissionDecision.Cancelled -> {
                    _snackbarMessage.value = decision.message
                    postAssistantSystemNote(decision.message, speak = false)
                    JSONObject().put("ok", true).put("target", "self_update").put("approved", false)
                }
                is UpdatePermissionDecision.AlreadyFixed -> {
                    _snackbarMessage.value = decision.message
                    postAssistantSystemNote(decision.message, speak = false)
                    JSONObject().put("ok", true).put("target", "self_update").put("alreadyFixed", true).put("message", decision.message)
                }
                is UpdatePermissionDecision.AskConfirmation -> {
                    postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
                    JSONObject()
                        .put("ok", true)
                        .put("verified", false)
                        .put("target", "self_update")
                        .put("confirmationStep", "2/2")
                        .put("message", decision.promptText)
                }
                is UpdatePermissionDecision.ApprovedToRun -> {
                    val outcome = selfMaintenance.executeApprovedSelfUpdateWithRecovery(
                        updateDescription = decision.request.description,
                        correctionEngine = selfCorrectionEngine
                    )
                    handleSelfUpdateOutcome(outcome)
                    val finished = outcome.finalValue
                    val verified = finished != null && finished.targetFile.isNotBlank() && finished.verificationProof.isNotBlank()
                    JSONObject()
                        .put("ok", verified)
                        .put("verified", verified)
                        .put("target", "self_update")
                        .apply {
                            if (verified && finished != null) {
                                put("message", finished.bengaliReport.ifBlank { finished.message })
                                put("summary", finished.simpleSummary)
                                put("targetFile", finished.targetFile)
                            } else {
                                put("error", outcome.lastError.ifBlank { outcome.spokenMessage })
                            }
                        }
                }
                UpdatePermissionDecision.NotHandled -> JSONObject().put("ok", false).put("error", "No pending self-update.")
            }
        }

        return JSONObject()
            .put("ok", false)
            .put("error", "No pending owner permission request is waiting right now.")
    }

    private suspend fun requestOpenBrowserWithSafetyAndTap(
        urlOrQuery: String,
        fallbackCandidates: List<String>? = null
    ): JSONObject {
        val candidates = if (fallbackCandidates != null) {
            fallbackCandidates.map { websiteSafetyChecker.normalizeInputToCandidateUrl(it) }.distinct()
        } else {
            val primary = websiteSafetyChecker.normalizeInputToCandidateUrl(urlOrQuery)
            listOf(
                primary,
                "https://duckduckgo.com/?q=${java.net.URLEncoder.encode(urlOrQuery.ifBlank { "programming" }, "UTF-8")}",
                "https://developer.mozilla.org/en-US/search?q=${java.net.URLEncoder.encode(urlOrQuery.ifBlank { "programming" }, "UTF-8")}"
            ).distinct()
        }

        for (candidate in candidates) {
            val safety = websiteSafetyChecker.checkWebsiteBeforeOpening(candidate, "browsing")
            if (safety.isVerifiedHttpsSafe) {
                speakOutLoudAlways(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                _pendingExternalUrl.value = safety.checkedUrl
                _pendingExternalActionDescription.value = if (safety.requiresHumanVerification) {
                    "নিরাপদ লগইন সাইট যাচাই সম্পন্ন (${safety.checkedUrl})। ক্যাপচা/ওটিপি/হিউম্যান চেক রয়েছে — অনুগ্রহ করে সেটি নিজে সম্পন্ন করুন।"
                } else {
                    "নিরাপদ সাইট যাচাই সম্পন্ন (${safety.checkedUrl})। Chrome ব্রাউজার খুলতে নিচে ট্যাপ করুন।"
                }
                if (safety.requiresHumanVerification) {
                    postAssistantSystemNote(safety.reason, speak = canUseLocalTts())
                }
                return JSONObject()
                    .put("ok", true)
                    .put("safeUrl", safety.checkedUrl)
                    .put("awaitingScreenTap", true)
                    .put("requiresHumanVerification", safety.requiresHumanVerification)
                    .put(
                        "message",
                        if (safety.requiresHumanVerification) {
                            "Safe login site verified, but a CAPTCHA, phone code, or human check requires the user to complete that step."
                        } else {
                            "Site verified safe. Waiting for the user to confirm and tap on screen to open Chrome."
                        }
                    )
            } else {
                speakOutLoudAlways(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
            }
        }
        return JSONObject()
            .put("ok", false)
            .put("error", "Checked sites were unsafe, phishing, or suspicious, so browser was NOT opened.")
    }

    fun hasSavedLoginCredentials(): Boolean = loginCredentialStore.hasSavedCredentials()

    fun saveLoginCredentials(email: String, password: String): Boolean {
        return loginCredentialStore.saveCredentials(email, password)
    }

    fun clearLoginCredentials() {
        loginCredentialStore.clearCredentials()
    }

    /**
     * Attempts safe automatic login ONLY after [websiteSafetyChecker] returns a verified safe HTTPS result.
     * Stops immediately for CAPTCHA, phone code (OTP/2FA), or human checks, and NEVER logs or displays credentials.
     */
    fun performSafeAutoLoginIfVerified(safetyResult: WebsiteSafetyResult): AutoLoginStepResult {
        val creds = loginCredentialStore.getCredentials()
        val driver = JarvisAccessibilityService.instance?.let { AccessibilityAutoLoginDriver(it) }
        val result = SafeAutoLoginHelper.performSafeAutoLogin(
            safetyResult = safetyResult,
            savedEmail = creds?.email,
            savedPassword = creds?.password,
            driver = driver
        )
        when (result) {
            is AutoLoginStepResult.StoppedForHumanCheck -> {
                postAssistantSystemNote(result.reason, speak = canUseLocalTts())
            }
            is AutoLoginStepResult.BlockedUnsafe -> {
                postAssistantSystemNote(
                    "নিরাপত্তা যাচাইয়ে লগইন পেজটি ব্লক করা হয়েছে: ${result.reason}",
                    speak = canUseLocalTts()
                )
            }
            is AutoLoginStepResult.Completed -> {
                postAssistantSystemNote(result.message, speak = false)
            }
            is AutoLoginStepResult.NoCredentialsSaved,
            is AutoLoginStepResult.Unavailable -> Unit
        }
        return result
    }

    companion object {
        private const val VOICE_DUPLICATE_DEBOUNCE_MS = 1600L
        const val IMAGE_FALLBACK_URL = "https://perchance.org/ai-text-to-image-generator"
        val IMAGE_FALLBACK_URLS = listOf(
            IMAGE_FALLBACK_URL,
            "https://raphael.app/"
        )

        fun isSpeculativeMatch(speculative: String, finalSpeech: String): Boolean {
            val stripPunct = Regex("[\\p{P}\\p{S}]")
            val a = speculative.replace(stripPunct, " ").trim().lowercase().replace(Regex("\\s+"), " ")
            val b = finalSpeech.replace(stripPunct, " ").trim().lowercase().replace(Regex("\\s+"), " ")
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b) return true
            val aTokens = a.split(' ').filter { it.isNotBlank() }
            val bTokens = b.split(' ').filter { it.isNotBlank() }
            if (bTokens.isEmpty()) return false
            val common = aTokens.count { it in bTokens }
            return common.toFloat() / bTokens.size.toFloat() >= 0.85f &&
                kotlin.math.abs(aTokens.size - bTokens.size) <= 1
        }
    }

    fun askAboutNote(note: KnowledgeNoteEntity) {
        val prompt = "${note.title} সম্পর্কে বাংলায় ব্যাখ্যা ও কোটলিন কোড দাও"
        sendUserMessage(prompt)
    }

    fun speakMessage(message: ChatMessageEntity) {
        if (isLiveChatActive()) {
            speechCoordinator.onLiveVoiceActivated()
            return
        }
        speechCoordinator.speakOnce("msg_${message.id}", message.text)
    }

    fun stopSpeaking() {
        speechCoordinator.stopAll("user_stop")
        if (!isLiveChatActive()) {
            voiceInputManager.resumeAfterAssistantOutput()
        }
    }

    fun clearAssistantError() {
        _assistantError.value = null
    }

    fun clearChatHistory() {
        viewModelScope.launch {
            activeGenerationJob?.cancel()
            speechCoordinator.stopAll("clear_chat")
            repository.clearMessages()
            _snackbarMessage.value = "কথোপকথনের ইতিহাস মুছে ফেলা হয়েছে।"
        }
    }

    fun updateVaultSearchQuery(query: String) {
        _vaultSearchQuery.value = query
    }

    fun selectTopic(topic: String) {
        _selectedTopic.value = topic
    }

    fun updateOnlineQuery(query: String) {
        _onlineQuery.value = query
    }

    fun requestOnlineDocSearch(query: String = _onlineQuery.value) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            _onlineSearchError.value = "সার্চ করার জন্য একটি কোডিং বিষয় বা অফিসিয়াল URL লিখুন।"
            return
        }
        _onlineQuery.value = trimmed
        if (userSettings.value.askBeforeOnlineSearch) {
            _pendingOnlineSearchQuery.value = trimmed
        } else {
            executeOnlineSearch(trimmed)
        }
    }

    fun confirmOnlineDocSearch(rememberChoice: Boolean = false) {
        val query = _pendingOnlineSearchQuery.value ?: return
        _pendingOnlineSearchQuery.value = null
        if (rememberChoice) {
            preferences.setAskBeforeOnlineSearch(false)
        }
        executeOnlineSearch(query)
    }

    fun dismissOnlineDocSearchPrompt() {
        _pendingOnlineSearchQuery.value = null
    }

    private fun executeOnlineSearch(query: String) {
        if (_isSearchingOnline.value) return
        launchBackgroundTask("Online Docs Search") {
            _isSearchingOnline.value = true
            _onlineSearchError.value = null
            try {
                val result = docSearchService.searchOnlineDocs(
                    query = query,
                    onSiteSafetyVerdict = { _, isSafe, _ ->
                        if (!isSafe) {
                            speakOutLoudAlways(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                        }
                    }
                )
                result.onSuccess { items ->
                    _onlineResults.value = items
                    if (items.any { it.fromOfflineCache }) {
                        _snackbarMessage.value = "অফলাইন ক্যাশ থেকে সংরক্ষিত ফলাফল দেখানো হচ্ছে।"
                    }
                }.onFailure { err ->
                    val localFallback = repository.findRelevantNotes(query, limit = 5).map { note ->
                        DocSearchResult(
                            title = note.title,
                            topic = note.topic,
                            summary = note.summary,
                            codeSnippet = note.codeSnippet,
                            sourceUrl = note.sourceUrl,
                            sourceName = note.sourceName.ifBlank { "Local Vault" },
                            fromOfflineCache = true
                        )
                    }
                    if (localFallback.isNotEmpty()) {
                        _onlineResults.value = localFallback
                        _onlineSearchError.value = null
                        _snackbarMessage.value = "ইন্টারনেট পাওয়া যায়নি — লোকাল নলেজ ভল্ট থেকে ${localFallback.size} টি নোট দেখানো হচ্ছে।"
                    } else {
                        _onlineSearchError.value = err.localizedMessage ?: "অনলাইন ডকুমেন্টেশন সার্চ ব্যর্থ হয়েছে।"
                    }
                }
            } finally {
                _isSearchingOnline.value = false
            }
        }
    }

    fun saveOnlineResultToVault(item: DocSearchResult) {
        viewModelScope.launch {
            repository.saveNote(
                KnowledgeNoteEntity(
                    title = item.title,
                    topic = item.topic,
                    summary = item.summary,
                    codeSnippet = item.codeSnippet,
                    sourceUrl = item.sourceUrl,
                    sourceName = item.sourceName,
                    isTestedOrVerified = false
                )
            )
            _snackbarMessage.value = "\"${item.title}\" লোকাল নলেজ ভল্টে সেভ হয়েছে।"
        }
    }

    fun saveManualNote(
        existingId: Long?,
        title: String,
        topic: String,
        summary: String,
        codeSnippet: String,
        sourceUrl: String,
        sourceName: String,
        isVerified: Boolean
    ) {
        if (title.isBlank() || summary.isBlank()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (existingId != null && existingId > 0L) {
                repository.updateNote(
                    KnowledgeNoteEntity(
                        id = existingId,
                        title = title.trim(),
                        topic = topic.trim().ifBlank { "Kotlin" },
                        summary = summary.trim(),
                        codeSnippet = codeSnippet.trim(),
                        sourceUrl = sourceUrl.trim(),
                        sourceName = sourceName.trim().ifBlank { "Local Note" },
                        isTestedOrVerified = isVerified,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                _snackbarMessage.value = "নোট আপডেট করা হয়েছে।"
            } else {
                repository.saveNote(
                    KnowledgeNoteEntity(
                        title = title.trim(),
                        topic = topic.trim().ifBlank { "Kotlin" },
                        summary = summary.trim(),
                        codeSnippet = codeSnippet.trim(),
                        sourceUrl = sourceUrl.trim(),
                        sourceName = sourceName.trim().ifBlank { "Local Note" },
                        isTestedOrVerified = isVerified,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                _snackbarMessage.value = "নতুন নোট লোকাল ভল্টে সংরক্ষিত হয়েছে।"
            }
        }
    }

    fun toggleNoteVerified(note: KnowledgeNoteEntity) {
        viewModelScope.launch {
            repository.updateNote(
                note.copy(
                    isTestedOrVerified = !note.isTestedOrVerified,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun deleteNote(noteId: Long) {
        viewModelScope.launch {
            repository.deleteNote(noteId)
            _snackbarMessage.value = "নোট মুছে ফেলা হয়েছে।"
        }
    }

    fun clearAllNotes() {
        viewModelScope.launch {
            repository.clearNotes()
            _snackbarMessage.value = "সব সংরক্ষিত নোট মুছে ফেলা হয়েছে।"
        }
    }

    fun requestOpenExternalUrl(url: String, description: String = "সোর্স লিংক ব্রাউজারে খুলতে চান?") {
        if (url.isBlank()) return
        if (userSettings.value.askBeforeExternalApp) {
            _pendingExternalUrl.value = url
            _pendingExternalActionDescription.value = description
        } else {
            _pendingExternalUrl.value = url
            _pendingExternalActionDescription.value = null
        }
    }

    fun consumePendingExternalUrl(): String? {
        val url = _pendingExternalUrl.value
        _pendingExternalUrl.value = null
        _pendingExternalActionDescription.value = null
        return url
    }

    fun dismissExternalUrlPrompt() {
        _pendingExternalUrl.value = null
        _pendingExternalActionDescription.value = null
    }

    fun setDarkHudTheme(enabled: Boolean) = preferences.setDarkHudTheme(enabled)
    fun setAutoSpeakReplies(enabled: Boolean) = preferences.setAutoSpeakReplies(enabled)
    fun setContinuousVoiceMode(enabled: Boolean) = preferences.setContinuousVoiceMode(enabled)
    fun setLiveVoiceMode(enabled: Boolean) {
        preferences.setLiveVoiceMode(enabled)
        if (enabled) {
            speechCoordinator.onLiveVoiceActivated()
            voiceInputManager.stopSession()
        } else {
            liveVoiceManager.stopSession()
            aiRepository.prewarmVoiceConnection()
        }
    }
    fun setSpeechRate(rate: Float) {
        preferences.setSpeechRate(rate)
        speechCoordinator.setSpeechRate(rate)
    }
    fun setVoiceSensitivity(sensitivity: Float) {
        preferences.setVoiceSensitivity(sensitivity)
        voiceInputManager.setSensitivity(sensitivity)
    }
    val isWaitingForMoreSpeech: StateFlow<Boolean> = voiceInputManager.isWaitingForMoreSpeech

    fun setPatientListeningEnabled(enabled: Boolean) {
        preferences.setPatientListeningEnabled(enabled)
        voiceInputManager.setPatientListeningEnabled(enabled)
    }

    fun clearWaitingForMoreSpeechIndicator() {
        voiceInputManager.clearWaitingForMoreSpeech()
    }
    fun setAskBeforeOnlineSearch(enabled: Boolean) = preferences.setAskBeforeOnlineSearch(enabled)
    fun setAskBeforeExternalApp(enabled: Boolean) = preferences.setAskBeforeExternalApp(enabled)

    private fun isLiveChatActive(): Boolean {
        val state = liveVoiceManager.state.value
        return liveVoiceManager.isActive() ||
            liveVoiceManager.isSpeaking() ||
            (state !is LiveVoiceState.Idle && state !is LiveVoiceState.Error)
    }

    private fun canUseLocalTts(): Boolean {
        return userSettings.value.autoSpeakReplies && !isLiveChatActive()
    }

    private fun startLiveVoiceSessionWithMemory() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        _isGenerating.value = false
        _streamingReplyText.value = ""
        voiceInputManager.stopSession()
        speechCoordinator.onLiveVoiceActivated()

        _backgroundVoiceActive.value = true
        JarvisVoiceForegroundService.startOrUpdate(
            getApplication(),
            "Connecting live voice — tap Stop to turn off"
        )

        liveVoiceManager.startSession(
            historyProvider = { repository.getAllMessagesOnce() },
            memoryNotesProvider = {
                memoryNotesManager.buildMemoryPromptContext(
                    query = liveUserTranscript.value,
                    maxLogChars = 1200
                )
            },
            toolExecutor = ::executeModelToolCall,
            onTurnCompleted = { userTxt, assistantTxt ->
                viewModelScope.launch {
                    if (userTxt.isNotBlank()) {
                        memoryNotesManager.appendOwnerInstruction(userTxt)
                        repository.saveMessage(
                            ChatMessageEntity(
                                role = "user",
                                text = userTxt
                            )
                        )
                        // Also trigger matching autonomous action when spoken in Live mode
                        handleLiveVoiceAutonomousCommand(userTxt)
                    }
                    if (assistantTxt.isNotBlank()) {
                        repository.saveMessage(
                            ChatMessageEntity(
                                role = "assistant",
                                text = assistantTxt,
                                isSamplePlaceholder = false
                            )
                        )
                    }
                    if (userTxt.isNotBlank() || assistantTxt.isNotBlank()) {
                        memoryNotesManager.appendConversationTurn(userTxt, assistantTxt)
                    }
                }
            }
        )
    }

    private fun handlePendingOwnerApproval(rawText: String, saveUserTurn: Boolean): Boolean {
        val trimmed = rawText.trim()
        val lower = trimmed.lowercase()
            .replace(Regex("[\\p{P}\\p{S}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Allow stopping even if waiting on permission prompts
        if (_learningPermissionStep.value != LearningPermissionStep.NONE && isStopCodingStudyIntent(lower)) {
            if (saveUserTurn) {
                viewModelScope.launch { repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed)) }
            }
            stopAutonomousStudy(speakFinalMessage = canUseLocalTts())
            return true
        }

        val isYes = lower in listOf(
            "yes", "y", "yeah", "yep", "sure", "ok", "okay", "yes i am sure", "yes please",
            "হ্যাঁ", "হ্যা", "জি", "জি হ্যাঁ", "হ্যাঁ করো", "হ্যাঁ ঠিক আছে", "অবশ্যই", "অনুমতি দিলাম",
            "ডিলিট করো", "মুছে ফেলো", "ঠিক করো", "আপডেট করো", "যোগ করো", "শুরু করো"
        ) || lower == "yes delete it" || lower == "yes fix it" || lower == "yes add it" || lower == "yes update" ||
            lower.startsWith("yes,") || lower.startsWith("yes ")
        val isNo = lower in listOf(
            "no", "n", "nope", "nah", "cancel", "না", "রাখো", "ডিলিট কোরো না", "থাকুক", "দরকার নেই", "বাদ দাও", "না থাক"
        ) || lower.contains("don't delete") || lower.contains("do not delete") || lower.contains("don't add") ||
            lower.contains("don't update") || lower.contains("do not update") ||
            Regex("""(^|\s)না(\s|$)""").containsMatchIn(lower) ||
            Regex("""(^|\s)no(\s|$)""").containsMatchIn(lower)

        if (isYes && isNo) return false
        if (!isYes && !isNo) return false

        val saveUserIfNeeded: () -> Unit = {
            if (saveUserTurn) {
                viewModelScope.launch { repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed)) }
            }
        }

        // 0a. Pending image-generation browser fallback confirmation
        if (_pendingImageBrowserFallback.value) {
            saveUserIfNeeded()
            _pendingImageBrowserFallback.value = false
            if (isYes) {
                viewModelScope.launch {
                    val res = requestOpenBrowserWithSafetyAndTap(
                        urlOrQuery = IMAGE_FALLBACK_URL,
                        fallbackCandidates = IMAGE_FALLBACK_URLS
                    )
                    if (!res.optBoolean("ok", false)) {
                        postAssistantSystemNote("কোনো ছবি তৈরির সাইট নিরাপদে খোলা যায়নি।", speak = canUseLocalTts())
                    }
                }
            }
            return true
        }

        // 0. Three-step Browser/Chrome Learning permission (voice/text "yes" advances steps 1->2->screen-tap; NEVER opens without tap!)
        if (_learningPermissionStep.value != LearningPermissionStep.NONE) {
            saveUserIfNeeded()
            respondToLearningPermission(approved = isYes, fromScreenTap = false)
            return true
        }

        // 1. File deletion confirmation
        if (_pendingDeleteFile.value != null) {
            saveUserIfNeeded()
            if (isYes) confirmPendingFileDeletion() else declinePendingFileDeletion()
            return true
        }

        // 2. Detected problem fix confirmation (Rule 9)
        val pendingProblem = pendingProblemFix.value
        if (pendingProblem != null) {
            saveUserIfNeeded()
            if (isYes) approveProblemFix(pendingProblem) else declineProblemFix()
            return true
        }

        // 3. Online feature suggestion confirmation (Rule 8)
        if (pendingSuggestion.value != null) {
            saveUserIfNeeded()
            if (isYes) acceptPendingSuggestion() else declinePendingSuggestion()
            return true
        }

        // 4. Pending self-update confirmation (Rule 7 + Rule 10)
        if (pendingUpdateApproval.value != null) {
            saveUserIfNeeded()
            if (isYes) confirmPendingSelfUpdate() else declinePendingSelfUpdate()
            return true
        }

        return false
    }

    private fun handleLiveVoiceAutonomousCommand(spokenText: String) {
        val trimmed = spokenText.trim()
        val lower = trimmed.lowercase()

        if (handlePendingOwnerApproval(trimmed, saveUserTurn = false)) {
            return
        }

        when {
            isStopBackgroundVoiceIntent(lower) -> {
                stopBanglaVoiceInput()
                postAssistantSystemNote("Background voice stopped.", speak = false)
            }
            isMemoryDeleteIntent(lower) -> {
                handleMemoryDeleteCommand(trimmed, saveUserTurn = false, speakResult = false)
            }
            isStopCodingStudyIntent(lower) -> {
                stopAutonomousStudy(speakFinalMessage = false)
            }
            lower == "resume" || lower.contains("resume") || lower.contains("রিজিউম") -> {
                memoryNotesManager.readNotesBeforeTask()
                initiateBrowserCodeLearning(openBrowser = true, speakPrompt = false)
            }
            isCodingStudyIntent(lower) -> {
                memoryNotesManager.readNotesBeforeTask()
                initiateBrowserCodeLearning(
                    openBrowser = !lower.contains("without browser"),
                    speakPrompt = false,
                    preferredTopic = inferStudyPreferredTopic(lower)
                )
            }
            isBuildWebProjectIntent(lower) -> {
                viewModelScope.launch { buildWebProjectInternal(trimmed, saveUserMessage = false) }
            }
            isSelfUpdateIntent(lower) -> {
                requestSelfUpdate(trimmed)
            }
            isSuggestionCheckIntent(lower) -> {
                checkFeatureSuggestionNow()
            }
            isDiagnosticsCheckIntent(lower) -> {
                runAppDiagnosticsNow()
            }
            lower.contains("read screen") || lower.contains("what's on screen") || lower.contains("স্ক্রিন পড়") || lower.contains("স্ক্রিন পড়") -> {
                executePhoneControlWithRecovery(
                    kind = PhoneControlKind.READ_SCREEN,
                    queryOrTarget = "",
                    userPrompt = trimmed,
                    saveMessages = false
                )
            }
            lower.contains("open youtube") || lower.contains("open the youtube") || lower.contains("ইউটিউব খোল") -> {
                val q = extractCommandRemainder(trimmed, listOf("open the youtube", "open youtube", "youtube", "ইউটিউব খোলো", "ইউটিউব খোল", "ইউটিউব"))
                executePhoneControlWithRecovery(
                    kind = PhoneControlKind.OPEN_YOUTUBE,
                    queryOrTarget = q,
                    userPrompt = trimmed,
                    saveMessages = false
                )
            }
            lower.contains("open browser") || lower.contains("open the browser") ||
                lower.contains("open chrome") || lower.contains("go to chrome") ||
                lower.contains("ব্রাউজার খোল") || isDirectWebsiteOpenIntent(lower) -> {
                val q = extractWebsiteTargetFromCommand(trimmed)
                viewModelScope.launch {
                    requestOpenBrowserWithSafetyAndTap(q)
                }
            }
            lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("ট্যাপ ") -> {
                val target = extractCommandRemainder(trimmed, listOf("tap on", "tap", "click on", "click", "ট্যাপ করো", "ট্যাপ"))
                if (target.isNotBlank()) {
                    executePhoneControlWithRecovery(
                        kind = PhoneControlKind.TAP_ELEMENT,
                        queryOrTarget = target,
                        userPrompt = trimmed,
                        saveMessages = false
                    )
                }
            }
            lower.startsWith("type ") || lower.startsWith("টাইপ ") -> {
                val content = extractCommandRemainder(trimmed, listOf("type", "টাইপ করো", "টাইপ"))
                if (content.isNotBlank()) {
                    executePhoneControlWithRecovery(
                        kind = PhoneControlKind.TYPE_TEXT,
                        queryOrTarget = content,
                        userPrompt = trimmed,
                        saveMessages = false
                    )
                }
            }
            lower.contains("clean storage") || lower.contains("free up space") || lower.contains("স্টোরেজ পরিষ্কার") -> {
                checkStorageAndPromptIfLow(announceOnlyIfLow = false)
            }
        }
    }

    private fun isStopBackgroundVoiceIntent(lower: String): Boolean {
        return lower.contains("stop voice") ||
            lower.contains("stop background voice") ||
            lower.contains("turn off voice") ||
            lower.contains("stop listening") ||
            lower.contains("turn off mic") ||
            lower.contains("ভয়েস বন্ধ") ||
            lower.contains("ভয়েস বন্ধ") ||
            lower.contains("মাইক বন্ধ")
    }

    private fun isMemoryDeleteIntent(lower: String): Boolean {
        return lower.startsWith("forget ") ||
            lower.contains("forget that") ||
            lower.contains("forget about ") ||
            lower.contains("delete from memory") ||
            lower.contains("delete my memory") ||
            lower.contains("clear memory") ||
            lower.contains("clear all memory") ||
            lower.contains("remove from memory") ||
            lower.contains("ভুলে যাও") ||
            lower.contains("মেমরি মুছ") ||
            lower.contains("মেমরি ডিলিট")
    }

    private fun isStopCodingStudyIntent(lower: String): Boolean {
        val explicitStop = lower.contains("stop learning") ||
            lower.contains("stop code learning") ||
            lower.contains("stop coding") ||
            lower.contains("stop browser learning") ||
            lower.contains("stop learn code") ||
            lower.contains("শেখা বন্ধ") ||
            lower.contains("কোড শেখা বন্ধ") ||
            lower.contains("পড়া বন্ধ") ||
            lower.contains("পড়া বন্ধ")
        val genericStopWhileLearning = (lower == "stop" || lower == "থেমে যাও" || lower == "থামো") &&
            (autonomousLearner.isActiveOrPaused() || _learningPermissionStep.value != LearningPermissionStep.NONE)
        return explicitStop || genericStopWhileLearning
    }

    private fun isCodingStudyIntent(lower: String): Boolean {
        val chromeLearn = ("chrome" in lower || "browser" in lower || "ব্রাউজার" in lower) &&
            ("learn" in lower || "study" in lower || "coding" in lower || "code" in lower ||
                "cyber" in lower || "security" in lower || "শেখ" in lower || "শিখ" in lower)
        return chromeLearn ||
            lower.contains("go learn code") ||
            lower.contains("learn code") ||
            lower.contains("go learn coding") ||
            lower.contains("learn coding") ||
            lower.contains("study coding") ||
            lower.contains("learn cyber") ||
            lower.contains("go learn cyber") ||
            lower.contains("cybersecurity") ||
            lower.contains("cyber security") ||
            lower.contains("learn security") ||
            lower.contains("learn html") ||
            lower.contains("learn css") ||
            lower.contains("learn javascript") ||
            lower.contains("learn python") ||
            lower.contains("start learning") ||
            lower.contains("learn to code") ||
            lower.contains("browser code learning") ||
            lower.contains("সাইবার সিকিউরিটি") ||
            lower.contains("সিকিউরিটি শেখ") ||
            lower.contains("কোডিং শেখ") ||
            lower.contains("কোডিং শিখ") ||
            lower.contains("কোড শেখ") ||
            lower.contains("কোড শিখ") ||
            lower.contains("html css") ||
            lower.contains("নিজে নিজে শেখ")
    }

    private fun inferStudyPreferredTopic(lower: String): String? {
        return if ("cyber" in lower || "security" in lower || "সাইবার সিকিউরিটি" in lower || "সিকিউরিটি" in lower) {
            "Cybersecurity"
        } else {
            null
        }
    }

    private fun isDirectWebsiteOpenIntent(lower: String): Boolean {
        val hasOpenVerb = lower.startsWith("open ") || lower.startsWith("visit ") ||
            lower.startsWith("go to ") || lower.contains(" ওপেন") || lower.contains(" খোল")
        val hasUrlOrDomain = "http://" in lower || "https://" in lower ||
            Regex("\\b[a-z0-9-]+\\.[a-z]{2,}\\b").containsMatchIn(lower)
        return hasOpenVerb && hasUrlOrDomain
    }

    private fun extractWebsiteTargetFromCommand(full: String): String {
        val strippedBypass = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(full)
        val urlMatch = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(strippedBypass)?.value
        if (urlMatch != null) return urlMatch.trimEnd(',', '.', ';', ')', '"', '\'')
        val remainder = extractCommandRemainder(
            strippedBypass,
            listOf(
                "open the browser", "open browser", "ব্রাউজার খোলো", "ব্রাউজার খোল", "ব্রাউজার চালু করো",
                "browser", "go to", "visit", "open website", "open site", "open", "খোলো", "খোল"
            )
        )
        return remainder
    }

    private fun isBuildWebProjectIntent(lower: String): Boolean {
        if (lower.contains("function")) return false
        val actionWord = lower.contains("build ") || lower.contains("make ") || lower.contains("create ") ||
            lower.contains("বানাও") || lower.contains("বানিয়ে") || lower.contains("বানিয়ে") || lower.contains("তৈরি")
        val targetWord = lower.contains("game") || lower.contains("website") || lower.contains("web app") ||
            lower.contains("webpage") || lower.contains("site") || lower.contains("app") ||
            lower.contains("গেম") || lower.contains("ওয়েবসাইট") || lower.contains("ওয়েবসাইট") ||
            lower.contains("অ্যাপ") || lower.contains("সাইট")
        return actionWord && targetWord
    }

    private fun isBanglaSelfChangeIntent(lower: String): Boolean {
        val questionPhrases = listOf(
            "হয়েছে কি", "হয়েছে কি", "হয়েছে?", "হয়েছে?", "আছে কি", "আছে?",
            "করেছ", "করেছো", "করেছে", "কিভাবে", "কীভাবে", "কেন ", "কোনো ",
            "কী ", "কি যোগ", "কি আপডেট", "কোন ", "হলো কি", "হল কি"
        )
        if (questionPhrases.any { it in lower }) return false

        val updateWords = listOf("আপডেট", "আপগ্রেড", "এডিট", "পরিবর্তন", "বদলাও", "চেঞ্জ")
        val addWords = listOf("যোগ", "যুক্ত", "অ্যাড", "এড করো", "বানাও", "তৈরি করো")
        val removeWords = listOf("মুছ", "মুছে", "রিমুভ", "ডিলিট", "সরিয়ে", "সরিয়ে", "সরাও", "সরাই", "বাদ দাও", "বাদ দিয়ে", "বাদ দিয়ে")
        val featureWords = listOf("ফিচার", "ফাংশন", "সুবিধা", "অপশন", "সেটিং", "বাটন", "স্ক্রিন")
        val selfWords = listOf("নিজেকে", "নিজের", "নিজে", "জার্ভিস", "তোমার", "অ্যাপ", "এপ")
        val hasFeature = featureWords.any { it in lower }
        val hasSelf = selfWords.any { it in lower }
        return (updateWords.any { it in lower } && (hasSelf || hasFeature)) ||
            (addWords.any { it in lower } && hasFeature && hasSelf) ||
            (removeWords.any { it in lower } && hasFeature && hasSelf)
    }

    private fun isSelfUpdateIntent(lower: String): Boolean {
        if ("what did you add" in lower || "what was added" in lower || "what new feature" in lower ||
            "কী যোগ" in lower || "কি যোগ" in lower || "কী আপডেট" in lower
        ) {
            return false
        }
        val aboutPhotoOrGame = "photo" in lower || "image" in lower || "picture" in lower || "ছবি" in lower ||
            "game" in lower || "গেম" in lower || "website" in lower || "ওয়েবসাইট" in lower
        if (aboutPhotoOrGame && !("update yourself" in lower || "update the app" in lower || "update your app" in lower)) {
            return false
        }
        val hasAddFeaturePattern = Regex("""\badd\b.*\b(feature|features|function|functions|capability)\b""").containsMatchIn(lower) ||
            Regex("""\badd\b.+\bto (the |my |your )?(app|jarvis)\b""").containsMatchIn(lower)
        return hasAddFeaturePattern || isBanglaSelfChangeIntent(lower) ||
            lower.contains("update yourself") ||
            lower.contains("update jarvis") ||
            lower.contains("upgrade yourself") ||
            lower.contains("upgrade jarvis") ||
            lower.contains("improve yourself") ||
            lower.contains("edit your code") ||
            lower.contains("change your code") ||
            lower.contains("modify yourself") ||
            lower.contains("self-update") ||
            lower.contains("self update") ||
            lower.contains("update your app") ||
            lower.contains("update the app") ||
            lower.contains("update app") ||
            lower.contains("add this function") ||
            lower.contains("add function") ||
            lower.contains("add a function") ||
            lower.contains("add this feature") ||
            lower.contains("add new feature") ||
            lower.contains("add a feature") ||
            lower.contains("নিজেকে আপডেট") ||
            lower.contains("নিজেকে আপগ্রেড") ||
            lower.contains("নতুন ফিচার যোগ") ||
            lower.contains("নতুন ফাংশন যোগ") ||
            lower.contains("ফিচার অ্যাড") ||
            lower.contains("ফিচার যোগ") ||
            lower.contains("ফাংশন যোগ") ||
            lower.contains("অ্যাপ আপডেট")
    }

    private fun isVerifiedAdditionsQueryIntent(lower: String): Boolean {
        return lower.contains("what did you add") ||
            lower.contains("what have you added") ||
            lower.contains("what features did you add") ||
            lower.contains("what was added") ||
            lower.contains("show verified updates") ||
            lower.contains("কী নতুন ফিচার যোগ") ||
            lower.contains("কি নতুন ফিচার যোগ") ||
            lower.contains("অ্যাপে কী যোগ করেছ")
    }

    private fun isSuggestionCheckIntent(lower: String): Boolean {
        return lower.contains("suggest feature") ||
            lower.contains("suggest a feature") ||
            lower.contains("check for new feature") ||
            lower.contains("any feature idea") ||
            lower.contains("নতুন ফিচার সাজেশন")
    }

    private fun isDiagnosticsCheckIntent(lower: String): Boolean {
        return lower.contains("check the system") ||
            lower.contains("check system") ||
            lower.contains("system check") ||
            lower.contains("run a check") ||
            lower.contains("run check") ||
            lower.contains("check if there is any problem") ||
            lower.contains("if there is any problem") ||
            lower.contains("is there any problem") ||
            lower.contains("any problem") ||
            lower.contains("check problems") ||
            lower.contains("check for bugs") ||
            lower.contains("find problems") ||
            lower.contains("any errors") ||
            lower.contains("সমস্যা দেখ") ||
            lower.contains("কোনো সমস্যা আছে") ||
            lower.contains("সিস্টেম চেক") ||
            lower.contains("চেক করো") ||
            lower.contains("চেক কর") ||
            lower.contains("সমস্যা আছে") ||
            lower.contains("সমস্যা খুঁজ") ||
            (lower.contains("ঠিক কর") && lower.contains("সমস্যা"))
    }

    private fun handleAutonomousOwnerCommand(text: String): Boolean {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()

        // 0. Stop background voice session immediately when requested
        if (isStopBackgroundVoiceIntent(lower)) {
            viewModelScope.launch {
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                stopBanglaVoiceInput()
                postAssistantSystemNote("Background voice stopped.", speak = false)
            }
            return true
        }

        // 0b. Explicit owner request to delete/forget specific or all memory
        if (isMemoryDeleteIntent(lower)) {
            handleMemoryDeleteCommand(trimmed, saveUserTurn = true, speakResult = canUseLocalTts())
            return true
        }

        // 1. Stop autonomous code learning immediately when requested
        if (isStopCodingStudyIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                stopAutonomousStudy(speakFinalMessage = canUseLocalTts())
            }
            return true
        }

        // 1b. Resume paused work (requires 2-step permission before opening browser/learning)
        if (lower == "resume" || lower == "রিজিউম" || lower == "কাজ শুরু করো" || lower == "আবার শুরু করো") {
            viewModelScope.launch {
                memoryNotesManager.readNotesBeforeTask()
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                if (autonomousLearner.canResume() || !autonomousLearner.isActiveOrPaused()) {
                    initiateBrowserCodeLearning(openBrowser = true, speakPrompt = canUseLocalTts())
                } else {
                    postAssistantSystemNote(
                        "শেখার কাজ ইতিমধ্যেই চলছে। থামাতে চাইলে \"stop learning\" বলুন।",
                        speak = canUseLocalTts()
                    )
                }
            }
            return true
        }

        // 2. Self-update requested by owner -> execute backup, code edit, commit/push & CI build wait end-to-end
        if (isSelfUpdateIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                requestSelfUpdate(trimmed)
            }
            return true
        }

        // 2b. Honest read-back query: what was actually verified & added
        if (isVerifiedAdditionsQueryIntent(lower)) {
            viewModelScope.launch {
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                val summary = selfMaintenance.getLatestVerifiedAdditionsSummary()
                postAssistantSystemNote(summary, speak = canUseLocalTts())
            }
            return true
        }

        // 3. Rule 8: Suggest new feature online (never adds without owner "yes")
        if (isSuggestionCheckIntent(lower)) {
            viewModelScope.launch {
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                checkFeatureSuggestionNow()
            }
            return true
        }

        // 4. Rule 9: Check internal errors/problems (never fixes silently)
        if (isDiagnosticsCheckIntent(lower)) {
            viewModelScope.launch {
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                runAppDiagnosticsNow()
            }
            return true
        }

        // 5. Autonomous coding / cybersecurity study (checked BEFORE generic "open browser" — always asks 2-step permission!)
        if (isCodingStudyIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                memoryNotesManager.readNotesBeforeTask()
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                val openBrowser = !lower.contains("without browser")
                initiateBrowserCodeLearning(
                    openBrowser = openBrowser,
                    speakPrompt = canUseLocalTts(),
                    preferredTopic = inferStudyPreferredTopic(lower)
                )
            }
            return true
        }

        // 6. Read screen via Accessibility
        if (lower.contains("read screen") || lower.contains("what's on screen") || lower.contains("on my screen") ||
            lower.contains("স্ক্রিন পড়") || lower.contains("স্ক্রিন পড়") || lower.contains("স্ক্রিনে কী")
        ) {
            executePhoneControlWithRecovery(
                kind = PhoneControlKind.READ_SCREEN,
                queryOrTarget = "",
                userPrompt = trimmed,
                saveMessages = true
            )
            return true
        }

        // 7. Open YouTube
        if (lower.startsWith("open youtube") || lower.startsWith("open the youtube") ||
            lower.contains("youtube খোল") || lower.contains("ইউটিউব খোল") || lower.contains("ইউটিউব চালু")
        ) {
            val query = extractCommandRemainder(
                trimmed,
                listOf("open the youtube", "open youtube", "ইউটিউব খোলো", "ইউটিউব খোল", "ইউটিউব চালু করো", "youtube খোলো", "youtube")
            )
            executePhoneControlWithRecovery(
                kind = PhoneControlKind.OPEN_YOUTUBE,
                queryOrTarget = query,
                userPrompt = trimmed,
                saveMessages = true
            )
            return true
        }

        // 8. Open Chrome/Browser or any direct website URL -> ALWAYS check website safety + require user tap confirmation!
        if (lower.startsWith("open browser") || lower.startsWith("open the browser") ||
            lower.startsWith("open chrome") || lower.startsWith("go to chrome") ||
            lower.contains("ব্রাউজার খোল") || lower.contains("ব্রাউজার চালু") || isDirectWebsiteOpenIntent(lower)
        ) {
            val query = extractWebsiteTargetFromCommand(trimmed)
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                val res = requestOpenBrowserWithSafetyAndTap(query)
                val note = if (res.optBoolean("ok", false)) {
                    "সাইটটি নিরাপদ যাচাই হয়েছে (${res.optString("safeUrl")})। Chrome খুলতে স্ক্রিনের অনুমতি বাটনে ট্যাপ করুন।"
                } else {
                    res.optString("error", "অনিরাপদ বা সন্দেহজনক হওয়ায় ব্রাউজার খোলা হয়নি।")
                }
                postAssistantSystemNote(note, speak = canUseLocalTts())
            }
            return true
        }

        // 9. Tap element
        if (lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("ট্যাপ ")) {
            val target = extractCommandRemainder(trimmed, listOf("tap on", "tap", "click on", "click", "ট্যাপ করো", "ট্যাপ"))
            if (target.isNotBlank()) {
                executePhoneControlWithRecovery(
                    kind = PhoneControlKind.TAP_ELEMENT,
                    queryOrTarget = target,
                    userPrompt = trimmed,
                    saveMessages = true
                )
                return true
            }
        }

        // 10. Type text
        if (lower.startsWith("type ") || lower.startsWith("টাইপ ")) {
            val content = extractCommandRemainder(trimmed, listOf("type", "টাইপ করো", "টাইপ"))
            if (content.isNotBlank()) {
                executePhoneControlWithRecovery(
                    kind = PhoneControlKind.TYPE_TEXT,
                    queryOrTarget = content,
                    userPrompt = trimmed,
                    saveMessages = true
                )
                return true
            }
        }

        // 11. Navigation back / home
        if (lower == "go back" || lower == "press back" || lower == "পেছনে যাও") {
            executePhoneControlWithRecovery(
                kind = PhoneControlKind.NAVIGATE_BACK,
                queryOrTarget = "",
                userPrompt = trimmed,
                saveMessages = true
            )
            return true
        }
        if (lower == "go home" || lower == "press home" || lower == "হোমে যাও") {
            executePhoneControlWithRecovery(
                kind = PhoneControlKind.NAVIGATE_HOME,
                queryOrTarget = "",
                userPrompt = trimmed,
                saveMessages = true
            )
            return true
        }

        // 12. Build a playable web game or website -> return live local link
        if (isBuildWebProjectIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                buildWebProjectInternal(trimmed, saveUserMessage = false)
            }
            return true
        }

        // 13. Storage cleanup check (never auto-deletes without yes/no!)
        if (lower.contains("clean storage") || lower.contains("free up space") || lower.contains("delete useless files") ||
            lower.contains("check storage") || lower.contains("স্টোরেজ পরিষ্কার") || lower.contains("অপ্রয়োজনীয় ফাইল")
        ) {
            viewModelScope.launch {
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                checkStorageAndPromptIfLow(announceOnlyIfLow = false)
            }
            return true
        }

        return false
    }

    private enum class PhoneControlKind {
        READ_SCREEN,
        OPEN_YOUTUBE,
        OPEN_BROWSER,
        TAP_ELEMENT,
        TYPE_TEXT,
        NAVIGATE_BACK,
        NAVIGATE_HOME
    }

    private fun executePhoneControlWithRecovery(
        kind: PhoneControlKind,
        queryOrTarget: String,
        userPrompt: String,
        saveMessages: Boolean
    ) {
        viewModelScope.launch {
            memoryNotesManager.appendOwnerInstruction(userPrompt)
            memoryNotesManager.readNotesBeforeTask()
            if (saveMessages) {
                repository.saveMessage(ChatMessageEntity(role = "user", text = userPrompt))
            }

            suspend fun runPhoneActionChecked(
                expectScreenChange: Boolean,
                op: suspend () -> PhoneActionResult
            ): CorrectionAttemptResult<PhoneActionResult> {
                val accConnected = isAccessibilityConnected.value
                val beforeDigest = if (expectScreenChange && accConnected) {
                    phoneControlBridge.captureScreenDigest()
                } else {
                    ""
                }
                val res = op()
                if (!res.success) {
                    return CorrectionAttemptResult(success = false, value = res, errorReason = res.message)
                }
                if (expectScreenChange && accConnected && beforeDigest.isNotBlank()) {
                    delay(360L)
                    val afterDigest = phoneControlBridge.captureScreenDigest()
                    if (afterDigest.isNotBlank() && afterDigest == beforeDigest) {
                        return CorrectionAttemptResult(
                            success = false,
                            value = res,
                            errorReason = "Screen did not change after action.",
                            screenUnchanged = true
                        )
                    }
                }
                return CorrectionAttemptResult(success = true, value = res)
            }

            val expectChange = kind != PhoneControlKind.READ_SCREEN
            val safetySpeech: (String) -> Unit = { spoken -> speakOutLoudAlways(spoken) }
            val outcome = selfCorrectionEngine.executeWithSelfCorrection(
                taskName = "Phone Control (${kind.name.lowercase().replace('_', ' ')})",
                userGoal = userPrompt,
                initialSignature = "phone_primary_${kind.name}_$queryOrTarget",
                screenHintProvider = { phoneControlBridge.readScreenSummaryOrEmpty() },
                attemptTimeoutMs = 12_000L,
                initialAttempt = {
                    runPhoneActionChecked(expectChange) {
                        when (kind) {
                            PhoneControlKind.READ_SCREEN -> phoneControlBridge.readScreen()
                            PhoneControlKind.OPEN_YOUTUBE -> phoneControlBridge.openYouTubeChecked(queryOrTarget, safetySpeech)
                            PhoneControlKind.OPEN_BROWSER -> phoneControlBridge.openBrowserChecked(queryOrTarget, onVoiceNotice = safetySpeech)
                            PhoneControlKind.TAP_ELEMENT -> phoneControlBridge.tapElement(queryOrTarget)
                            PhoneControlKind.TYPE_TEXT -> phoneControlBridge.typeText(queryOrTarget)
                            PhoneControlKind.NAVIGATE_BACK -> phoneControlBridge.navigateBack()
                            PhoneControlKind.NAVIGATE_HOME -> phoneControlBridge.navigateHome()
                        }
                    }
                },
                buildAlternativeStrategies = { _, _ ->
                    when (kind) {
                        PhoneControlKind.OPEN_BROWSER -> listOf(
                            RecoveryStrategy("browser_alt_ddg", "opening verified DuckDuckGo web search URL") {
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openAlternateSearchUrlChecked(queryOrTarget, safetySpeech)
                                }
                            },
                            RecoveryStrategy("browser_alt_type_bar", "typing URL or search query into browser bar") {
                                val targetCandidate = websiteSafetyChecker.normalizeInputToCandidateUrl(queryOrTarget)
                                val safety = websiteSafetyChecker.checkWebsiteBeforeOpening(targetCandidate, "browsing")
                                if (!safety.isVerifiedHttpsSafe) {
                                    safetySpeech(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                                    CorrectionAttemptResult(success = false, errorReason = "Blocked unsafe site: ${safety.reason}")
                                } else {
                                    safetySpeech(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                                    runPhoneActionChecked(expectScreenChange = true) {
                                        val editable = phoneControlBridge.findAlternativeTarget("search", requireEditable = true)
                                        if (editable != null) phoneControlBridge.tapElement(editable)
                                        phoneControlBridge.typeText(safety.checkedUrl)
                                    }
                                }
                            },
                            RecoveryStrategy("browser_alt_home_relaunch", "returning home and opening verified safe browser target") {
                                phoneControlBridge.navigateHome()
                                delay(280L)
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openBrowserChecked(queryOrTarget, onVoiceNotice = safetySpeech)
                                }
                            }
                        )
                        PhoneControlKind.OPEN_YOUTUBE -> listOf(
                            RecoveryStrategy("yt_alt_web_browser", "opening verified mobile YouTube in web browser") {
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openBrowserChecked("https://m.youtube.com", onVoiceNotice = safetySpeech)
                                }
                            },
                            RecoveryStrategy("yt_alt_ddg_video", "opening verified DuckDuckGo search fallback") {
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openAlternateSearchUrlChecked(queryOrTarget.ifBlank { "youtube" }, safetySpeech)
                                }
                            },
                            RecoveryStrategy("yt_alt_tap_icon", "finding and tapping YouTube on screen") {
                                val target = phoneControlBridge.findAlternativeTarget("YouTube") ?: "YouTube"
                                runPhoneActionChecked(expectScreenChange = true) {
                                    phoneControlBridge.tapElement(target)
                                }
                            }
                        )
                        PhoneControlKind.TAP_ELEMENT -> listOf(
                            RecoveryStrategy("tap_alt_fuzzy_label", "matching an alternate button label on screen") {
                                val alt = phoneControlBridge.findAlternativeTarget(queryOrTarget)
                                if (alt == null) {
                                    CorrectionAttemptResult(success = false, errorReason = "No fuzzy UI match found for '$queryOrTarget'.")
                                } else {
                                    runPhoneActionChecked(expectScreenChange = true) {
                                        phoneControlBridge.tapElement(alt)
                                    }
                                }
                            },
                            RecoveryStrategy("tap_alt_scroll_then_tap", "scrolling down to reveal the target element") {
                                phoneControlBridge.scrollScreenDown()
                                delay(360L)
                                val alt = phoneControlBridge.findAlternativeTarget(queryOrTarget) ?: queryOrTarget
                                runPhoneActionChecked(expectScreenChange = true) {
                                    phoneControlBridge.tapElement(alt)
                                }
                            },
                            RecoveryStrategy("tap_alt_back_retry", "stepping back one screen and retrying target") {
                                phoneControlBridge.navigateBack()
                                delay(360L)
                                val alt = phoneControlBridge.findAlternativeTarget(queryOrTarget) ?: queryOrTarget
                                runPhoneActionChecked(expectScreenChange = true) {
                                    phoneControlBridge.tapElement(alt)
                                }
                            }
                        )
                        PhoneControlKind.TYPE_TEXT -> listOf(
                            RecoveryStrategy("type_alt_focus_search", "focusing a visible search or input box before typing") {
                                val box = phoneControlBridge.findAlternativeTarget("search", requireEditable = true)
                                    ?: phoneControlBridge.findAlternativeTarget("type", requireEditable = true)
                                if (box != null) {
                                    phoneControlBridge.tapElement(box)
                                    delay(220L)
                                }
                                runPhoneActionChecked(expectScreenChange = true) {
                                    phoneControlBridge.typeText(queryOrTarget)
                                }
                            },
                            RecoveryStrategy("type_alt_scroll_input", "scrolling to locate an editable field") {
                                phoneControlBridge.scrollScreenDown()
                                delay(300L)
                                val box = phoneControlBridge.findAlternativeTarget("search", requireEditable = true)
                                    ?: phoneControlBridge.findAlternativeTarget("edit", requireEditable = true)
                                if (box != null) {
                                    phoneControlBridge.tapElement(box)
                                    delay(200L)
                                }
                                runPhoneActionChecked(expectScreenChange = true) {
                                    phoneControlBridge.typeText(queryOrTarget)
                                }
                            },
                            RecoveryStrategy("type_alt_web_search", "sending text as a verified web browser search") {
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openAlternateSearchUrlChecked(queryOrTarget, safetySpeech)
                                }
                            }
                        )
                        PhoneControlKind.NAVIGATE_BACK -> listOf(
                            RecoveryStrategy("back_alt_wait_retry", "retrying system back after brief UI settle") {
                                delay(260L)
                                runPhoneActionChecked(expectScreenChange = true) { phoneControlBridge.navigateBack() }
                            },
                            RecoveryStrategy("back_alt_tap_ui_back", "tapping an on-screen Back button") {
                                val btn = phoneControlBridge.findAlternativeTarget("Back") ?: "Back"
                                runPhoneActionChecked(expectScreenChange = true) { phoneControlBridge.tapElement(btn) }
                            },
                            RecoveryStrategy("back_alt_go_home", "returning cleanly to home screen") {
                                runPhoneActionChecked(expectScreenChange = true) { phoneControlBridge.navigateHome() }
                            }
                        )
                        PhoneControlKind.NAVIGATE_HOME -> listOf(
                            RecoveryStrategy("home_alt_wait_retry", "retrying home action after brief pause") {
                                delay(260L)
                                runPhoneActionChecked(expectScreenChange = true) { phoneControlBridge.navigateHome() }
                            },
                            RecoveryStrategy("home_alt_back_then_home", "pressing back once then home") {
                                phoneControlBridge.navigateBack()
                                delay(200L)
                                runPhoneActionChecked(expectScreenChange = true) { phoneControlBridge.navigateHome() }
                            },
                            RecoveryStrategy("home_alt_switch_browser", "switching focus cleanly out of current screen") {
                                runPhoneActionChecked(expectScreenChange = false) {
                                    phoneControlBridge.openBrowserChecked("", onVoiceNotice = safetySpeech)
                                }
                            }
                        )
                        PhoneControlKind.READ_SCREEN -> listOf(
                            RecoveryStrategy("read_alt_settle_retry", "waiting briefly for window content and reading again") {
                                delay(300L)
                                runPhoneActionChecked(expectScreenChange = false) { phoneControlBridge.readScreen() }
                            },
                            RecoveryStrategy("read_alt_scroll_refresh", "scrolling screen to refresh accessibility nodes") {
                                phoneControlBridge.scrollScreenDown()
                                delay(280L)
                                runPhoneActionChecked(expectScreenChange = false) { phoneControlBridge.readScreen() }
                            },
                            RecoveryStrategy("read_alt_back_read", "going back one screen to read foreground window") {
                                phoneControlBridge.navigateBack()
                                delay(280L)
                                runPhoneActionChecked(expectScreenChange = false) { phoneControlBridge.readScreen() }
                            }
                        )
                    }
                }
            )

            val res = outcome.finalValue
            if (res != null && (res.message.contains("অ্যাপ:") || res.message.contains("[বাটন]"))) {
                _screenSummary.value = res.message
            }

            if (outcome.initialSucceededDirectly) {
                val msg = res?.message.orEmpty()
                if (saveMessages && msg.isNotBlank()) {
                    postAssistantSystemNote(msg, speak = canUseLocalTts())
                } else if (kind == PhoneControlKind.READ_SCREEN && msg.isNotBlank()) {
                    postAssistantSystemNote(msg, speak = false)
                }
            } else {
                // Recovered or failed after 3 tries: ALWAYS speak out loud to the user
                val detail = outcome.spokenMessage.ifBlank { res?.message.orEmpty() }
                postAssistantSystemNote(detail, speak = false)
                speakOutLoudAlways(detail)
            }
        }
    }

    private fun speakOutLoudAlways(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        speechCoordinator.speakOnce(
            replyId = "notice_${clean.hashCode()}_${System.currentTimeMillis() / 1500L}",
            text = clean,
            forceOutLoud = true,
            allowViaLive = true
        )
    }

    private fun extractCommandRemainder(full: String, prefixes: List<String>): String {
        var result = full.trim()
        for (p in prefixes) {
            if (result.lowercase().startsWith(p.lowercase())) {
                result = result.substring(p.length).trim()
                break
            }
        }
        return result.trim(':', '-', ' ')
    }

    private fun postAssistantSystemNote(text: String, speak: Boolean) {
        viewModelScope.launch {
            val id = repository.saveMessage(
                ChatMessageEntity(
                    role = "assistant",
                    text = text,
                    isSamplePlaceholder = false
                )
            )
            if (speak && !isLiveChatActive()) {
                speechCoordinator.speakOnce("agent_$id", text)
            }
        }
    }

    // ---- Public actions for Agent Workspace & UI Dialogs ----

    fun openAccessibilitySettings() = phoneControlBridge.openAccessibilitySettings()

    fun refreshPhoneStatePermission() = callMonitor.refreshPermissions()

    fun readPhoneScreenNow() {
        memoryNotesManager.readNotesBeforeTask()
        val res = phoneControlBridge.readScreen()
        _screenSummary.value = res.message
        if (!res.success) {
            _snackbarMessage.value = res.message
        }
    }

    fun openBrowserFromAgent(urlOrQuery: String) {
        viewModelScope.launch {
            memoryNotesManager.readNotesBeforeTask()
            val res = phoneControlBridge.openBrowserChecked(urlOrQuery, learningPurpose = "browsing") { spoken ->
                speakOutLoudAlways(spoken)
            }
            _snackbarMessage.value = res.message
        }
    }

    fun openYouTubeFromAgent() {
        viewModelScope.launch {
            memoryNotesManager.readNotesBeforeTask()
            val res = phoneControlBridge.openYouTubeChecked { spoken ->
                speakOutLoudAlways(spoken)
            }
            _snackbarMessage.value = res.message
        }
    }

    fun openExternalWebsiteSafely(rawUrl: String, onAllowed: (String) -> Unit) {
        if (webProjectBuilder.isOwnLocalGameUrl(rawUrl)) {
            onAllowed(rawUrl)
            return
        }
        viewModelScope.launch {
            val safety = websiteSafetyChecker.checkWebsiteBeforeOpening(rawUrl, learningPurpose = "external link")
            if (safety.isVerifiedHttpsSafe) {
                speakOutLoudAlways(WebsiteSafetyChecker.SPEECH_SITE_SAFE)
                withContext(Dispatchers.Main) {
                    onAllowed(safety.checkedUrl)
                }
            } else {
                speakOutLoudAlways(WebsiteSafetyChecker.SPEECH_SITE_UNSAFE)
                val blockMsg = "নিরাপত্তা যাচাইয়ে সাইটটি নিরাপদ নয় (${safety.checkedUrl}): ${safety.reason}। তাই ওপেন করা হয়নি।"
                _snackbarMessage.value = blockMsg
                postAssistantSystemNote(blockMsg, speak = false)
            }
        }
    }

    private fun initiateBrowserCodeLearning(
        openBrowser: Boolean,
        speakPrompt: Boolean,
        preferredTopic: String? = null
    ) {
        pendingStudyPreferredTopic = preferredTopic
        val decision = learningPermissionGate.requestSessionStart(openBrowser = openBrowser)
        _learningPermissionStep.value = decision.step
        postAssistantSystemNote(decision.promptText, speak = speakPrompt)
    }

    fun respondToLearningPermission(approved: Boolean, fromScreenTap: Boolean = false) {
        val decision = learningPermissionGate.handleReply(
            isYes = approved,
            isNo = !approved,
            fromScreenTap = fromScreenTap
        )
        when (decision) {
            is LearningGateDecision.AskPrompt -> {
                _learningPermissionStep.value = decision.step
                postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
            }
            is LearningGateDecision.ApprovedToStart -> {
                _learningPermissionStep.value = LearningPermissionStep.NONE
                val topicToLearn = pendingStudyPreferredTopic
                pendingStudyPreferredTopic = null
                memoryNotesManager.readNotesBeforeTask()
                autonomousLearner.startCourse(
                    openBrowser = decision.openBrowser,
                    restartFromBeginning = false,
                    preferredTopic = topicToLearn
                )
                _snackbarMessage.value = "নতুন কোড/সিকিউরিটি শেখা শুরু হয়েছে।"
            }
            is LearningGateDecision.Cancelled -> {
                pendingStudyPreferredTopic = null
                _learningPermissionStep.value = LearningPermissionStep.NONE
                _snackbarMessage.value = decision.message
                postAssistantSystemNote(decision.message, speak = canUseLocalTts())
            }
            LearningGateDecision.NotHandled -> Unit
        }
    }

    fun startAutonomousStudy(openBrowser: Boolean) {
        memoryNotesManager.readNotesBeforeTask()
        initiateBrowserCodeLearning(openBrowser = openBrowser, speakPrompt = canUseLocalTts())
    }

    fun pauseAutonomousStudy() {
        autonomousLearner.pauseManually()
    }

    fun resumeAutonomousStudy() {
        memoryNotesManager.readNotesBeforeTask()
        initiateBrowserCodeLearning(openBrowser = true, speakPrompt = canUseLocalTts())
    }

    fun stopAutonomousStudy(speakFinalMessage: Boolean = canUseLocalTts()) {
        learningPermissionGate.reset()
        _learningPermissionStep.value = LearningPermissionStep.NONE
        autonomousLearner.stopByOwner(emitCompletionMessage = false)
        _snackbarMessage.value = AutonomousLearnerEngine.COMPLETION_FINAL_MESSAGE
        postAssistantSystemNote(
            AutonomousLearnerEngine.COMPLETION_FINAL_MESSAGE,
            speak = speakFinalMessage
        )
    }

    fun buildWebProject(prompt: String) {
        if (prompt.isBlank() || _isBuildingWebProject.value) return
        launchBackgroundTask("Web Project Builder") {
            memoryNotesManager.appendOwnerInstruction("Build web project: $prompt")
            buildWebProjectInternal(prompt, saveUserMessage = false)
        }
    }

    private suspend fun buildWebProjectInternal(prompt: String, saveUserMessage: Boolean) {
        if (!hasApiKey.value) {
            val err = "ওয়েব গেম বা ওয়েবসাইট বানানোর জন্য Settings-এ আপনার Gemini API Key দিন।"
            _snackbarMessage.value = err
            postAssistantSystemNote(err, speak = false)
            return
        }
        if (BigGameBuilder.isBigGameRequest(prompt)) {
            runBigGameBuildInternal(prompt, resumeSlug = null, saveUserMessage = saveUserMessage)
            return
        }
        if (saveUserMessage) {
            repository.saveMessage(ChatMessageEntity(role = "user", text = prompt))
        }
        _isBuildingWebProject.value = true
        _streamingGameCode.value = ""

        try {
            var completedProject: BuiltWebProject? = null
            var completedFromCache = false
            var primaryError: String? = null

            val finishedInTime = withTimeoutOrNull(45_000L) {
                webProjectBuilder.streamBuildWebProject(prompt).collect { event ->
                    when (event) {
                        is WebBuildEvent.CodeChunk -> {
                            _streamingGameCode.value = event.accumulatedCode
                        }
                        is WebBuildEvent.Completed -> {
                            completedProject = event.project
                            completedFromCache = event.fromCache
                        }
                        is WebBuildEvent.Error -> {
                            primaryError = event.message
                        }
                    }
                }
                true
            } ?: false

            _streamingGameCode.value = ""

            val primaryBuilt = completedProject
            if (finishedInTime && primaryBuilt != null) {
                refreshGameExtras()
                _isBuildingWebProject.value = false
                val cacheTag = if (completedFromCache) " (ক্যাশ থেকে দ্রুত লোড)" else ""
                val msg = "আপনার \"${primaryBuilt.title}\" গেম/অ্যাপ তৈরি হয়ে গেছে$cacheTag!\nখেলতে ওপেন করুন: ${primaryBuilt.url}\nডাউনলোড লিংক: ${primaryBuilt.downloadUrl}"
                _snackbarMessage.value = "তৈরি সম্পন্ন: ${primaryBuilt.title}"
                postAssistantSystemNote(msg, speak = canUseLocalTts())
                return
            }

            // Primary build failed, mismatched, or timed out -> run fast up-to-3-strategy self-correction
            _generationStatusText.value = "স্বয়ংক্রিয়ভাবে অন্য উপায়ে ঠিক করে চেষ্টা করছি..."
            val models = WebProjectBuilder.selectFastFlashModels(userSettings.value.verifiedModelId)
            val outcome = selfCorrectionEngine.executeWithSelfCorrection(
                taskName = "Game Builder",
                userGoal = prompt,
                initialSignature = "web_build_primary_stream",
                attemptTimeoutMs = 30_000L,
                initialAttempt = {
                    CorrectionAttemptResult(
                        success = false,
                        errorReason = primaryError ?: "Streaming build timed out.",
                        timedOut = !finishedInTime,
                        wrongResult = primaryError?.contains("match", ignoreCase = true) == true ||
                            primaryError?.contains("HTML", ignoreCase = true) == true
                    )
                },
                buildAlternativeStrategies = { _, _ ->
                    val m0 = models.firstOrNull() ?: "gemini-2.5-flash-lite"
                    val m1 = models.getOrElse(1) { m0 }
                    val m2 = models.lastOrNull() ?: m0
                    listOf(
                        RecoveryStrategy(
                            signature = "web_retry_1_$m0",
                            label = "rebuilding compact single-file HTML5 with inline controls"
                        ) { hint ->
                            webProjectBuilder.runAlternateBuildAttempt(
                                userPrompt = prompt,
                                modelId = m0,
                                strategyInstruction = "Fix this previous issue: $hint. Output a complete working single-file HTML5 app with <!DOCTYPE html>, <style>, and <script>."
                            )
                        },
                        RecoveryStrategy(
                            signature = "web_retry_2_$m1",
                            label = "switching to self-contained HTML5 canvas game loop on $m1"
                        ) { _ ->
                            webProjectBuilder.runAlternateBuildAttempt(
                                userPrompt = prompt,
                                modelId = m1,
                                strategyInstruction = "Use an HTML5 <canvas> and simple pointer and keyboard controls. Keep everything in one tiny HTML file with zero external URLs."
                            )
                        },
                        RecoveryStrategy(
                            signature = "web_retry_3_$m2",
                            label = "generating simplified minimal playable version on $m2"
                        ) { _ ->
                            webProjectBuilder.runAlternateBuildAttempt(
                                userPrompt = prompt,
                                modelId = m2,
                                strategyInstruction = "Write the simplest possible playable single-file HTML5 version with visible Start button, tap controls, and score display."
                            )
                        }
                    )
                }
            )

            _isBuildingWebProject.value = false

            val recoveredProject = outcome.finalValue
            if (outcome.recovered && recoveredProject != null) {
                val msg = "${outcome.spokenMessage}\n\n\"${recoveredProject.title}\" তৈরি হয়ে গেছে!\nখেলতে ওপেন করুন: ${recoveredProject.url}\nডাউনলোড লিংক: ${recoveredProject.downloadUrl}"
                _snackbarMessage.value = "ঠিক হয়েছে: ${recoveredProject.title}"
                postAssistantSystemNote(msg, speak = false)
                speakOutLoudAlways(outcome.spokenMessage)
            } else {
                val failMsg = outcome.spokenMessage
                diagnosticsMonitor.reportProblem(
                    key = "web_builder_error",
                    title = "ওয়েব গেম/সাইট তৈরি সমস্যা",
                    simpleExplanation = failMsg,
                    suspectedFile = "app/src/main/java/com/example/agent/WebProjectBuilder.kt",
                    technicalDetail = outcome.lastError
                )
                _snackbarMessage.value = failMsg
                postAssistantSystemNote(failMsg, speak = false)
                speakOutLoudAlways(failMsg)
            }
        } finally {
            _isBuildingWebProject.value = false
            _streamingGameCode.value = ""
        }
    }

    fun setGamesGitHubRepo(repoName: String) {
        preferences.setGamesGitHubRepo(repoName)
    }

    fun refreshGameExtras() {
        viewModelScope.launch(Dispatchers.IO) {
            _gameExtrasMap.value = bigGameBuilder.readProjectExtrasMap()
            _resumableGameProjects.value = bigGameBuilder.listResumableProjects()
        }
    }

    fun resumeBigGameBuild(slug: String) {
        if (_isBuildingWebProject.value) return
        launchBackgroundTask("Resume Big Game") {
            runBigGameBuildInternal(userPrompt = "", resumeSlug = slug, saveUserMessage = false)
        }
    }

    private suspend fun runBigGameBuildInternal(
        userPrompt: String,
        resumeSlug: String?,
        saveUserMessage: Boolean,
        onResult: ((BuiltWebProject?, String, String?) -> Unit)? = null
    ) {
        if (saveUserMessage && userPrompt.isNotBlank()) {
            repository.saveMessage(ChatMessageEntity(role = "user", text = userPrompt))
        }
        _isBuildingWebProject.value = true
        _bigGameBuildStatus.value = BigGameBuildStatus(isActive = true, message = "গেম প্ল্যান প্রস্তুত করা হচ্ছে...")
        var finishedProject: BuiltWebProject? = null
        var finishedReport = ""
        var failureMsg: String? = null
        try {
            bigGameBuilder.buildOrResume(userPrompt, resumeSlug).collect { ev ->
                when (ev) {
                    is BigGameBuildEvent.Planning -> {
                        _bigGameBuildStatus.value = _bigGameBuildStatus.value.copy(isActive = true, message = ev.message)
                    }
                    is BigGameBuildEvent.PlanReady -> {
                        val tag = if (ev.resumed) "আগের জায়গা থেকে চালু হচ্ছে" else "প্ল্যান তৈরি হয়েছে"
                        _bigGameBuildStatus.value = BigGameBuildStatus(
                            isActive = true,
                            slug = ev.slug,
                            totalSteps = ev.plan.files.size,
                            message = "$tag: ${ev.plan.title} (${ev.plan.files.size} files)"
                        )
                    }
                    is BigGameBuildEvent.AssetProgress -> {
                        _bigGameBuildStatus.value = _bigGameBuildStatus.value.copy(
                            isActive = true,
                            currentFile = ev.assetPath,
                            message = ev.message
                        )
                    }
                    is BigGameBuildEvent.StepProgress -> {
                        _bigGameBuildStatus.value = _bigGameBuildStatus.value.copy(
                            isActive = true,
                            stepIndex = ev.stepIndex,
                            totalSteps = ev.totalSteps,
                            currentFile = ev.filePath,
                            message = ev.message
                        )
                    }
                    is BigGameBuildEvent.StepRetrying -> {
                        _bigGameBuildStatus.value = _bigGameBuildStatus.value.copy(
                            isActive = true,
                            stepIndex = ev.stepIndex,
                            totalSteps = ev.totalSteps,
                            currentFile = ev.filePath,
                            message = "Step ${ev.stepIndex} of ${ev.totalSteps}, retrying ${ev.filePath} (${ev.attempt}/2)"
                        )
                    }
                    is BigGameBuildEvent.Finalizing -> {
                        _bigGameBuildStatus.value = _bigGameBuildStatus.value.copy(isActive = true, message = ev.message)
                    }
                    is BigGameBuildEvent.Completed -> {
                        finishedProject = ev.project
                        finishedReport = ev.reportText
                        _bigGameBuildStatus.value = BigGameBuildStatus(isActive = false, message = ev.reportText)
                        refreshGameExtras()
                        val msg = "${ev.reportText}\nখেলতে ও পরীক্ষা করতে: ${ev.project.url}"
                        _snackbarMessage.value = "গেম তৈরি সম্পন্ন: ${ev.project.title}"
                        postAssistantSystemNote(msg, speak = canUseLocalTts())
                    }
                    is BigGameBuildEvent.Error -> {
                        failureMsg = ev.message
                        _bigGameBuildStatus.value = BigGameBuildStatus(
                            isActive = false,
                            message = ev.message,
                            resumableSlug = ev.canResumeSlug
                        )
                        refreshGameExtras()
                        _snackbarMessage.value = ev.message
                        postAssistantSystemNote(ev.message, speak = false)
                    }
                }
            }
        } finally {
            _isBuildingWebProject.value = false
            onResult?.invoke(finishedProject, finishedReport, failureMsg)
        }
    }

    fun buildOrInstallGameApk(project: BuiltWebProject) {
        val currentExtras = _gameExtrasMap.value[project.slug]
        val currentApkState = currentExtras?.apkState ?: GameApkBuildState.Idle
        when (currentApkState) {
            is GameApkBuildState.Ready -> {
                launchBackgroundTask("Install Game APK") {
                    val res = gameApkPublisher.downloadAndLaunchInstaller(
                        slug = project.slug,
                        apkState = currentApkState,
                        onStatus = { status -> _snackbarMessage.value = status }
                    )
                    res.onFailure { err ->
                        val msg = err.message ?: "APK ইনস্টল শুরু করা যায়নি।"
                        _snackbarMessage.value = msg
                        postAssistantSystemNote(msg, speak = false)
                    }
                }
            }
            is GameApkBuildState.TooLarge -> {
                _snackbarMessage.value = currentApkState.reason
                postAssistantSystemNote(currentApkState.reason, speak = false)
            }
            is GameApkBuildState.Building -> Unit
            else -> {
                val projectDir = File(webProjectBuilder.getProjectsRootDir(), project.slug)
                if (!projectDir.isDirectory) {
                    _snackbarMessage.value = "গেম প্রজেক্ট ফোল্ডার পাওয়া যায়নি।"
                    return
                }
                launchBackgroundTask("Build Game APK") {
                    updateGameApkState(project.slug, GameApkBuildState.Building("GitHub-এ প্রস্তুত করা হচ্ছে..."))
                    val finalState = gameApkPublisher.publishAndBuildGameApk(
                        projectDir = projectDir,
                        slug = project.slug,
                        title = project.title,
                        onProgress = { status ->
                            updateGameApkState(project.slug, GameApkBuildState.Building(status))
                        }
                    )
                    bigGameBuilder.saveApkStateToMeta(project.slug, finalState)
                    updateGameApkState(project.slug, finalState)
                    when (finalState) {
                        is GameApkBuildState.Ready -> {
                            val msg = "\"${project.title}\" এর APK তৈরি হয়ে গেছে! ইনস্টল করতে Install APK বাটনে ট্যাপ করুন।"
                            _snackbarMessage.value = msg
                            postAssistantSystemNote(msg, speak = canUseLocalTts())
                        }
                        is GameApkBuildState.TooLarge -> {
                            _snackbarMessage.value = finalState.reason
                            postAssistantSystemNote(finalState.reason, speak = false)
                        }
                        is GameApkBuildState.Failed -> {
                            _snackbarMessage.value = finalState.errorMessage
                            postAssistantSystemNote(finalState.errorMessage, speak = false)
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun updateGameApkState(slug: String, apkState: GameApkBuildState) {
        val current = _gameExtrasMap.value.toMutableMap()
        val base = current[slug] ?: GameProjectExtras(slug = slug)
        current[slug] = base.copy(apkState = apkState)
        _gameExtrasMap.value = current
    }

    // ---- Rule 7-10 Self-Updating, Feature Suggestions & Problem Fixing ----

    fun executeSelfUpdateDirectly(description: String) {
        // Strict two-step permission policy: always run pre-update diagnosis and ask twice before any code change.
        requestSelfUpdate(description)
    }

    fun requestSelfUpdate(description: String) {
        val clean = description.trim()
        if (clean.isBlank()) return
        if (maintenanceStatus.value is MaintenanceStatus.Working) {
            val busyMsg = "একটি সেলফ-আপডেট ইতিমধ্যেই চলছে। বর্তমান বিল্ড শেষ হওয়া পর্যন্ত অপেক্ষা করুন।"
            _snackbarMessage.value = busyMsg
            postAssistantSystemNote(busyMsg, speak = false)
            return
        }
        val app = getApplication<Application>()
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netOk = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val micOk = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val diagReport = diagnosticsMonitor.scanBeforeUpdate(
            hasApiKey = hasApiKey.value,
            isNetworkConnected = netOk,
            isAccessibilityConnected = isAccessibilityConnected.value,
            hasMicPermission = micOk,
            isSpeechAvailable = voiceInputManager.isAvailable(),
            memoryNotesBytes = memoryNotesManager.getFileSizeBytes(),
            fixedProblemFingerprints = selfMaintenance.getFixedProblemFingerprints()
        )
        selfMaintenance.queueUpdateForPermission(
            description = clean,
            fromSuggestion = false,
            diagnosticReport = diagReport
        )
        val msg = buildString {
            append("আপডেটের আগে ডায়াগনস্টিক স্ক্যান ও মূল কারণ বিশ্লেষণ সম্পন্ন হয়েছে:\n")
            append(diagReport.summaryBn).append("\n\n")
            if (diagReport.rootCauseBriefBn.isNotBlank()) {
                append(diagReport.rootCauseBriefBn).append("\n\n")
            }
            append("পরিবর্তন: \"$clean\"\n")
            append("প্রথমে ব্যাকআপ নেওয়া হবে, আলাদা কপিতে টেস্ট পাস করলে তবেই লাইভ কোডে যোগ হবে (নিজে ইনস্টল হবে না)।\n")
            append("প্রথম অনুমতি (১/২): শুরু করতে \"Yes (হ্যাঁ)\" বা বাতিল করতে \"No (না)\" বলুন।")
        }
        postAssistantSystemNote(msg, speak = false)
    }

    fun confirmPendingSelfUpdate() {
        when (val decision = selfMaintenance.respondToPendingUpdatePermission(approved = true)) {
            is UpdatePermissionDecision.AskConfirmation -> {
                postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
            }
            is UpdatePermissionDecision.ApprovedToRun -> {
                launchBackgroundTask("Self-Update") {
                    val outcome = selfMaintenance.executeApprovedSelfUpdateWithRecovery(
                        updateDescription = decision.request.description,
                        correctionEngine = selfCorrectionEngine
                    )
                    handleSelfUpdateOutcome(outcome)
                }
            }
            is UpdatePermissionDecision.Cancelled -> {
                _snackbarMessage.value = decision.message
                postAssistantSystemNote(decision.message, speak = false)
            }
            is UpdatePermissionDecision.AlreadyFixed -> {
                _snackbarMessage.value = decision.message
                postAssistantSystemNote(decision.message, speak = false)
            }
            UpdatePermissionDecision.NotHandled -> Unit
        }
    }

    private fun handleSelfUpdateOutcome(outcome: com.example.agent.SelfCorrectionOutcome<MaintenanceStatus.Finished>) {
        val finished = outcome.finalValue
        val reallyVerified = finished != null &&
            finished.targetFile.isNotBlank() &&
            finished.verificationProof.isNotBlank()
        when {
            outcome.initialSucceededDirectly && reallyVerified && finished != null -> {
                val linkPart = if (finished.linkUrl.isNotBlank()) "\n${finished.linkUrl}" else ""
                val reportText = finished.bengaliReport.ifBlank { "${finished.message}\n${finished.simpleSummary}" }
                _snackbarMessage.value = finished.message
                postAssistantSystemNote("$reportText$linkPart", speak = canUseLocalTts())
            }
            outcome.recovered && reallyVerified && finished != null -> {
                val linkPart = if (finished.linkUrl.isNotBlank()) "\n${finished.linkUrl}" else ""
                val reportText = finished.bengaliReport.ifBlank { "${outcome.spokenMessage}\n${finished.message}\n${finished.simpleSummary}" }
                _snackbarMessage.value = finished.message
                postAssistantSystemNote("$reportText$linkPart", speak = false)
                speakOutLoudAlways(outcome.spokenMessage.ifBlank { finished.message })
            }
            else -> {
                val rawErr = outcome.spokenMessage.ifBlank { outcome.lastError.ifBlank { "Code verification did not pass." } }
                val failMsg = if (rawErr.startsWith("I could not add this", ignoreCase = true)) {
                    rawErr
                } else {
                    "I could not add this. $rawErr"
                }
                val latestFailedReport = (maintenanceStatus.value as? MaintenanceStatus.Failed)?.bengaliReport.orEmpty()
                val shown = if (latestFailedReport.isNotBlank()) "$failMsg\n\n$latestFailedReport" else failMsg
                _snackbarMessage.value = failMsg
                postAssistantSystemNote(shown, speak = false)
                speakOutLoudAlways(failMsg)
            }
        }
    }

    fun declinePendingSelfUpdate() {
        selfMaintenance.dismissPendingUpdate(declinedByOwner = true)
        val msg = "ঠিক আছে, আপনার অনুমতি ছাড়া কোনো আপডেট বা কোড পরিবর্তন করা হয়নি।"
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)
    }

    fun checkFeatureSuggestionNow() {
        launchBackgroundTask("Feature Suggestion") {
            val sug = selfMaintenance.checkOnlineFeatureSuggestion(force = true)
            if (sug == null) {
                val msg = "এই মুহূর্তে নতুন কোনো ফিচার সাজেশন পাওয়া যায়নি (অনলাইন সংযোগ ও API Key চালু থাকলে আবার চেষ্টা করব)।"
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = false)
            } else {
                postAssistantSystemNote(
                    "নতুন ফিচারের আইডিয়া — **${sug.title}**: ${sug.simpleDescription}\n\nপ্রথম অনুমতি (১/২): Should I add this? (\"yes\" / \"no\")",
                    speak = false
                )
            }
        }
    }

    private fun queueAcceptedSuggestionForSecondConfirmation(): String? {
        val sug = selfMaintenance.acceptPendingSuggestionAndPrepareUpdate() ?: return null
        val desc = "Add suggested feature: ${sug.title} — ${sug.simpleDescription}"
        selfMaintenance.queueUpdateForPermission(description = desc, fromSuggestion = true)
        return when (val decision = selfMaintenance.respondToPendingUpdatePermission(approved = true)) {
            is UpdatePermissionDecision.AskConfirmation -> {
                postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
                decision.promptText
            }
            else -> null
        }
    }

    fun acceptPendingSuggestion() {
        queueAcceptedSuggestionForSecondConfirmation()
    }

    fun declinePendingSuggestion() {
        selfMaintenance.declinePendingSuggestion()
        val msg = "ঠিক আছে, এই ফিচারটি যোগ করব না এবং শিগগিরই একই বিষয়ে আর জিজ্ঞাসা করব না।"
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)
    }

    private fun handleMemoryDeleteCommand(
        rawCommand: String,
        saveUserTurn: Boolean,
        speakResult: Boolean
    ) {
        viewModelScope.launch {
            if (saveUserTurn) {
                repository.saveMessage(ChatMessageEntity(role = "user", text = rawCommand))
            }
            val lower = rawCommand.lowercase()
            if (lower.contains("all memory") || lower.contains("everything") || lower.contains("সব মেমরি") || lower == "forget all") {
                memoryNotesManager.clearAllNotes()
                val msg = "আপনার নির্দেশমতো সংরক্ষিত সব মেমরি মুছে ফেলা হয়েছে।"
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = speakResult)
            } else {
                val target = extractCommandRemainder(
                    rawCommand,
                    listOf(
                        "forget about", "forget that", "forget",
                        "delete from memory", "delete my memory", "remove from memory",
                        "clear memory about", "ভুলে যাও", "মেমরি মুছে ফেলো", "মেমরি মুছো", "মেমরি ডিলিট করো"
                    )
                )
                val removed = memoryNotesManager.forgetMatchingMemories(target.ifBlank { rawCommand })
                val msg = if (removed > 0) {
                    "আপনার নির্দেশমতো \"$target\" সম্পর্কিত $removed টি মেমরি মুছে ফেলা হয়েছে।"
                } else {
                    "\"$target\" সম্পর্কিত কোনো সংরক্ষিত মেমরি পাওয়া যায়নি; অন্য মেমরি অক্ষত আছে।"
                }
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = speakResult)
            }
        }
    }

    fun runAppDiagnosticsNow() {
        launchBackgroundTask("System Diagnostics") {
            val app = getApplication<Application>()
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            val netOk = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val micOk = ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            val report = diagnosticsMonitor.runFastSystemCheck(
                hasApiKey = hasApiKey.value,
                isNetworkConnected = netOk,
                isAccessibilityConnected = isAccessibilityConnected.value,
                hasMicPermission = micOk,
                isSpeechAvailable = voiceInputManager.isAvailable(),
                memoryNotesBytes = memoryNotesManager.getFileSizeBytes()
            )
            val conciseResult = selfMaintenance.summarizeFastSystemCheck(report)
            _snackbarMessage.value = if (report.problems.isEmpty()) {
                "সিস্টেম চেক সম্পন্ন (${report.elapsedMs}ms)"
            } else {
                "${report.problems.size}টি সমস্যা পাওয়া গেছে"
            }
            val firstFixable = report.problems.firstOrNull {
                it.id != "no_internet" && it.id != "missing_api_key" && it.id != "missing_mic_permission"
            }
            if (firstFixable != null) {
                selfMaintenance.queueProblemForPermission(firstFixable)
                postAssistantSystemNote(
                    "$conciseResult\nFix \"${firstFixable.title}\"? Say \"yes\" or \"no\".",
                    speak = canUseLocalTts()
                )
            } else {
                postAssistantSystemNote(conciseResult, speak = canUseLocalTts())
            }
        }
    }

    fun approveProblemFix(problem: DetectedProblem) {
        selfMaintenance.queueProblemForPermission(problem)
        when (val decision = selfMaintenance.respondToProblemFixPermission(approved = true)) {
            is ProblemPermissionDecision.AskConfirmation -> {
                postAssistantSystemNote(decision.promptText, speak = canUseLocalTts())
            }
            is ProblemPermissionDecision.AlreadyFixed -> {
                _snackbarMessage.value = decision.message
                postAssistantSystemNote(decision.message, speak = false)
            }
            is ProblemPermissionDecision.Cancelled -> {
                _snackbarMessage.value = decision.message
                postAssistantSystemNote(decision.message, speak = false)
            }
            is ProblemPermissionDecision.ApprovedToFix -> {
                launchBackgroundTask("Problem Auto-Fix") {
                    val approvedProb = decision.problem
                    // Accessibility & missing API key are user-settings actions, not code bugs
                    if (approvedProb.id == "accessibility_disabled") {
                        val backup = selfMaintenance.createBackupSnapshot("Before opening Accessibility settings").getOrNull()
                        diagnosticsMonitor.resolveProblem(approvedProb.id)
                        memoryNotesManager.appendOwnerDecision("Fix problem (${approvedProb.title})", approved = true)
                        memoryNotesManager.appendSelfUpdateLog(
                            kind = "Bug Fix (${approvedProb.title})",
                            summary = "Opened Android Accessibility settings for owner.",
                            backupRef = backup?.id.orEmpty(),
                            outcome = "Fix finished."
                        )
                        phoneControlBridge.openAccessibilitySettings()
                        postAssistantSystemNote("Fix finished. Accessibility সেটিংস খুলে দিয়েছি—অনুগ্রহ করে JARVIS চালু করুন।", speak = false)
                        return@launchBackgroundTask
                    }

                    val result = selfMaintenance.executeApprovedProblemFix(approvedProb)
                    when (result) {
                        is MaintenanceStatus.Finished -> {
                            val linkPart = if (result.linkUrl.isNotBlank()) "\n${result.linkUrl}" else ""
                            val msg = result.bengaliReport.ifBlank { "${result.message}\n${result.simpleSummary}" } + linkPart
                            _snackbarMessage.value = result.message
                            postAssistantSystemNote(msg, speak = canUseLocalTts())
                        }
                        is MaintenanceStatus.Failed -> {
                            val msg = result.bengaliReport.ifBlank { result.message }
                            _snackbarMessage.value = result.message
                            postAssistantSystemNote(msg, speak = false)
                        }
                        else -> Unit
                    }
                }
            }
            ProblemPermissionDecision.NotHandled -> Unit
        }
    }

    fun declineProblemFix() {
        selfMaintenance.declinePendingProblemFix()
        val msg = "ঠিক আছে, সমস্যাটি ঠিক করার জন্য কোনো পরিবর্তন করিনি।"
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)
    }

    fun createManualBackup() {
        viewModelScope.launch {
            selfMaintenance.createBackupSnapshot("Manual Owner Backup").onSuccess { bk ->
                val msg = "ব্যাকআপ তৈরি হয়েছে: ${bk.id}" +
                    if (bk.gitBranchName.isNotBlank()) " (GitHub: ${bk.gitBranchName})" else ""
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = false)
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "ব্যাকআপ তৈরি করা যায়নি।"
            }
        }
    }

    fun restoreBackupRecord(record: BackupRecord) {
        viewModelScope.launch {
            selfMaintenance.restoreBackup(record).onSuccess { msg ->
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = false)
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "ব্যাকআপ রিস্টোর করা যায়নি।"
            }
        }
    }

    fun saveGitHubRepoAndToken(repoFullName: String, token: String) {
        gitHubStore.saveRepoAndToken(repoFullName, token).onSuccess { cfg ->
            val savedMsg = "Saved ${cfg.repoFullName} (branch: ${cfg.branch}) using encrypted storage."
            _gitHubTestState.value = GitHubTestState.Success(savedMsg)
            _snackbarMessage.value = savedMsg
            // Silently align default branch with GitHub repo if network/token is available
            val storedToken = gitHubStore.getTokenResult().getOrNull()
            if (!storedToken.isNullOrBlank()) {
                viewModelScope.launch {
                    gitHubSyncClient.inspectRepository(cfg, storedToken).onSuccess { meta ->
                        if (meta.defaultBranch.isNotBlank() && meta.defaultBranch != cfg.branch) {
                            gitHubStore.updateBranch(meta.defaultBranch)
                        }
                    }
                }
            }
        }.onFailure { err ->
            val msg = err.message ?: "Could not save GitHub repository and token."
            _gitHubTestState.value = GitHubTestState.Error(msg)
            _snackbarMessage.value = msg
        }
    }

    fun testGitHubConnection(repoFullNameInput: String, tokenInput: String) {
        val savedConfig = gitHubStore.config.value
        val parsed = if (repoFullNameInput.isNotBlank()) {
            GitHubCredentialStore.parseOwnerAndRepo(repoFullNameInput)
        } else if (savedConfig.hasRepoTarget) {
            savedConfig.owner to savedConfig.repo
        } else {
            null
        }

        if (parsed == null) {
            val err = "Enter a valid repository in the format username/repo."
            _gitHubTestState.value = GitHubTestState.Error(err)
            _snackbarMessage.value = err
            return
        }

        val tokenToUse = tokenInput.trim().ifBlank {
            gitHubStore.getTokenResult().getOrNull().orEmpty()
        }
        if (tokenToUse.isBlank()) {
            val err = "Enter your GitHub personal access token (or save one first)."
            _gitHubTestState.value = GitHubTestState.Error(err)
            _snackbarMessage.value = err
            return
        }

        _gitHubTestState.value = GitHubTestState.Testing
        viewModelScope.launch {
            val branchHint = savedConfig.branch.ifBlank { "main" }
            val result = gitHubSyncClient.testWriteAccess(
                owner = parsed.first,
                repo = parsed.second,
                branch = branchHint,
                token = tokenToUse
            )
            if (result.success) {
                if (savedConfig.owner.equals(parsed.first, ignoreCase = true) &&
                    savedConfig.repo.equals(parsed.second, ignoreCase = true) &&
                    result.defaultBranch.isNotBlank() &&
                    result.defaultBranch != savedConfig.branch
                ) {
                    gitHubStore.updateBranch(result.defaultBranch)
                }
                _gitHubTestState.value = GitHubTestState.Success(result.message)
                _snackbarMessage.value = result.message
            } else {
                _gitHubTestState.value = GitHubTestState.Error(result.message)
                _snackbarMessage.value = result.message
            }
        }
    }

    fun saveGitHubConfig(owner: String, repo: String, branch: String, token: String) {
        gitHubStore.saveConfig(owner, repo, branch, token).onSuccess { cfg ->
            val msg = "Saved ${cfg.owner}/${cfg.repo} (${cfg.branch}) securely."
            _gitHubTestState.value = GitHubTestState.Success(msg)
            _snackbarMessage.value = msg
        }.onFailure { err ->
            val msg = err.message ?: "Could not save GitHub repository and token."
            _gitHubTestState.value = GitHubTestState.Error(msg)
            _snackbarMessage.value = msg
        }
    }

    fun clearGitHubConfig() {
        gitHubStore.clearConfig()
        _gitHubTestState.value = GitHubTestState.Idle
        _snackbarMessage.value = "GitHub repository and token cleared."
    }

    fun openGitHubLatestApk(onOpenUrl: (String) -> Unit) {
        val cfg = gitHubStore.config.value
        if (!cfg.hasRepoTarget) {
            _gitHubApkUiState.value = GitHubApkUiState.NeedsRepoSetup()
            return
        }
        resolveAndOpenGitHubApk(cfg, onOpenUrl)
    }

    fun saveGitHubRepoAndOpenApk(
        owner: String,
        repo: String,
        token: String,
        onOpenUrl: (String) -> Unit
    ) {
        val branch = gitHubStore.config.value.branch.ifBlank { "main" }
        gitHubStore.saveConfig(owner, repo, branch, token).onSuccess { savedCfg ->
            resolveAndOpenGitHubApk(savedCfg, onOpenUrl)
        }.onFailure { err ->
            _gitHubApkUiState.value = GitHubApkUiState.NeedsRepoSetup(
                err.message ?: "সঠিক GitHub Owner এবং Repo নাম দিন।"
            )
        }
    }

    fun openGitHubSetupEditor() {
        _gitHubApkUiState.value = GitHubApkUiState.NeedsRepoSetup()
    }

    fun dismissGitHubApkUi() {
        _gitHubApkUiState.value = GitHubApkUiState.Hidden
    }

    private fun resolveAndOpenGitHubApk(
        cfg: GitHubRepoConfig,
        onOpenUrl: (String) -> Unit
    ) {
        viewModelScope.launch {
            _gitHubApkUiState.value = GitHubApkUiState.Checking
            val optionalToken = gitHubStore.getTokenResult().getOrNull()
            when (val res = gitHubSyncClient.resolveLatestApkReleaseOrBuild(cfg, optionalToken)) {
                is GitHubApkResolution.ReleaseReady -> {
                    if (res.downloadVerified) {
                        _gitHubApkUiState.value = GitHubApkUiState.Hidden
                        _snackbarMessage.value = "যাচাইকৃত রিলিজ খোলা হচ্ছে (${res.releaseTag}: ${res.apkFileName})"
                        onOpenUrl(res.releasePageUrl)
                    } else {
                        _gitHubApkUiState.value = GitHubApkUiState.VerifiedReleasePrompt(
                            releasePageUrl = res.releasePageUrl,
                            directApkUrl = res.directApkUrl,
                            releaseTag = res.releaseTag,
                            apkFileName = res.apkFileName,
                            sizeBytes = res.sizeBytes,
                            downloadVerified = false
                        )
                    }
                }
                is GitHubApkResolution.ActionsArtifactOnly -> {
                    _gitHubApkUiState.value = GitHubApkUiState.ActionsBuildPrompt(
                        actionsRunUrl = res.actionsRunUrl,
                        artifactName = res.artifactName,
                        sizeBytes = res.sizeBytes
                    )
                }
                is GitHubApkResolution.Unavailable -> {
                    _gitHubApkUiState.value = GitHubApkUiState.NeedsRepoSetup(res.reason)
                }
            }
        }
    }

    fun scanStorageAndPrompt() {
        viewModelScope.launch {
            checkStorageAndPromptIfLow(announceOnlyIfLow = false)
        }
    }

    private fun checkStorageAndPromptIfLow(announceOnlyIfLow: Boolean) {
        val status = storageCleanupManager.getStorageStatus()
        _storageStatus.value = status
        if (announceOnlyIfLow && !status.isLowStorage) return

        val files = storageCleanupManager.scanDisposableFiles()
            .filter { it.absolutePath !in ignoredFilesForSession }
        _disposableFiles.value = files

        if (files.isEmpty()) {
            if (!announceOnlyIfLow) {
                val msg = "ডিলিট করার মতো কোনো অপ্রয়োজনীয় ক্যাশ বা টেম্প ফাইল পাওয়া যায়নি।"
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = false)
            }
            return
        }

        val first = files.first()
        if (_pendingDeleteFile.value == null) {
            _pendingDeleteFile.value = first
            postAssistantSystemNote(
                "ফোনের জায়গা খালি করতে অপ্রয়োজনীয় ফাইল পাওয়া গেছে:\nফাইলের নাম: ${first.name} (${storageCleanupManager.formatBytes(first.sizeBytes)}, ${first.category})\nআপনার অনুমতি ছাড়া কিছু ডিলিট করব না। আমি কি এই ফাইলটি ডিলিট করব? \"yes\" (হ্যাঁ) বা \"no\" (না) বলুন।",
                speak = false
            )
        }
    }

    fun requestDeleteFilePermission(item: CleanableFileItem) {
        _pendingDeleteFile.value = item
    }

    fun confirmPendingFileDeletion() {
        val target = _pendingDeleteFile.value ?: return
        _pendingDeleteFile.value = null
        val deleted = storageCleanupManager.deleteExplicitlyApprovedFile(target)
        val newStatus = storageCleanupManager.getStorageStatus()
        _storageStatus.value = newStatus
        val remaining = storageCleanupManager.scanDisposableFiles()
            .filter { it.absolutePath !in ignoredFilesForSession }
        _disposableFiles.value = remaining

        val msg = if (deleted) {
            "\"${target.name}\" ডিলিট করা হয়েছে।"
        } else {
            "\"${target.name}\" নিরাপদে ডিলিট করা সম্ভব হয়নি বা এটি সুরক্ষিত ফাইল।"
        }
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)

        if (newStatus.isLowStorage && remaining.isNotEmpty()) {
            val nextFile = remaining.first()
            _pendingDeleteFile.value = nextFile
            postAssistantSystemNote(
                "স্টোরেজ এখনো কম আছে। পরের ফাইলটি হলো: ${nextFile.name} (${storageCleanupManager.formatBytes(nextFile.sizeBytes)}, ${nextFile.category})। এটি কি ডিলিট করব? \"yes\" বা \"no\" বলুন।",
                speak = false
            )
        }
    }

    fun declinePendingFileDeletion() {
        val target = _pendingDeleteFile.value ?: return
        _pendingDeleteFile.value = null
        ignoredFilesForSession.add(target.absolutePath)
        _disposableFiles.value = _disposableFiles.value.filter { it.absolutePath != target.absolutePath }
        val msg = "ঠিক আছে, \"${target.name}\" ফাইলটি রাখা হয়েছে (ডিলিট করা হয়নি)।"
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)
    }

    fun formatBytes(bytes: Long): String = storageCleanupManager.formatBytes(bytes)

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    override fun onCleared() {
        super.onCleared()
        activeVoiceReplyJob?.cancel()
        activeGenerationJob?.cancel()
        backgroundTaskScope.cancel()
        callMonitor.stop()
        autonomousLearner.destroy()
        webProjectBuilder.shutdown()
        liveVoiceManager.destroy()
        voiceInputManager.destroy()
        speechCoordinator.shutdown()
        JarvisVoiceForegroundService.stopService(getApplication())
    }
}
