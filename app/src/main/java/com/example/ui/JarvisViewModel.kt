package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AppDiagnosticsMonitor
import com.example.agent.AutonomousLearnerEngine
import com.example.agent.AutonomousStudyState
import com.example.agent.BackupRecord
import com.example.agent.BuiltWebProject
import com.example.agent.CallAndInterruptMonitor
import com.example.agent.CleanableFileItem
import com.example.agent.DetectedProblem
import com.example.agent.FeatureSuggestion
import com.example.agent.JarvisAccessibilityService
import com.example.agent.MaintenanceStatus
import com.example.agent.MemoryNotesManager
import com.example.agent.PendingUpdateRequest
import com.example.agent.PhoneActionResult
import com.example.agent.PhoneControlBridge
import com.example.agent.SelfMaintenanceEngine
import com.example.agent.StorageCleanupManager
import com.example.agent.StorageStatus
import com.example.agent.WebProjectBuilder
import com.example.data.ai.AiRepository
import com.example.data.ai.AiStreamEvent
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.ChatMessageEntity
import com.example.data.local.GitHubCredentialStore
import com.example.data.local.GitHubRepoConfig
import com.example.data.local.JarvisDatabase
import com.example.data.local.JarvisRepository
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.local.SecureKeyStore
import com.example.data.local.UserSettings
import com.example.data.remote.DocSearchResult
import com.example.data.remote.DocSearchService
import com.example.voice.BanglaTtsManager
import com.example.voice.BanglaVoiceInputManager
import com.example.voice.GeminiLiveVoiceManager
import com.example.voice.LiveVoiceState
import com.example.voice.TtsStatus
import com.example.voice.VoiceInputState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface ApiKeyVerificationState {
    data object Idle : ApiKeyVerificationState
    data object Verifying : ApiKeyVerificationState
    data class Success(val message: String, val modelId: String) : ApiKeyVerificationState
    data class Error(val message: String) : ApiKeyVerificationState
}

