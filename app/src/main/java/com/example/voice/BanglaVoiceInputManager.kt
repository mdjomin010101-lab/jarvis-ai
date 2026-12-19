package com.example.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed interface VoiceInputState {
    data object Idle : VoiceInputState
    data class Listening(
        val rmsDb: Float = 0f,
        val partialText: String = "",
        val isContinuous: Boolean = true
    ) : VoiceInputState
    data class PausedForReply(val isContinuous: Boolean = true) : VoiceInputState
    data class Error(val message: String) : VoiceInputState
}

data class VoiceFinalTranscript(
    val requestId: Long,
    val text: String,
    val endOfSpeechMs: Long,
    val transcriptReadyMs: Long
)

class BanglaVoiceInputManager(
    context: Context,
    recognizerFactory: ((Context) -> SpeechRecognizer)? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var recognizerFactory: ((Context) -> SpeechRecognizer)? = recognizerFactory

    internal fun setRecognizerFactoryForTest(factory: ((Context) -> SpeechRecognizer)?) {
        this.recognizerFactory = factory
        runOnMain {
            if (speechRecognizer == null && factory != null) {
                createAndAttachRecognizer()
            }
        }
    }

    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    internal var recognitionListener: RecognitionListener? = null
        private set
    private val creationCount = AtomicInteger(0)
    fun getRecognizerCreationCount(): Int = creationCount.get()

    private var isListeningEngineActive = false
    private var keepSessionAlive = false
    private var isPausedForAssistant = false
    private var continuousMode = true
    private var consecutiveNetworkErrors = 0

    private var onResultCallback: ((String) -> Unit)? = null
    private var onFinalTranscriptCallback: ((VoiceFinalTranscript) -> Unit)? = null
    private var onPartialResultCallback: ((String) -> Unit)? = null

    private var isAssistantSpeakingProvider: (() -> Boolean)? = null
    private var isLikelySelfEchoProvider: ((String) -> Boolean)? = null
    private var onBargeInCallback: ((String) -> Unit)? = null

    @Volatile
    private var voiceSensitivity: Float = 0.75f

    @Volatile
    private var patientListeningEnabled: Boolean = true

    private val _isWaitingForMoreSpeech = MutableStateFlow(false)
    val isWaitingForMoreSpeech: StateFlow<Boolean> = _isWaitingForMoreSpeech.asStateFlow()

    private val turnSequence = AtomicLong(0L)
    private val turnConsumed = AtomicBoolean(false)
    private val activeTurnEndOfSpeechMs = AtomicLong(0L)
    private val bargeInTriggeredForTurn = AtomicBoolean(false)
    private var consecutiveLoudFramesDuringTts = 0

    private var lastDispatchedNormalized: String = ""
    private var lastDispatchedAtMs: Long = 0L

    private var pendingUnfinishedText: String = ""
    private var pendingUnfinishedEosMs: Long = 0L
    private var pendingUnfinishedTurnId: Long = 0L
    private val pendingUnfinishedFlushRunnable = Runnable {
        flushPendingUnfinishedText()
    }

    fun setSensitivity(sensitivity: Float) {
        voiceSensitivity = sensitivity.coerceIn(0.1f, 1.0f)
    }

    fun setPatientListeningEnabled(enabled: Boolean) {
        patientListeningEnabled = enabled
        if (!enabled) {
            clearWaitingForMoreSpeech()
        }
    }

    fun clearWaitingForMoreSpeech() {
        runOnMain {
            mainHandler.removeCallbacks(pendingUnfinishedFlushRunnable)
            pendingUnfinishedText = ""
            pendingUnfinishedEosMs = 0L
            pendingUnfinishedTurnId = 0L
            _isWaitingForMoreSpeech.value = false
        }
    }

    fun setBargeInHandler(
        isAssistantSpeaking: () -> Boolean,
        isLikelySelfEcho: (String) -> Boolean,
        onBargeIn: (String) -> Unit
    ) {
        isAssistantSpeakingProvider = isAssistantSpeaking
        isLikelySelfEchoProvider = isLikelySelfEcho
        onBargeInCallback = onBargeIn
    }

    private fun buildRecognitionIntent(): Intent {
        val (completeSilenceMs, possibleSilenceMs) = computeVadSilenceWindowMs(voiceSensitivity)
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 350L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, possibleSilenceMs)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "বাংলায় বলুন...")
        }
    }

    private val restartRunnable = Runnable {
        if (keepSessionAlive && !isPausedForAssistant && !isListeningEngineActive) {
            beginListeningInternal()
        }
    }

    init {
        prewarm()
    }

    fun isAvailable(): Boolean =
        recognizerFactory != null || SpeechRecognizer.isRecognitionAvailable(appContext)

    /**
     * Pre-warms a single persistent SpeechRecognizer once on the Main thread so voice turns
     * start immediately without per-turn recreation or service-binding delay.
     */
    fun prewarm() {
        runOnMain {
            if (speechRecognizer == null && isAvailable()) {
                createAndAttachRecognizer()
            }
        }
    }

    fun startSession(
        continuous: Boolean,
        onPartialResult: ((String) -> Unit)? = null,
        onFinalResult: (String) -> Unit
    ) {
        startStreamingSession(
            continuous = continuous,
            onPartialResult = onPartialResult,
            onFinalTranscript = { transcript -> onFinalResult(transcript.text) }
        )
    }

    fun startStreamingSession(
        continuous: Boolean,
        onPartialResult: ((String) -> Unit)? = null,
        onFinalTranscript: (VoiceFinalTranscript) -> Unit
    ) {
        if (!isAvailable()) {
            _state.value = VoiceInputState.Error(
                "এই ডিভাইসে স্পিচ রিকগনিশন সার্ভিস পাওয়া যায়নি। আপনি নিচে বাংলায় টাইপ করতে পারেন।"
            )
            return
        }

        runOnMain {
            mainHandler.removeCallbacks(restartRunnable)
            onPartialResultCallback = onPartialResult
            onFinalTranscriptCallback = onFinalTranscript
            onResultCallback = { text ->
                val now = VoiceTimingLogger.nowMs()
                onFinalTranscript(
                    VoiceFinalTranscript(
                        requestId = turnSequence.get(),
                        text = text,
                        endOfSpeechMs = activeTurnEndOfSpeechMs.get().takeIf { it > 0L } ?: now,
                        transcriptReadyMs = now
                    )
                )
            }
            continuousMode = continuous
            keepSessionAlive = true
            isPausedForAssistant = false
            consecutiveNetworkErrors = 0
            consecutiveLoudFramesDuringTts = 0
            bargeInTriggeredForTurn.set(false)
            // If the warm recognizer is already actively listening on the same session, keep it running cleanly.
            if (!isListeningEngineActive) {
                beginListeningInternal()
            } else {
                _state.value = VoiceInputState.Listening(
                    rmsDb = 0f,
                    partialText = (_state.value as? VoiceInputState.Listening)?.partialText.orEmpty(),
                    isContinuous = continuousMode
                )
            }
        }
    }

    /**
     * Legacy helper kept for explicit non-continuous speech output flows.
     * In continuous warm mode, SpeechRecognizer stays warm for barge-in instead of tearing down.
     */
    fun pauseForAssistantOutput() {
        runOnMain {
            if (!keepSessionAlive || continuousMode) return@runOnMain
            isPausedForAssistant = true
            mainHandler.removeCallbacks(restartRunnable)
            cancelActiveEngineOnly()
            _state.value = VoiceInputState.PausedForReply(isContinuous = false)
        }
    }

    fun resumeAfterAssistantOutput() {
        runOnMain {
            if (!keepSessionAlive || !continuousMode) return@runOnMain
            isPausedForAssistant = false
            mainHandler.removeCallbacks(restartRunnable)
            if (!isListeningEngineActive) {
                beginListeningInternal()
            }
        }
    }

    fun stopSession() {
        runOnMain {
            keepSessionAlive = false
            isPausedForAssistant = false
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(pendingUnfinishedFlushRunnable)
            pendingUnfinishedText = ""
            pendingUnfinishedEosMs = 0L
            pendingUnfinishedTurnId = 0L
            _isWaitingForMoreSpeech.value = false
            cancelActiveEngineOnly()
            _state.value = VoiceInputState.Idle
        }
    }

    fun clearError() {
        if (_state.value is VoiceInputState.Error) {
            _state.value = VoiceInputState.Idle
        }
    }

    fun destroy() {
        runOnMain {
            keepSessionAlive = false
            isPausedForAssistant = false
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(pendingUnfinishedFlushRunnable)
            pendingUnfinishedText = ""
            pendingUnfinishedEosMs = 0L
            pendingUnfinishedTurnId = 0L
            _isWaitingForMoreSpeech.value = false
            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            } finally {
                speechRecognizer = null
                recognitionListener = null
                isListeningEngineActive = false
            }
        }
    }

    private fun beginListeningInternal() {
        if (!keepSessionAlive || isPausedForAssistant) return
        val recognizer = speechRecognizer ?: createAndAttachRecognizer()
        if (recognizer == null) {
            keepSessionAlive = false
            _state.value = VoiceInputState.Error("স্পিচ রিকগনিশন চালু করা যায়নি।")
            return
        }

        if (isListeningEngineActive) return

        try {
            turnSequence.incrementAndGet()
            turnConsumed.set(false)
            activeTurnEndOfSpeechMs.set(0L)
            bargeInTriggeredForTurn.set(false)
            consecutiveLoudFramesDuringTts = 0

            _state.value = VoiceInputState.Listening(
                rmsDb = 0f,
                partialText = "",
                isContinuous = continuousMode
            )
            isListeningEngineActive = true
            recognizer.startListening(buildRecognitionIntent())
        } catch (e: Exception) {
            isListeningEngineActive = false
            // Only recreate the binder if startListening actually threw (e.g. DeadObjectException)
            recreateRecognizerOnFatalBinderFailure()
            if (keepSessionAlive && !isPausedForAssistant) {
                mainHandler.postDelayed(restartRunnable, 120L)
            } else {
                _state.value = VoiceInputState.Error(
                    "মাইক চালু করতে সমস্যা হয়েছে: ${e.localizedMessage ?: "অজানা ত্রুটি"}"
                )
            }
        }
    }

    private fun cancelActiveEngineOnly() {
        try {
            if (isListeningEngineActive) {
                speechRecognizer?.cancel()
            }
        } catch (_: Exception) {
        } finally {
            isListeningEngineActive = false
        }
    }

    private fun recreateRecognizerOnFatalBinderFailure() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        recognitionListener = null
        isListeningEngineActive = false
        if (isAvailable()) {
            createAndAttachRecognizer()
        }
    }

    private fun createAndAttachRecognizer(): SpeechRecognizer? {
        if (!isAvailable()) return null
        val recognizer = recognizerFactory?.invoke(appContext)
            ?: SpeechRecognizer.createSpeechRecognizer(appContext)
        creationCount.incrementAndGet()

        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (keepSessionAlive && !isPausedForAssistant) {
                    _state.value = VoiceInputState.Listening(
                        rmsDb = 0f,
                        partialText = "",
                        isContinuous = continuousMode
                    )
                }
            }

            override fun onBeginningOfSpeech() {
                if (!keepSessionAlive || isPausedForAssistant) return
                val current = _state.value as? VoiceInputState.Listening
                _state.value = VoiceInputState.Listening(
                    rmsDb = 2f,
                    partialText = current?.partialText.orEmpty(),
                    isContinuous = continuousMode
                )
            }

            override fun onRmsChanged(rmsdB: Float) {
                val current = _state.value
                if (current is VoiceInputState.Listening) {
                    val sens = voiceSensitivity.coerceIn(0.1f, 1.0f)
                    val floorBoost = 1.2f + (sens * 2.2f)
                    val gainScale = 0.85f + (sens * 0.65f)
                    val adjusted = ((rmsdB + floorBoost) * gainScale).coerceIn(0f, 12f)
                    _state.value = current.copy(rmsDb = adjusted)

                    val speaking = isAssistantSpeakingProvider?.invoke() == true
                    if (speaking && !bargeInTriggeredForTurn.get()) {
                        val bargeInThreshold = (8.2f - sens * 1.4f).coerceIn(6.2f, 8.2f)
                        if (adjusted >= bargeInThreshold) {
                            consecutiveLoudFramesDuringTts++
                            if (consecutiveLoudFramesDuringTts >= 3 &&
                                bargeInTriggeredForTurn.compareAndSet(false, true)
                            ) {
                                VoiceTimingLogger.logStage(
                                    requestId = turnSequence.get(),
                                    stage = "barge_in_rms_detected",
                                    detail = "rms=$adjusted"
                                )
                                onBargeInCallback?.invoke("")
                            }
                        } else {
                            consecutiveLoudFramesDuringTts = 0
                        }
                    } else {
                        consecutiveLoudFramesDuringTts = 0
                    }
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                isListeningEngineActive = false
                val now = VoiceTimingLogger.nowMs()
                activeTurnEndOfSpeechMs.compareAndSet(0L, now)
                VoiceTimingLogger.logStage(
                    requestId = turnSequence.get(),
                    stage = "end_of_speech"
                )
            }

            override fun onError(error: Int) {
                isListeningEngineActive = false
                if (!keepSessionAlive || isPausedForAssistant) return
                if (turnConsumed.get()) return

                // Recoverable silence/busy/transient errors: keep SAME warm SpeechRecognizer instance, never recreate!
                val isSilenceOrTransient = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT

                if (isSilenceOrTransient && continuousMode) {
                    val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 120L else 40L
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.postDelayed(restartRunnable, delayMs)
                    return
                }

                val isRecoverableNetworkOrServer = error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_SERVER
                if (isRecoverableNetworkOrServer && continuousMode) {
                    consecutiveNetworkErrors++
                    val retryDelay = (350L * consecutiveNetworkErrors.coerceAtMost(4))
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.postDelayed(restartRunnable, retryDelay)
                    return
                }

                // Unrecoverable permission/language error: surface clearly in Bangla and stop session
                keepSessionAlive = false
                val message = when (error) {
                    SpeechRecognizer.ERROR_AUDIO ->
                        "মাইক্রোফোন অডিও রেকর্ডিংয়ে সমস্যা হয়েছে।"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "ভয়েস ইনপুটের জন্য মাইক্রোফোন অনুমতি প্রয়োজন।"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "ইন্টারনেট না থাকায় ভয়েস চেনা যায়নি। নেটওয়ার্ক চালু করুন বা বাংলায় টাইপ করুন।"
                    SpeechRecognizer.ERROR_NO_MATCH ->
                        "কথা স্পষ্টভাবে বোঝা যায়নি। আবার বলুন।"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        "কোনো কথা শোনা যায়নি।"
                    SpeechRecognizer.ERROR_SERVER ->
                        "স্পিচ সার্ভার থেকে সাড়া পাওয়া যায়নি।"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "এই ডিভাইসে বাংলা (bn-BD) স্পিচ প্যাক পাওয়া যায়নি।"
                    else ->
                        "ভয়েস ইনপুট ব্যর্থ হয়েছে (কোড: $error)।"
                }
                _state.value = VoiceInputState.Error(message)
            }

            override fun onResults(results: Bundle?) {
                isListeningEngineActive = false
                consecutiveNetworkErrors = 0
                if (!turnConsumed.compareAndSet(false, true)) {
                    // Already finalized this recognition turn (prevents duplicate final callbacks)
                    return
                }

                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim().orEmpty()
                val now = VoiceTimingLogger.nowMs()
                val eosMs = activeTurnEndOfSpeechMs.get().takeIf { it > 0L } ?: now
                val turnId = turnSequence.get()

                // Discard self-echo of assistant's own TTS speaker output
                if (text.isNotEmpty() && isLikelySelfEchoProvider?.invoke(text) == true) {
                    VoiceTimingLogger.logStage(turnId, "ignored_self_echo", detail = text.take(40))
                    rearmWarmIfContinuous()
                    return
                }

                if (text.isEmpty()) {
                    rearmWarmIfContinuous()
                    return
                }

                val combinedText = if (pendingUnfinishedText.isNotEmpty()) {
                    "$pendingUnfinishedText $text"
                } else {
                    text
                }

                if (patientListeningEnabled && isLikelyUnfinished(combinedText)) {
                    mainHandler.removeCallbacks(pendingUnfinishedFlushRunnable)
                    if (pendingUnfinishedText.isEmpty()) {
                        pendingUnfinishedEosMs = eosMs
                        pendingUnfinishedTurnId = turnId
                    }
                    pendingUnfinishedText = combinedText
                    _isWaitingForMoreSpeech.value = true
                    mainHandler.postDelayed(pendingUnfinishedFlushRunnable, UNFINISHED_WAIT_MS)
                    if (keepSessionAlive && !isPausedForAssistant) {
                        mainHandler.removeCallbacks(restartRunnable)
                        mainHandler.post(restartRunnable)
                    }
                    return
                }

                mainHandler.removeCallbacks(pendingUnfinishedFlushRunnable)
                val finalTurnId = if (pendingUnfinishedText.isNotEmpty() && pendingUnfinishedTurnId > 0L) pendingUnfinishedTurnId else turnId
                val finalEosMs = if (pendingUnfinishedText.isNotEmpty() && pendingUnfinishedEosMs > 0L) pendingUnfinishedEosMs else eosMs
                pendingUnfinishedText = ""
                pendingUnfinishedEosMs = 0L
                pendingUnfinishedTurnId = 0L
                _isWaitingForMoreSpeech.value = false

                dispatchFinalText(combinedText, finalTurnId, finalEosMs, now)
                rearmWarmIfContinuous()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isBlank()) return

                // Suppress assistant self-echo from partial barge-in/transcript display
                if (isAssistantSpeakingProvider?.invoke() == true) {
                    if (isLikelySelfEchoProvider?.invoke(partial) == true) {
                        return
                    }
                    // Genuine user speech during TTS playback -> immediate barge-in!
                    if (partial.length >= 2 && bargeInTriggeredForTurn.compareAndSet(false, true)) {
                        VoiceTimingLogger.logStage(
                            requestId = turnSequence.get(),
                            stage = "barge_in_partial_speech",
                            detail = partial.take(36)
                        )
                        onBargeInCallback?.invoke(partial)
                    }
                }

                val current = _state.value
                if (current is VoiceInputState.Listening) {
                    _state.value = current.copy(partialText = partial)
                    onPartialResultCallback?.invoke(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
        recognizer.setRecognitionListener(listener)
        recognitionListener = listener
        speechRecognizer = recognizer
        return recognizer
    }

    private fun flushPendingUnfinishedText() {
        val stored = pendingUnfinishedText
        _isWaitingForMoreSpeech.value = false
        if (stored.isEmpty()) return
        val now = VoiceTimingLogger.nowMs()
        val finalTurnId = pendingUnfinishedTurnId.takeIf { it > 0L } ?: turnSequence.get()
        val finalEosMs = pendingUnfinishedEosMs.takeIf { it > 0L } ?: now
        pendingUnfinishedText = ""
        pendingUnfinishedEosMs = 0L
        pendingUnfinishedTurnId = 0L
        dispatchFinalText(stored, finalTurnId, finalEosMs, now)
    }

    private fun dispatchFinalText(finalText: String, turnId: Long, eosMs: Long, now: Long) {
        if (finalText.isEmpty()) return
        if (isLikelySelfEchoProvider?.invoke(finalText) == true) {
            VoiceTimingLogger.logStage(turnId, "ignored_self_echo", detail = finalText.take(40))
            return
        }
        val normalized = normalizeUtterance(finalText)
        val isDuplicateWithinWindow = normalized.isNotBlank() &&
            normalized == lastDispatchedNormalized &&
            (now - lastDispatchedAtMs) < FINAL_DEBOUNCE_WINDOW_MS

        if (!isDuplicateWithinWindow) {
            lastDispatchedNormalized = normalized
            lastDispatchedAtMs = now
            VoiceTimingLogger.logStage(
                requestId = turnId,
                stage = "transcript_ready",
                deltaFromEndOfSpeechMs = (now - eosMs).coerceAtLeast(0L),
                detail = finalText.take(48)
            )

            if (isAssistantSpeakingProvider?.invoke() == true &&
                bargeInTriggeredForTurn.compareAndSet(false, true)
            ) {
                onBargeInCallback?.invoke(finalText)
            }

            onFinalTranscriptCallback?.invoke(
                VoiceFinalTranscript(
                    requestId = turnId,
                    text = finalText,
                    endOfSpeechMs = eosMs,
                    transcriptReadyMs = now
                )
            )
        }
    }

    private fun rearmWarmIfContinuous() {
        if (keepSessionAlive && continuousMode && !isPausedForAssistant) {
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.post(restartRunnable)
        } else {
            keepSessionAlive = false
            _state.value = VoiceInputState.Idle
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val FINAL_DEBOUNCE_WINDOW_MS = 1400L
        private const val UNFINISHED_WAIT_MS = 2500L

        private val UNFINISHED_CONNECTORS = setOf(
            "আর", "তো", "মানে", "কিন্তু", "এবং", "যে", "যদি", "তাহলে",
            "কারণ", "বা", "আবার", "এরপর", "তারপর", "ওই", "এই", "যেটা"
        )

        fun isLikelyUnfinished(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.endsWith("?") || trimmed.endsWith("।")) return false
            if (trimmed.endsWith(",") || trimmed.endsWith("...") || trimmed.endsWith("…")) return true
            val lastWord = trimmed
                .split(Regex("\\s+"))
                .lastOrNull()
                ?.trim { !it.isLetterOrDigit() && it !in '\u0980'..'\u09FF' }
                .orEmpty()
            return lastWord in UNFINISHED_CONNECTORS
        }

        internal fun computeVadSilenceWindowMs(sensitivity: Float): Pair<Long, Long> {
            val sens = sensitivity.coerceIn(0.1f, 1.0f)
            // Patient end-of-speech window: 2200ms to 3000ms (higher sensitivity = slightly shorter wait)
            val completeSilenceMs = (3000L - ((sens - 0.1f) / 0.9f) * 800L).toLong().coerceIn(2200L, 3000L)
            val possibleSilenceMs = (completeSilenceMs - 300L).coerceIn(1900L, 2700L)
            return completeSilenceMs to possibleSilenceMs
        }

        internal fun normalizeUtterance(raw: String): String {
            return raw
                .trim()
                .lowercase()
                .replace(Regex("[\\p{P}\\p{S}]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}
