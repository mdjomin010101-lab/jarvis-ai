package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ai.AiRepository
import com.example.data.ai.AiStreamEvent
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.ChatMessageEntity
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
        ttsManager.setOnQueueIdleListener {
            viewModelScope.launch {
                // Short acoustic tail guard before re-opening classic SpeechRecognizer mic
                delay(240L)
                voiceInputManager.resumeAfterAssistantOutput()
            }
        }
        voiceInputManager.prewarm()
        liveVoiceManager.prewarm()

        // First-launch-only greeting: never repeats on subsequent queries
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
                    liveVoiceManager.startSession(
                        historyProvider = { repository.getAllMessagesOnce() },
                        onTurnCompleted = { userTxt, assistantTxt ->
                            viewModelScope.launch {
                                if (userTxt.isNotBlank()) {
                                    repository.saveMessage(
                                        ChatMessageEntity(
                                            role = "user",
                                            text = userTxt
                                        )
                                    )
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

        if (!hasApiKey.value) {
            _assistantError.value = "Settings-এ API Key দিন"
            voiceInputManager.stopSession()
            return
        }

        // Interrupt any prior generation/TTS cleanly
        activeGenerationJob?.cancel()
        ttsManager.stop()
        voiceInputManager.pauseForAssistantOutput()

        _assistantError.value = null
        _streamingReplyText.value = ""

        activeGenerationJob = viewModelScope.launch {
            _isGenerating.value = true
            val shouldSpeak = userSettings.value.autoSpeakReplies
            val sentenceBuffer = StringBuilder()
            var insideCodeFence = false
            var ttsStarted = false

            try {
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
                    matchedNotes = relevantNotes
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
                            if (shouldSpeak) {
                                val remaining = sentenceBuffer.toString().trim()
                                if (remaining.isNotBlank() && !remaining.contains("```")) {
                                    ttsManager.speakStreamSentence(remaining, "msg_$savedMsgId")
                                }
                                ttsManager.finishStreamedReply()
                            } else {
                                voiceInputManager.resumeAfterAssistantOutput()
                            }
                        }

                        is AiStreamEvent.Error -> {
                            _streamingReplyText.value = ""
                            if (ttsStarted) ttsManager.stop()
                            _assistantError.value = event.message
                            // Stop continuous mic on unrecoverable API/key error so user sees the error clearly
                            voiceInputManager.stopSession()
                        }
                    }
                }

                if (!completed && _assistantError.value == null) {
                    if (ttsStarted) ttsManager.finishStreamedReply()
                    voiceInputManager.resumeAfterAssistantOutput()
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
        voiceInputManager.pauseForAssistantOutput()
        ttsManager.speak(message.text, utteranceId = "msg_${message.id}")
    }

    fun stopSpeaking() {
        ttsManager.stop()
        voiceInputManager.resumeAfterAssistantOutput()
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

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    override fun onCleared() {
        super.onCleared()
        activeGenerationJob?.cancel()
        liveVoiceManager.destroy()
        voiceInputManager.destroy()
        ttsManager.shutdown()
    }
}