@OptIn(ExperimentalCoroutinesApi::class)
class JarvisViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = JarvisRepository(JarvisDatabase.getInstance(application).jarvisDao())
    private val preferences = AppPreferences(application)
    private val secureKeyStore = SecureKeyStore(application)
    private val docSearchService = DocSearchService()
    private val aiRepository: AiRepository = GeminiDirectAiRepository(secureKeyStore, preferences)

    // Autonomous Agent, Memory, Diagnostics & Self-Maintenance Managers
    val memoryNotesManager = MemoryNotesManager(application)
    val gitHubStore = GitHubCredentialStore(application)
    val diagnosticsMonitor = AppDiagnosticsMonitor(application)
    val phoneControlBridge = PhoneControlBridge(application)
    val storageCleanupManager = StorageCleanupManager(application)
    val webProjectBuilder = WebProjectBuilder(application, secureKeyStore, preferences, memoryNotesManager)
    val selfMaintenance = SelfMaintenanceEngine(
        context = application,
        secureKeyStore = secureKeyStore,
        preferences = preferences,
        gitHubStore = gitHubStore,
        memoryNotesManager = memoryNotesManager,
        diagnosticsMonitor = diagnosticsMonitor
    )
    val autonomousLearner = AutonomousLearnerEngine(
        context = application,
        repository = repository,
        docSearchService = docSearchService,
        memoryNotesManager = memoryNotesManager,
        phoneControlBridge = phoneControlBridge
    )

    val voiceInputManager = BanglaVoiceInputManager(application)
    val ttsManager = BanglaTtsManager(application)
    val liveVoiceManager = GeminiLiveVoiceManager(application, secureKeyStore, preferences)

    val hasApiKey: StateFlow<Boolean> = secureKeyStore.hasApiKey
    val userSettings: StateFlow<UserSettings> = preferences.settings
    val voiceInputState: StateFlow<VoiceInputState> = voiceInputManager.state
    val ttsStatus: StateFlow<TtsStatus> = ttsManager.status
    val liveVoiceState: StateFlow<LiveVoiceState> = liveVoiceManager.state
    val liveUserTranscript: StateFlow<String> = liveVoiceManager.liveUserTranscript
    val liveAssistantTranscript: StateFlow<String> = liveVoiceManager.liveAssistantTranscript

    // Agent Workspace & Maintenance States
    val isAccessibilityConnected: StateFlow<Boolean> = JarvisAccessibilityService.isConnected
    val studyState: StateFlow<AutonomousStudyState> = autonomousLearner.state
    val memoryNotesText: StateFlow<String> = memoryNotesManager.notesText
    val builtProjects: StateFlow<List<BuiltWebProject>> = webProjectBuilder.projects
    val maintenanceStatus: StateFlow<MaintenanceStatus> = selfMaintenance.status
    val detectedProblems: StateFlow<List<DetectedProblem>> = diagnosticsMonitor.problems
    val pendingProblemFix: StateFlow<DetectedProblem?> = selfMaintenance.pendingProblemFix
    val pendingSuggestion: StateFlow<FeatureSuggestion?> = selfMaintenance.pendingSuggestion
    val pendingUpdateApproval: StateFlow<PendingUpdateRequest?> = selfMaintenance.pendingUpdateApproval
    val maintenanceBackups: StateFlow<List<BackupRecord>> = selfMaintenance.backups
    val gitHubConfig: StateFlow<GitHubRepoConfig> = gitHubStore.config

    private val _screenSummary = MutableStateFlow("")
    val screenSummary: StateFlow<String> = _screenSummary.asStateFlow()

    private val _isBuildingWebProject = MutableStateFlow(false)
    val isBuildingWebProject: StateFlow<Boolean> = _isBuildingWebProject.asStateFlow()

    private val _storageStatus = MutableStateFlow(storageCleanupManager.getStorageStatus())
    val storageStatus: StateFlow<StorageStatus> = _storageStatus.asStateFlow()

    private val _disposableFiles = MutableStateFlow<List<CleanableFileItem>>(emptyList())
    val disposableFiles: StateFlow<List<CleanableFileItem>> = _disposableFiles.asStateFlow()

    private val _pendingDeleteFile = MutableStateFlow<CleanableFileItem?>(null)
    val pendingDeleteFile: StateFlow<CleanableFileItem?> = _pendingDeleteFile.asStateFlow()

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
            if (wasLiveActiveBeforeCall && userSettings.value.liveVoiceMode && hasApiKey.value) {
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

    private val _streamingReplyText = MutableStateFlow("")
    val streamingReplyText: StateFlow<String> = _streamingReplyText.asStateFlow()

    private val _assistantError = MutableStateFlow<String?>(null)
    val assistantError: StateFlow<String?> = _assistantError.asStateFlow()

    private val _apiKeyVerification = MutableStateFlow<ApiKeyVerificationState>(ApiKeyVerificationState.Idle)
    val apiKeyVerification: StateFlow<ApiKeyVerificationState> = _apiKeyVerification.asStateFlow()

    private var activeGenerationJob: Job? = null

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
        ttsManager.setSpeechRate(preferences.settings.value.speechRate)
        ttsManager.externalAudioSuppressor = { isLiveChatActive() }
        ttsManager.setOnQueueIdleListener {
            viewModelScope.launch {
                // Short acoustic tail guard before re-opening classic SpeechRecognizer mic
                delay(240L)
                if (!isLiveChatActive()) {
                    voiceInputManager.resumeAfterAssistantOutput()
                }
            }
        }
        voiceInputManager.prewarm()
        liveVoiceManager.prewarm()
        callMonitor.start()
        diagnosticsMonitor.installUncaughtExceptionMonitor()

        // Monitor autonomous study progress & completion
        autonomousLearner.setListeners(
            onProgress = { msg ->
                postAssistantSystemNote(msg, speak = false)
            },
            onCompleted = { msg ->
                postAssistantSystemNote(msg, speak = canUseLocalTts())
            }
        )

        // Immediately pause autonomous work if owner touches/uses the phone manually
        viewModelScope.launch {
            JarvisAccessibilityService.userTouchEvents.collect {
                autonomousLearner.pauseForUserTouch()
            }
        }

        // First-launch-only greeting + crash recovery prompt + low-storage check + periodic online suggestion check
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

            // Surface any real crash detected on previous run without fixing silently (Rule 9)
            diagnosticsMonitor.problems.value.firstOrNull()?.let { prevCrash ->
                selfMaintenance.queueProblemForPermission(prevCrash)
                postAssistantSystemNote(
                    "অ্যাপে একটি সমস্যা ধরা পড়েছে: ${prevCrash.simpleExplanation}\nআমি আপনার অনুমতি ছাড়া কিছু পরিবর্তন করব না। আমি কি সমস্যাটি ঠিক করার চেষ্টা করব? \"yes\" বা \"no\" বলুন।",
                    speak = false
                )
            }

            checkStorageAndPromptIfLow(announceOnlyIfLow = true)

            // Periodic online feature check (Rule 8) — never adds anything without owner "yes"
            if (hasApiKey.value && !isCallActive.value) {
                delay(3500L)
                val sug = selfMaintenance.checkOnlineFeatureSuggestion(force = false)
                if (sug != null) {
                    postAssistantSystemNote(
                        "একটি নতুন ফিচারের আইডিয়া পেয়েছি — **${sug.title}**: ${sug.simpleDescription}\n\nShould I add this? (\"yes\" / \"no\")",
                        speak = false
                    )
                }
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

        // Barge-in / stop active classic TTS or generation
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        _isGenerating.value = false
        _streamingReplyText.value = ""
        ttsManager.stop()
        _assistantError.value = null

        if (userSettings.value.liveVoiceMode) {
            voiceInputManager.stopSession()
            when (liveVoiceManager.state.value) {
                is LiveVoiceState.Speaking -> {
                    // Instant tap barge-in: stop JARVIS voice and listen to user right away!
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
        } else {
            liveVoiceManager.stopSession()
            voiceInputManager.startSession(
                continuous = userSettings.value.continuousVoiceMode
            ) { recognizedText ->
                sendUserMessage(recognizedText)
            }
        }
    }

    fun stopBanglaVoiceInput() {
        liveVoiceManager.stopSession()
        voiceInputManager.stopSession()
    }

    fun clearVoiceError() {
        voiceInputManager.clearError()
        liveVoiceManager.clearError()
    }

    fun sendUserMessage(rawText: String) {
        val text = rawText.trim()
        if (text.isBlank()) return

        // Rule 10 (Permission Rule — above all rules): Handle pending YES/NO approvals first!
        if (handlePendingOwnerApproval(text, saveUserTurn = true)) {
            return
        }

        // Handle direct autonomous & self-maintenance commands
        if (handleAutonomousOwnerCommand(text)) {
            return
        }

        if (!hasApiKey.value) {
            _assistantError.value = "Settings-এ API Key দিন"
            voiceInputManager.stopSession()
            return
        }

        // Interrupt any prior generation/TTS cleanly
        activeGenerationJob?.cancel()
        ttsManager.stop()
        if (!isLiveChatActive()) {
            voiceInputManager.pauseForAssistantOutput()
        }

        _assistantError.value = null
        _streamingReplyText.value = ""

        activeGenerationJob = viewModelScope.launch {
            _isGenerating.value = true
            val shouldSpeak = canUseLocalTts()
            val sentenceBuffer = StringBuilder()
            var insideCodeFence = false
            var ttsStarted = false

            try {
                // Save owner's instruction/message & read jarvis_memory_notes.md before every task
                memoryNotesManager.appendOwnerInstruction(text)
                val memoryContext = memoryNotesManager.readNotesBeforeTask(maxChars = 4000)

                val historyBefore = repository.getAllMessagesOnce()
                val relevantNotes = repository.findRelevantNotes(text)
                val userMsgId = repository.saveMessage(
                    ChatMessageEntity(
                        role = "user",
                        text = text
                    )
                )

                if (shouldSpeak) {
                    ttsManager.beginStreamedReply()
                    ttsStarted = true
                }

                var completed = false
                aiRepository.streamBanglaReply(
                    userQuery = text,
                    history = historyBefore,
                    matchedNotes = relevantNotes,
                    memoryNotesContext = memoryContext
                ).collect { event ->
                    when (event) {
                        is AiStreamEvent.TextDelta -> {
                            _streamingReplyText.value = event.accumulatedRaw
                            if (shouldSpeak) {
                                // Track code fences so code blocks aren't read character-by-character
                                val fenceCount = Regex("```").findAll(event.accumulatedRaw).count()
                                insideCodeFence = (fenceCount % 2) == 1
                                if (!insideCodeFence) {
                                    sentenceBuffer.append(event.delta)
                                    drainCompletedSentences(sentenceBuffer) { sentence ->
                                        ttsManager.speakStreamSentence(sentence, "stream_$userMsgId")
                                    }
                                }
                            }
                        }

                        is AiStreamEvent.Completed -> {
                            completed = true
                            val reply = event.reply
                            _streamingReplyText.value = ""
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
                                    ttsManager.speakStreamSentence(remaining, "msg_$savedMsgId")
                                }
                                ttsManager.finishStreamedReply()
                            } else if (!isLiveChatActive()) {
                                voiceInputManager.resumeAfterAssistantOutput()
                            }
                        }

                        is AiStreamEvent.Error -> {
                            _streamingReplyText.value = ""
                            if (ttsStarted) ttsManager.stop()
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
                    if (ttsStarted) ttsManager.finishStreamedReply()
                    if (!isLiveChatActive()) {
                        voiceInputManager.resumeAfterAssistantOutput()
                    }
                }
            } catch (e: CancellationException) {
                _streamingReplyText.value = ""
                if (ttsStarted) ttsManager.stop()
                throw e
            } catch (e: Exception) {
                _streamingReplyText.value = ""
                if (ttsStarted) ttsManager.stop()
                _assistantError.value = e.localizedMessage ?: "উত্তর তৈরি করতে সমস্যা হয়েছে।"
                voiceInputManager.stopSession()
            } finally {
                _isGenerating.value = false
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
            if (sentence.length >= 6 && !sentence.contains("```")) {
                onSentenceReady(sentence)
            }
        }
    }

    private fun findSentenceBoundary(text: String): Int? {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '।' || ch == '?' || ch == '!' || ch == '\n') {
                if (i >= 5) return i
            } else if (ch == '.' && i >= 12) {
                val next = text.getOrNull(i + 1)
                if (next == null || next.isWhitespace()) {
                    return i
                }
            }
        }
        return null
    }

    fun askAboutNote(note: KnowledgeNoteEntity) {
        val prompt = "${note.title} সম্পর্কে বাংলায় ব্যাখ্যা ও কোটলিন কোড দাও"
        sendUserMessage(prompt)
    }

    fun speakMessage(message: ChatMessageEntity) {
        if (isLiveChatActive()) {
            ttsManager.stop()
            return
        }
        voiceInputManager.pauseForAssistantOutput()
        ttsManager.speak(message.text, utteranceId = "msg_${message.id}")
    }

    fun stopSpeaking() {
        ttsManager.stop()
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
            ttsManager.stop()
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
        viewModelScope.launch {
            _isSearchingOnline.value = true
            _onlineSearchError.value = null
            val result = docSearchService.searchOnlineDocs(query)
            result.onSuccess { items ->
                _onlineResults.value = items
            }.onFailure { err ->
                _onlineSearchError.value = err.localizedMessage ?: "অনলাইন ডকুমেন্টেশন সার্চ ব্যর্থ হয়েছে।"
            }
            _isSearchingOnline.value = false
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
        if (!enabled) {
            liveVoiceManager.stopSession()
        } else {
            ttsManager.stop()
            voiceInputManager.stopSession()
        }
        preferences.setLiveVoiceMode(enabled)
    }
    fun setSpeechRate(rate: Float) {
        preferences.setSpeechRate(rate)
        ttsManager.setSpeechRate(rate)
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
        ttsManager.stop()

        liveVoiceManager.startSession(
            historyProvider = { repository.getAllMessagesOnce() },
            memoryNotesProvider = { memoryNotesManager.readNotesBeforeTask(maxChars = 2500) },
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
                }
            }
        )
    }

    private fun handlePendingOwnerApproval(rawText: String, saveUserTurn: Boolean): Boolean {
        val lower = rawText.trim().lowercase()
        val isYes = lower in listOf("yes", "y", "ok", "হ্যাঁ", "হ্যা", "ডিলিট করো", "মুছে ফেলো", "ঠিক করো", "আপডেট করো", "যোগ করো") ||
            lower == "yes delete it" || lower == "yes fix it" || lower == "yes add it" || lower == "yes update"
        val isNo = lower in listOf("no", "n", "না", "রাখো", "ডিলিট কোরো না", "থাকুক", "দরকার নেই", "বাদ দাও") ||
            lower.contains("don't delete") || lower.contains("do not delete") || lower.contains("don't add")

        if (!isYes && !isNo) return false

        val saveUserIfNeeded: () -> Unit = {
            if (saveUserTurn) {
                viewModelScope.launch { repository.saveMessage(ChatMessageEntity(role = "user", text = rawText.trim())) }
            }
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
            lower == "resume" || lower.contains("resume") || lower.contains("রিজিউম") -> {
                memoryNotesManager.readNotesBeforeTask()
                autonomousLearner.resumeByOwner()
            }
            isCodingStudyIntent(lower) -> {
                memoryNotesManager.readNotesBeforeTask()
                autonomousLearner.startCourse(openBrowser = !lower.contains("without browser"), restartFromBeginning = false)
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
                memoryNotesManager.readNotesBeforeTask()
                val res = phoneControlBridge.readScreen()
                _screenSummary.value = res.message
                postAssistantSystemNote(res.message, speak = false)
            }
            lower.contains("open youtube") || lower.contains("open the youtube") || lower.contains("ইউটিউব খোল") -> {
                memoryNotesManager.readNotesBeforeTask()
                val q = extractCommandRemainder(trimmed, listOf("open the youtube", "open youtube", "youtube", "ইউটিউব খোলো", "ইউটিউব খোল", "ইউটিউব"))
                phoneControlBridge.openYouTube(q)
            }
            lower.contains("open browser") || lower.contains("open the browser") || lower.contains("ব্রাউজার খোল") -> {
                memoryNotesManager.readNotesBeforeTask()
                val q = extractCommandRemainder(trimmed, listOf("open the browser", "open browser", "browser", "ব্রাউজার খোলো", "ব্রাউজার খোল", "ব্রাউজার"))
                phoneControlBridge.openBrowser(q)
            }
            lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("ট্যাপ ") -> {
                memoryNotesManager.readNotesBeforeTask()
                val target = extractCommandRemainder(trimmed, listOf("tap on", "tap", "click on", "click", "ট্যাপ করো", "ট্যাপ"))
                if (target.isNotBlank()) phoneControlBridge.tapElement(target)
            }
            lower.startsWith("type ") || lower.startsWith("টাইপ ") -> {
                memoryNotesManager.readNotesBeforeTask()
                val content = extractCommandRemainder(trimmed, listOf("type", "টাইপ করো", "টাইপ"))
                if (content.isNotBlank()) phoneControlBridge.typeText(content)
            }
            lower.contains("clean storage") || lower.contains("free up space") || lower.contains("স্টোরেজ পরিষ্কার") -> {
                checkStorageAndPromptIfLow(announceOnlyIfLow = false)
            }
        }
    }

    private fun isCodingStudyIntent(lower: String): Boolean {
        return lower.contains("learn coding") ||
            lower.contains("study coding") ||
            lower.contains("learn html") ||
            lower.contains("learn css") ||
            lower.contains("learn javascript") ||
            lower.contains("start learning") ||
            lower.contains("learn to code") ||
            lower.contains("কোডিং শেখ") ||
            lower.contains("কোডিং শিখ") ||
            lower.contains("html css") ||
            lower.contains("নিজে নিজে শেখ")
    }

    private fun isBuildWebProjectIntent(lower: String): Boolean {
        val actionWord = lower.contains("build ") || lower.contains("make ") || lower.contains("create ") ||
            lower.contains("বানাও") || lower.contains("বানিয়ে") || lower.contains("বানিয়ে") || lower.contains("তৈরি")
        val targetWord = lower.contains("game") || lower.contains("website") || lower.contains("web app") ||
            lower.contains("webpage") || lower.contains("site") || lower.contains("app") ||
            lower.contains("গেম") || lower.contains("ওয়েবসাইট") || lower.contains("ওয়েবসাইট") ||
            lower.contains("অ্যাপ") || lower.contains("সাইট")
        return actionWord && targetWord
    }

    private fun isSelfUpdateIntent(lower: String): Boolean {
        return lower.contains("update yourself") ||
            lower.contains("update your app") ||
            lower.contains("add new feature") ||
            lower.contains("add a feature") ||
            lower.contains("নিজেকে আপডেট") ||
            lower.contains("নতুন ফিচার যোগ") ||
            lower.contains("অ্যাপ আপডেট করো")
    }

    private fun isSuggestionCheckIntent(lower: String): Boolean {
        return lower.contains("suggest feature") ||
            lower.contains("suggest a feature") ||
            lower.contains("check for new feature") ||
            lower.contains("any feature idea") ||
            lower.contains("নতুন ফিচার সাজেশন")
    }

    private fun isDiagnosticsCheckIntent(lower: String): Boolean {
        return lower.contains("check problems") ||
            lower.contains("check for bugs") ||
            lower.contains("find problems") ||
            lower.contains("any errors") ||
            lower.contains("সমস্যা দেখ") ||
            lower.contains("কোনো সমস্যা আছে")
    }

    private fun handleAutonomousOwnerCommand(text: String): Boolean {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()

        // 1. Resume paused work
        if (lower == "resume" || lower == "রিজিউম" || lower == "কাজ শুরু করো" || lower == "আবার শুরু করো") {
            viewModelScope.launch {
                memoryNotesManager.readNotesBeforeTask()
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                val resumed = autonomousLearner.resumeByOwner()
                val reply = if (resumed) {
                    "ঠিক আছে, যেখান থেকে থেমেছিলাম সেখান থেকেই বাকি কাজ চালিয়ে যাচ্ছি।"
                } else {
                    "এই মুহূর্তে পজ করা কোনো কাজ নেই। চাইলে HTML, CSS, JavaScript শেখা শুরু করতে বলতে পারেন।"
                }
                postAssistantSystemNote(reply, speak = canUseLocalTts())
            }
            return true
        }

        // 2. Rule 7 & Rule 10: Self-update (backup + permission gate -> never auto-install)
        if (isSelfUpdateIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                requestSelfUpdate(trimmed)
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

        // 5. Autonomous coding study (checked BEFORE generic "open browser" so "open browser and learn coding" works!)
        if (isCodingStudyIntent(lower)) {
            viewModelScope.launch {
                memoryNotesManager.appendOwnerInstruction(trimmed)
                memoryNotesManager.readNotesBeforeTask()
                repository.saveMessage(ChatMessageEntity(role = "user", text = trimmed))
                val openBrowser = !lower.contains("without browser")
                autonomousLearner.startCourse(openBrowser = openBrowser, restartFromBeginning = false)
                postAssistantSystemNote(
                    "ঠিক আছে! আমি `jarvis_memory_notes.md` পড়ে নিয়ে HTML, CSS এবং JavaScript শেখা শুরু করছি (প্রয়োজনে ব্রাউজার খুলে)। ১টি কোর্স সম্পূর্ণ শেষ হলে থেমে আপনাকে জানাব।",
                    speak = canUseLocalTts()
                )
            }
            return true
        }

        // 6. Read screen via Accessibility
        if (lower.contains("read screen") || lower.contains("what's on screen") || lower.contains("on my screen") ||
            lower.contains("স্ক্রিন পড়") || lower.contains("স্ক্রিন পড়") || lower.contains("স্ক্রিনে কী")
        ) {
            executePhoneControlCommand(trimmed) { phoneControlBridge.readScreen() }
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
            executePhoneControlCommand(trimmed) { phoneControlBridge.openYouTube(query) }
            return true
        }

        // 8. Open Browser
        if (lower.startsWith("open browser") || lower.startsWith("open the browser") ||
            lower.contains("ব্রাউজার খোল") || lower.contains("ব্রাউজার চালু")
        ) {
            val query = extractCommandRemainder(
                trimmed,
                listOf("open the browser", "open browser", "ব্রাউজার খোলো", "ব্রাউজার খোল", "ব্রাউজার চালু করো", "browser")
            )
            executePhoneControlCommand(trimmed) { phoneControlBridge.openBrowser(query) }
            return true
        }

        // 9. Tap element
        if (lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("ট্যাপ ")) {
            val target = extractCommandRemainder(trimmed, listOf("tap on", "tap", "click on", "click", "ট্যাপ করো", "ট্যাপ"))
            if (target.isNotBlank()) {
                executePhoneControlCommand(trimmed) { phoneControlBridge.tapElement(target) }
                return true
            }
        }

        // 10. Type text
        if (lower.startsWith("type ") || lower.startsWith("টাইপ ")) {
            val content = extractCommandRemainder(trimmed, listOf("type", "টাইপ করো", "টাইপ"))
            if (content.isNotBlank()) {
                executePhoneControlCommand(trimmed) { phoneControlBridge.typeText(content) }
                return true
            }
        }

        // 11. Navigation back / home
        if (lower == "go back" || lower == "press back" || lower == "পেছনে যাও") {
            executePhoneControlCommand(trimmed) { phoneControlBridge.navigateBack() }
            return true
        }
        if (lower == "go home" || lower == "press home" || lower == "হোমে যাও") {
            executePhoneControlCommand(trimmed) { phoneControlBridge.navigateHome() }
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

    private fun executePhoneControlCommand(
        userPrompt: String,
        action: () -> PhoneActionResult
    ) {
        viewModelScope.launch {
            memoryNotesManager.appendOwnerInstruction(userPrompt)
            memoryNotesManager.readNotesBeforeTask()
            repository.saveMessage(ChatMessageEntity(role = "user", text = userPrompt))
            val res = action()
            if (res.message.contains("অ্যাপ:") || res.message.contains("[বাটন]")) {
                _screenSummary.value = res.message
            }
            postAssistantSystemNote(res.message, speak = canUseLocalTts())
        }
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
                voiceInputManager.pauseForAssistantOutput()
                ttsManager.speak(text, utteranceId = "agent_$id")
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
        memoryNotesManager.readNotesBeforeTask()
        val res = phoneControlBridge.openBrowser(urlOrQuery)
        _snackbarMessage.value = res.message
    }

    fun openYouTubeFromAgent() {
        memoryNotesManager.readNotesBeforeTask()
        val res = phoneControlBridge.openYouTube()
        _snackbarMessage.value = res.message
    }

    fun startAutonomousStudy(openBrowser: Boolean) {
        memoryNotesManager.readNotesBeforeTask()
        autonomousLearner.startCourse(openBrowser = openBrowser, restartFromBeginning = false)
        _snackbarMessage.value = "HTML, CSS ও JavaScript শেখা শুরু হয়েছে।"
    }

    fun pauseAutonomousStudy() {
        autonomousLearner.pauseManually()
    }

    fun resumeAutonomousStudy() {
        memoryNotesManager.readNotesBeforeTask()
        autonomousLearner.resumeByOwner()
    }

    fun buildWebProject(prompt: String) {
        if (prompt.isBlank() || _isBuildingWebProject.value) return
        viewModelScope.launch {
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
        if (saveUserMessage) {
            repository.saveMessage(ChatMessageEntity(role = "user", text = prompt))
        }
        _isBuildingWebProject.value = true
        val res = webProjectBuilder.buildWebProject(prompt)
        _isBuildingWebProject.value = false
        res.onSuccess { built ->
            memoryNotesManager.readNotesBeforeTask()
            val msg = "আপনার \"${built.title}\" ওয়েব অ্যাপ/গেম তৈরি হয়ে গেছে!\nব্রাউজারে খেলতে বা দেখতে নিচের লিংক ওপেন করুন:\n${built.url}"
            _snackbarMessage.value = "তৈরি সম্পন্ন: ${built.title}"
            postAssistantSystemNote(msg, speak = canUseLocalTts())
        }.onFailure { err ->
            val msg = err.localizedMessage ?: "ওয়েব প্রজেক্ট তৈরি করা যায়নি।"
            diagnosticsMonitor.reportProblem(
                key = "web_builder_error",
                title = "ওয়েব গেম/সাইট তৈরি সমস্যা",
                simpleExplanation = msg,
                suspectedFile = "app/src/main/java/com/example/agent/WebProjectBuilder.kt",
                technicalDetail = msg
            )
            _snackbarMessage.value = msg
            postAssistantSystemNote(msg, speak = false)
        }
    }

    // ---- Rule 7-10 Self-Updating, Feature Suggestions & Problem Fixing ----

    fun requestSelfUpdate(description: String) {
        val clean = description.trim()
        if (clean.isBlank()) return
        selfMaintenance.queueUpdateForPermission(clean, fromSuggestion = false)
        postAssistantSystemNote(
            "আমি নিজের প্রজেক্টের কোডে এই পরিবর্তনটি করার আগে বর্তমান ভার্সনের ব্যাকআপ নেব এবং শুধু নিজের অ্যাপের কোড আপডেট করব (ইনস্টল করব না): \"$clean\"। শুরু করতে \"yes\" (হ্যাঁ) বা বাতিল করতে \"no\" (না) বলুন।",
            speak = false
        )
    }

    fun confirmPendingSelfUpdate() {
        val req = pendingUpdateApproval.value ?: return
        viewModelScope.launch {
            val result = selfMaintenance.executeApprovedSelfUpdate(req.description)
            when (result) {
                is MaintenanceStatus.Finished -> {
                    val linkPart = if (result.linkUrl.isNotBlank()) "\n${result.linkUrl}" else ""
                    val msg = "${result.message}\n${result.simpleSummary}$linkPart"
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(msg, speak = canUseLocalTts())
                }
                is MaintenanceStatus.Failed -> {
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(result.message, speak = false)
                }
                else -> Unit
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
        viewModelScope.launch {
            val sug = selfMaintenance.checkOnlineFeatureSuggestion(force = true)
            if (sug == null) {
                val msg = "এই মুহূর্তে নতুন কোনো ফিচার সাজেশন পাওয়া যায়নি (অনলাইন সংযোগ ও API Key চালু থাকলে আবার চেষ্টা করব)।"
                _snackbarMessage.value = msg
                postAssistantSystemNote(msg, speak = false)
            } else {
                postAssistantSystemNote(
                    "নতুন ফিচারের আইডিয়া — **${sug.title}**: ${sug.simpleDescription}\n\nShould I add this? (\"yes\" / \"no\")",
                    speak = false
                )
            }
        }
    }

    fun acceptPendingSuggestion() {
        val sug = selfMaintenance.acceptPendingSuggestionAndPrepareUpdate() ?: return
        viewModelScope.launch {
            val desc = "Add suggested feature: ${sug.title} — ${sug.simpleDescription}"
            val result = selfMaintenance.executeApprovedSelfUpdate(desc)
            when (result) {
                is MaintenanceStatus.Finished -> {
                    val linkPart = if (result.linkUrl.isNotBlank()) "\n${result.linkUrl}" else ""
                    val msg = "${result.message}\n${result.simpleSummary}$linkPart"
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(msg, speak = canUseLocalTts())
                }
                is MaintenanceStatus.Failed -> {
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(result.message, speak = false)
                }
                else -> Unit
            }
        }
    }

    fun declinePendingSuggestion() {
        selfMaintenance.declinePendingSuggestion()
        val msg = "ঠিক আছে, এই ফিচারটি যোগ করব না এবং শিগগিরই একই বিষয়ে আর জিজ্ঞাসা করব না।"
        _snackbarMessage.value = msg
        postAssistantSystemNote(msg, speak = false)
    }

    fun runAppDiagnosticsNow() {
        val found = diagnosticsMonitor.runHealthCheck(
            hasApiKey = hasApiKey.value,
            isAccessibilityConnected = isAccessibilityConnected.value,
            memoryNotesBytes = memoryNotesManager.getFileSizeBytes(),
            isWebServerRunning = true
        )
        if (found.isEmpty()) {
            val msg = "সবকিছু ঠিকঠাক কাজ করছে—অ্যাপের ভেতরে কোনো ত্রুটি পাওয়া যায়নি।"
            _snackbarMessage.value = msg
            postAssistantSystemNote(msg, speak = false)
        } else {
            val first = found.first()
            selfMaintenance.queueProblemForPermission(first)
            postAssistantSystemNote(
                "সমস্যা পাওয়া গেছে (${first.title}): ${first.simpleExplanation}\nআপনার অনুমতি ছাড়া ঠিক করব না। সমস্যাটি কি ঠিক করব? \"yes\" বা \"no\" বলুন।",
                speak = false
            )
        }
    }

    fun approveProblemFix(problem: DetectedProblem) {
        viewModelScope.launch {
            // Accessibility & missing API key are user-settings actions, not code bugs
            if (problem.id == "accessibility_disabled") {
                val backup = selfMaintenance.createBackupSnapshot("Before opening Accessibility settings").getOrNull()
                diagnosticsMonitor.resolveProblem(problem.id)
                selfMaintenance.clearPendingProblemFix()
                memoryNotesManager.appendOwnerDecision("Fix problem (${problem.title})", approved = true)
                memoryNotesManager.appendSelfUpdateLog(
                    kind = "Bug Fix (${problem.title})",
                    summary = "Opened Android Accessibility settings for owner.",
                    backupRef = backup?.id.orEmpty(),
                    outcome = "Fix finished."
                )
                phoneControlBridge.openAccessibilitySettings()
                postAssistantSystemNote("Fix finished. Accessibility সেটিংস খুলে দিয়েছি—অনুগ্রহ করে JARVIS চালু করুন।", speak = false)
                return@launch
            }

            val result = selfMaintenance.executeApprovedProblemFix(problem)
            when (result) {
                is MaintenanceStatus.Finished -> {
                    val linkPart = if (result.linkUrl.isNotBlank()) "\n${result.linkUrl}" else ""
                    val msg = "${result.message}\n${result.simpleSummary}$linkPart"
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(msg, speak = canUseLocalTts())
                }
                is MaintenanceStatus.Failed -> {
                    _snackbarMessage.value = result.message
                    postAssistantSystemNote(result.message, speak = false)
                }
                else -> Unit
            }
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

    fun saveGitHubConfig(owner: String, repo: String, branch: String, token: String) {
        gitHubStore.saveConfig(owner, repo, branch, token).onSuccess { cfg ->
            _snackbarMessage.value = "GitHub সেভ হয়েছে: ${cfg.owner}/${cfg.repo} (${cfg.branch})"
        }.onFailure { err ->
            _snackbarMessage.value = err.message ?: "GitHub তথ্য সংরক্ষণ করা যায়নি।"
        }
    }

    fun clearGitHubConfig() {
        gitHubStore.clearConfig()
        _snackbarMessage.value = "GitHub তথ্য মুছে ফেলা হয়েছে।"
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
        activeGenerationJob?.cancel()
        callMonitor.stop()
        autonomousLearner.destroy()
        webProjectBuilder.shutdown()
        liveVoiceManager.destroy()
        voiceInputManager.destroy()
        ttsManager.shutdown()
    }
}
