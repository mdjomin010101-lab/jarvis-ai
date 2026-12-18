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

class BanglaVoiceInputManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningEngineActive = false
    private var keepSessionAlive = false
    private var isPausedForAssistant = false
    private var continuousMode = true
    private var consecutiveNetworkErrors = 0
    private var onResultCallback: ((String) -> Unit)? = null
    private var onPartialResultCallback: ((String) -> Unit)? = null
    @Volatile
    private var voiceSensitivity: Float = 0.75f

    fun setSensitivity(sensitivity: Float) {
        voiceSensitivity = sensitivity.coerceIn(0.1f, 1.0f)
    }

    private fun buildRecognitionIntent(): Intent {
        val sens = voiceSensitivity.coerceIn(0.1f, 1.0f)
        val completeSilenceMs = 1100L + (sens * 800L).toLong()
        val possibleSilenceMs = 700L + (sens * 500L).toLong()
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, possibleSilenceMs)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "বাংলায় বলুন...")
        }
    }

    private val restartRunnable = Runnable {
        if (keepSessionAlive && !isPausedForAssistant) {
            beginListeningInternal()
        }
    }

    init {
        prewarm()
    }

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    /**
     * Pre-warms SpeechRecognizer on the Main thread so tapping the mic starts immediately
     * without service-binding delay.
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
        if (!isAvailable()) {
            _state.value = VoiceInputState.Error(
                "এই ডিভাইসে স্পিচ রিকগনিশন সার্ভিস পাওয়া যায়নি। আপনি নিচে বাংলায় টাইপ করতে পারেন।"
            )
            return
        }

        runOnMain {
            mainHandler.removeCallbacks(restartRunnable)
            onPartialResultCallback = onPartialResult
            onResultCallback = onFinalResult
            continuousMode = continuous
            keepSessionAlive = true
            isPausedForAssistant = false
            consecutiveNetworkErrors = 0
            beginListeningInternal()
        }
    }

    fun pauseForAssistantOutput() {
        runOnMain {
            if (!keepSessionAlive) return@runOnMain
            isPausedForAssistant = true
            mainHandler.removeCallbacks(restartRunnable)
            cancelActiveEngineOnly()
            _state.value = VoiceInputState.PausedForReply(isContinuous = continuousMode)
        }
    }

    fun resumeAfterAssistantOutput() {
        runOnMain {
            if (!keepSessionAlive || !continuousMode) return@runOnMain
            isPausedForAssistant = false
            mainHandler.removeCallbacks(restartRunnable)
            beginListeningInternal()
        }
    }

    fun stopSession() {
        runOnMain {
            keepSessionAlive = false
            isPausedForAssistant = false
            mainHandler.removeCallbacks(restartRunnable)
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
            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            } finally {
                speechRecognizer = null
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

        try {
            if (isListeningEngineActive) {
                recognizer.cancel()
                isListeningEngineActive = false
            }
            _state.value = VoiceInputState.Listening(
                rmsDb = 0f,
                partialText = "",
                isContinuous = continuousMode
            )
            isListeningEngineActive = true
            recognizer.startListening(buildRecognitionIntent())
        } catch (e: Exception) {
            // Recreate recognizer if the bound service became stale
            recreateRecognizer()
            if (keepSessionAlive && !isPausedForAssistant) {
                mainHandler.postDelayed(restartRunnable, 200L)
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

    private fun recreateRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        isListeningEngineActive = false
        if (isAvailable()) {
            createAndAttachRecognizer()
        }
    }

    private fun createAndAttachRecognizer(): SpeechRecognizer? {
        if (!isAvailable()) return null
        val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
        recognizer.setRecognitionListener(object : RecognitionListener {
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
                if (keepSessionAlive && !isPausedForAssistant) {
                    val current = _state.value as? VoiceInputState.Listening
                    _state.value = VoiceInputState.Listening(
                        rmsDb = 2f,
                        partialText = current?.partialText.orEmpty(),
                        isContinuous = continuousMode
                    )
                }
            }

            override fun onRmsChanged(rmsdB: Float) {
                val current = _state.value
                if (current is VoiceInputState.Listening) {
                    val sens = voiceSensitivity.coerceIn(0.1f, 1.0f)
                    val floorBoost = 1.2f + (sens * 2.2f)
                    val gainScale = 0.85f + (sens * 0.65f)
                    val adjusted = ((rmsdB + floorBoost) * gainScale).coerceIn(0f, 12f)
                    _state.value = current.copy(rmsDb = adjusted)
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                isListeningEngineActive = false
            }

            override fun onError(error: Int) {
                isListeningEngineActive = false
                if (!keepSessionAlive || isPausedForAssistant) {
                    return
                }

                // Recoverable silence/busy/transient network errors: keep listening in continuous mode until user stops!
                val isSilenceOrTransient = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT

                if (isSilenceOrTransient && continuousMode) {
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        recreateRecognizer()
                    }
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.postDelayed(restartRunnable, 220L)
                    return
                }

                val isRecoverableNetworkOrServer = error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_SERVER
                if (isRecoverableNetworkOrServer && continuousMode) {
                    consecutiveNetworkErrors++
                    val retryDelay = (450L * consecutiveNetworkErrors.coerceAtMost(5))
                    recreateRecognizer()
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
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim().orEmpty()

                if (text.isNotEmpty()) {
                    if (continuousMode && keepSessionAlive) {
                        isPausedForAssistant = true
                        _state.value = VoiceInputState.PausedForReply(isContinuous = true)
                    } else {
                        keepSessionAlive = false
                        _state.value = VoiceInputState.Idle
                    }
                    onResultCallback?.invoke(text)
                } else if (keepSessionAlive && continuousMode && !isPausedForAssistant) {
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.postDelayed(restartRunnable, 180L)
                } else {
                    keepSessionAlive = false
                    _state.value = VoiceInputState.Idle
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                val current = _state.value
                if (current is VoiceInputState.Listening && partial.isNotBlank()) {
                    _state.value = current.copy(partialText = partial)
                    onPartialResultCallback?.invoke(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        speechRecognizer = recognizer
        return recognizer
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
