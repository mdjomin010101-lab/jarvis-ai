package com.example.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VoiceInputState {
    data object Idle : VoiceInputState
    data class Listening(val rmsDb: Float = 0f, val partialText: String = "") : VoiceInputState
    data class Error(val message: String) : VoiceInputState
}

class BanglaVoiceInputManager(private val context: Context) {
    private val _state = MutableStateFlow<VoiceInputState>(VoiceInputState.Idle)
    val state: StateFlow<VoiceInputState> = _state.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var onResultCallback: ((String) -> Unit)? = null

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startListening(onFinalResult: (String) -> Unit) {
        if (!isAvailable()) {
            _state.value = VoiceInputState.Error(
                "এই ডিভাইসে স্পিচ রিকগনিশন সার্ভিস পাওয়া যায়নি। আপনি নিচে বাংলায় টাইপ করতে পারেন।"
            )
            return
        }

        stopListening()
        onResultCallback = onFinalResult

        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _state.value = VoiceInputState.Listening(rmsDb = 0f, partialText = "")
            }

            override fun onBeginningOfSpeech() {
                _state.value = VoiceInputState.Listening(rmsDb = 2f, partialText = "")
            }

            override fun onRmsChanged(rmsdB: Float) {
                val current = _state.value
                if (current is VoiceInputState.Listening) {
                    _state.value = current.copy(rmsDb = rmsdB.coerceIn(0f, 12f))
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                val message = when (error) {
                    SpeechRecognizer.ERROR_AUDIO ->
                        "মাইক্রোফোন অডিও রেকর্ডিংয়ে সমস্যা হয়েছে।"
                    SpeechRecognizer.ERROR_CLIENT ->
                        "ভয়েস ইনপুট বাতিল করা হয়েছে।"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "ভয়েস ইনপুটের জন্য মাইক্রোফোন অনুমতি প্রয়োজন।"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        "নেটওয়ার্ক সমস্যার কারণে ভয়েস চেনা যায়নি। বাংলায় টাইপ করে চেষ্টা করুন।"
                    SpeechRecognizer.ERROR_NO_MATCH ->
                        "কথা স্পষ্টভাবে বোঝা যায়নি। আবার বলুন বা নিচে টাইপ করুন।"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                        "স্পিচ সার্ভিস এখন ব্যস্ত। একটু পর আবার চেষ্টা করুন।"
                    SpeechRecognizer.ERROR_SERVER ->
                        "সার্ভার থেকে ভয়েস রিকগনিশন সাড়া পাওয়া যায়নি।"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        "কোনো কথা শোনা যায়নি। মাইক বাটনে ট্যাপ করে আবার বলুন।"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "এই ডিভাইসে বাংলা (bn-BD) অফলাইন/অনলাইন স্পিচ প্যাক পাওয়া যায়নি।"
                    else ->
                        "ভয়েস ইনপুট ব্যর্থ হয়েছে (কোড: $error)।"
                }
                _state.value = VoiceInputState.Error(message)
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim().orEmpty()
                _state.value = VoiceInputState.Idle
                if (text.isNotEmpty()) {
                    onResultCallback?.invoke(text)
                } else {
                    _state.value = VoiceInputState.Error("কোনো বাংলা টেক্সট পাওয়া যায়নি।")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                val current = _state.value
                if (current is VoiceInputState.Listening && partial.isNotBlank()) {
                    _state.value = current.copy(partialText = partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "বাংলায় বলুন...")
        }

        _state.value = VoiceInputState.Listening()
        recognizer.startListening(intent)
    }

    fun stopListening() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
            if (_state.value is VoiceInputState.Listening) {
                _state.value = VoiceInputState.Idle
            }
        }
    }

    fun clearError() {
        if (_state.value is VoiceInputState.Error) {
            _state.value = VoiceInputState.Idle
        }
    }

    fun destroy() {
        stopListening()
    }
}
