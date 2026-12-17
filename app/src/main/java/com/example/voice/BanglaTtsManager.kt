package com.example.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

sealed interface TtsStatus {
    data object Initializing : TtsStatus
    data class Ready(
        val isBanglaSupported: Boolean,
        val localeLabel: String,
        val warningMessage: String? = null
    ) : TtsStatus
    data class Speaking(val utteranceId: String) : TtsStatus
    data class Error(val message: String) : TtsStatus
}

class BanglaTtsManager(context: Context) {
    private val _status = MutableStateFlow<TtsStatus>(TtsStatus.Initializing)
    val status: StateFlow<TtsStatus> = _status.asStateFlow()

    private var tts: TextToSpeech? = null
    private var readyState: TtsStatus.Ready? = null
    private var speechRate: Float = 1.0f

    init {
        tts = TextToSpeech(context.applicationContext) { initStatus ->
            if (initStatus == TextToSpeech.SUCCESS) {
                configureBanglaLocale()
            } else {
                _status.value = TtsStatus.Error(
                    "টেক্সট-টু-স্পিচ ইঞ্জিন চালু করা যায়নি।"
                )
            }
        }.apply {
            setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    _status.value = TtsStatus.Speaking(utteranceId.orEmpty())
                }

                override fun onDone(utteranceId: String?) {
                    _status.value = readyState ?: TtsStatus.Ready(
                        isBanglaSupported = true,
                        localeLabel = "bn-BD"
                    )
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    _status.value = TtsStatus.Error("ভয়েস আউটপুট চালাতে সমস্যা হয়েছে।")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    _status.value = TtsStatus.Error(
                        "ভয়েস আউটপুট ব্যর্থ হয়েছে (কোড: $errorCode)।"
                    )
                }
            })
        }
    }

    private fun configureBanglaLocale() {
        val engine = tts ?: return
        val candidates = listOf(
            Locale("bn", "BD") to "বাংলা (bn-BD)",
            Locale("bn", "IN") to "বাংলা (bn-IN)",
            Locale.forLanguageTag("bn") to "বাংলা (bn)"
        )

        var selectedLabel = "Default"
        var supported = false
        for ((locale, label) in candidates) {
            val availability = engine.isLanguageAvailable(locale)
            if (availability >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
                selectedLabel = label
                supported = true
                break
            }
        }

        val ready = if (supported) {
            TtsStatus.Ready(isBanglaSupported = true, localeLabel = selectedLabel)
        } else {
            TtsStatus.Ready(
                isBanglaSupported = false,
                localeLabel = "Bangla Missing",
                warningMessage = "ডিভাইসে বাংলা TTS ভয়েস ডেটা পাওয়া যায়নি। সেটিংস থেকে বাংলা ভয়েস ইনস্টল করা যাবে।"
            )
        }
        readyState = ready
        _status.value = ready
        engine.setSpeechRate(speechRate)
    }

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 1.6f)
        tts?.setSpeechRate(speechRate)
    }

    fun speak(rawText: String, utteranceId: String = "jarvis_${System.currentTimeMillis()}") {
        val engine = tts
        if (engine == null) {
            _status.value = TtsStatus.Error("TTS ইঞ্জিন প্রস্তুত নয়।")
            return
        }
        val cleanText = cleanForSpeech(rawText)
        if (cleanText.isBlank()) return

        engine.setSpeechRate(speechRate)
        val result = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            _status.value = TtsStatus.Error("বাংলা কণ্ঠে উত্তর পড়া যায়নি।")
        }
    }

    fun stop() {
        tts?.stop()
        readyState?.let { _status.value = it }
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun cleanForSpeech(input: String): String {
        return input
            .replace(Regex("```[\\s\\S]*?```"), " কোড উদাহরণ স্ক্রিনে দেখানো হয়েছে। ")
            .replace(Regex("\\[.*?]"), " ")
            .replace(Regex("[#*_`~|>]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
