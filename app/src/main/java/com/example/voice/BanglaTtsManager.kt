package com.example.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    private val pendingUtterances = AtomicInteger(0)
    private var streamCompleted = true
    private var onQueueIdleCallback: (() -> Unit)? = null
    private var onFirstAudioStartedCallback: ((utteranceId: String, startedAtMs: Long) -> Unit)? = null
    internal var onSpeechEnqueuedForTest: ((utteranceId: String, text: String) -> Unit)? = null
    private val firstAudioReportedForStream = AtomicBoolean(false)
    @Volatile
    private var lastSpokenSummary: String = ""
    @Volatile
    private var lastPlaybackActiveAtMs: Long = 0L
    var externalAudioSuppressor: (() -> Boolean)? = null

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
                    val now = VoiceTimingLogger.nowMs()
                    lastPlaybackActiveAtMs = now
                    _status.value = TtsStatus.Speaking(utteranceId.orEmpty())
                    if (firstAudioReportedForStream.compareAndSet(false, true)) {
                        onFirstAudioStartedCallback?.invoke(utteranceId.orEmpty(), now)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    lastPlaybackActiveAtMs = VoiceTimingLogger.nowMs()
                    val remaining = pendingUtterances.decrementAndGet().coerceAtLeast(0)
                    if (remaining == 0 && streamCompleted) {
                        _status.value = readyState ?: TtsStatus.Ready(
                            isBanglaSupported = true,
                            localeLabel = "bn-BD"
                        )
                        onQueueIdleCallback?.invoke()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    pendingUtterances.set(0)
                    streamCompleted = true
                    _status.value = TtsStatus.Error("ভয়েস আউটপুট চালাতে সমস্যা হয়েছে।")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    pendingUtterances.set(0)
                    streamCompleted = true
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

    fun setOnQueueIdleListener(listener: () -> Unit) {
        onQueueIdleCallback = listener
    }

    fun setOnFirstAudioStartedListener(listener: ((utteranceId: String, startedAtMs: Long) -> Unit)?) {
        onFirstAudioStartedCallback = listener
    }

    fun isSpeakingOrRecent(graceMs: Long = 500L): Boolean {
        if (_status.value is TtsStatus.Speaking || pendingUtterances.get() > 0) return true
        val lastAt = lastPlaybackActiveAtMs
        return lastAt > 0L && (VoiceTimingLogger.nowMs() - lastAt) <= graceMs
    }

    fun getLastSpokenSummary(): String = lastSpokenSummary

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 1.6f)
        tts?.setSpeechRate(speechRate)
    }

    fun beginStreamedReply() {
        tts?.stop()
        pendingUtterances.set(0)
        firstAudioReportedForStream.set(false)
        lastSpokenSummary = ""
        streamCompleted = externalAudioSuppressor?.invoke() == true
    }

    fun speakStreamSentence(sentence: String, messageKey: String) {
        if (externalAudioSuppressor?.invoke() == true) {
            stop()
            return
        }
        val engine = tts ?: return
        val cleanText = cleanForSpeech(sentence)
        if (cleanText.isBlank()) return

        lastSpokenSummary = (lastSpokenSummary + " " + cleanText).trim().takeLast(320)
        lastPlaybackActiveAtMs = VoiceTimingLogger.nowMs()
        engine.setSpeechRate(speechRate)
        val queueMode = if (pendingUtterances.get() == 0) {
            TextToSpeech.QUEUE_FLUSH
        } else {
            TextToSpeech.QUEUE_ADD
        }
        pendingUtterances.incrementAndGet()
        val result = engine.speak(cleanText, queueMode, null, messageKey)
        if (result == TextToSpeech.ERROR) {
            pendingUtterances.decrementAndGet().coerceAtLeast(0)
            _status.value = TtsStatus.Error("বাংলা কণ্ঠে উত্তর পড়া যায়নি।")
        } else {
            onSpeechEnqueuedForTest?.invoke(messageKey, cleanText)
        }
    }

    fun finishStreamedReply() {
        streamCompleted = true
        if (externalAudioSuppressor?.invoke() == true) {
            stop()
            return
        }
        if (pendingUtterances.get() <= 0) {
            pendingUtterances.set(0)
            readyState?.let { _status.value = it }
            onQueueIdleCallback?.invoke()
        }
    }

    fun speak(
        rawText: String,
        utteranceId: String = "jarvis_${System.currentTimeMillis()}",
        forceOutLoud: Boolean = false
    ) {
        if (!forceOutLoud && externalAudioSuppressor?.invoke() == true) {
            stop()
            return
        }
        val engine = tts
        if (engine == null) {
            _status.value = TtsStatus.Error("TTS ইঞ্জিন প্রস্তুত নয়।")
            return
        }
        val cleanText = cleanForSpeech(rawText)
        if (cleanText.isBlank()) {
            onQueueIdleCallback?.invoke()
            return
        }

        engine.setSpeechRate(speechRate)
        firstAudioReportedForStream.set(false)
        lastSpokenSummary = cleanText.takeLast(320)
        lastPlaybackActiveAtMs = VoiceTimingLogger.nowMs()
        pendingUtterances.set(1)
        streamCompleted = true
        val result = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            pendingUtterances.set(0)
            _status.value = TtsStatus.Error("বাংলা কণ্ঠে উত্তর পড়া যায়নি।")
        }
    }

    internal fun simulateUtteranceStartForTest(utteranceId: String = "test_utterance") {
        val now = VoiceTimingLogger.nowMs()
        lastPlaybackActiveAtMs = now
        _status.value = TtsStatus.Speaking(utteranceId)
        if (firstAudioReportedForStream.compareAndSet(false, true)) {
            onFirstAudioStartedCallback?.invoke(utteranceId, now)
        }
    }

    fun stop() {
        pendingUtterances.set(0)
        streamCompleted = true
        firstAudioReportedForStream.set(false)
        lastSpokenSummary = ""
        lastPlaybackActiveAtMs = 0L
        tts?.stop()
        readyState?.let { _status.value = it }
    }

    fun shutdown() {
        onQueueIdleCallback = null
        pendingUtterances.set(0)
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private fun cleanForSpeech(input: String): String {
        return input
            .replace(Regex("```[\\s\\S]*?```"), " কোড উদাহরণ স্ক্রিনে দেখানো হয়েছে। ")
            .replace(Regex("[#*_`~|>]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
