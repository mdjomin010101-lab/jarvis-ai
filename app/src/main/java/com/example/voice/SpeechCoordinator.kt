package com.example.voice

import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Single central hub for ALL spoken output in JARVIS.
 *
 * Guarantees:
 * 1. One voice at a time: while Gemini Live audio is active/speaking, Bangla TTS stays silent, and vice versa.
 * 2. One queue with a unique replyId per reply: the same sentence or replyId is never spoken twice,
 *    and a new reply always supersedes/flushes any older reply instead of overlapping.
 * 3. Instant stop: when the user starts talking or taps to interrupt, all speech stops immediately
 *    and the queue is cleared.
 */
class SpeechCoordinator(
    private val ttsManager: BanglaTtsManager,
    private val isLiveVoiceActiveProvider: () -> Boolean = { false },
    private val isLiveVoiceSpeakingProvider: () -> Boolean = { false },
    private val isLiveAudioReadyProvider: () -> Boolean = { false },
    private val liveNoticeSender: ((String) -> Boolean)? = null,
    private val liveInterruptHandler: (() -> Unit)? = null,
    private val onBeforeLocalTtsSpeak: (() -> Unit)? = null
) {
    private val lock = Any()
    private var activeReplyId: String? = null
    private val spokenReplyIds = LinkedHashSet<String>()
    private val spokenUtteranceKeys = LinkedHashSet<String>()
    private val spokenSentencesInActiveReply = LinkedHashSet<String>()

    private var externalFirstAudioListener: ((utteranceId: String, startedAtMs: Long) -> Unit)? = null
    private var onFirstQueuedListener: ((replyId: String, queuedAtMs: Long) -> Unit)? = null

    val status: StateFlow<TtsStatus>
        get() = ttsManager.status

    init {
        ttsManager.externalAudioSuppressor = { isLiveVoiceActiveProvider() || isLiveVoiceSpeakingProvider() }
    }

    fun setSpeechRate(rate: Float) {
        ttsManager.setSpeechRate(rate)
    }

    fun setOnQueueIdleListener(listener: () -> Unit) {
        ttsManager.setOnQueueIdleListener(listener)
    }

    fun setOnFirstAudioStartedListener(listener: ((utteranceId: String, startedAtMs: Long) -> Unit)?) {
        externalFirstAudioListener = listener
        ttsManager.setOnFirstAudioStartedListener(listener)
    }

    fun setOnFirstSentenceQueuedListener(listener: ((replyId: String, queuedAtMs: Long) -> Unit)?) {
        onFirstQueuedListener = listener
    }

    fun isSpeakingOrRecent(graceMs: Long = 500L): Boolean {
        return isLiveVoiceSpeakingProvider() || ttsManager.isSpeakingOrRecent(graceMs)
    }

    fun isAnyVoiceSpeaking(): Boolean {
        return isLiveVoiceSpeakingProvider() || ttsManager.status.value is TtsStatus.Speaking
    }

    fun getLastSpokenSummary(): String = ttsManager.getLastSpokenSummary()

    fun getActiveReplyId(): String? = synchronized(lock) { activeReplyId }

    /**
     * Called when Gemini Live voice connects or begins playing audio so local Bangla TTS is immediately silenced.
     */
    fun onLiveVoiceActivated() {
        synchronized(lock) {
            activeReplyId = null
            spokenSentencesInActiveReply.clear()
        }
        ttsManager.stop()
    }

    /**
     * Begins a new streamed reply under [replyId], cancelling/flushing any previous reply cleanly.
     * Returns false if suppressed by active Gemini Live voice.
     */
    fun beginReply(replyId: String): Boolean {
        val cleanId = replyId.trim()
        if (cleanId.isBlank()) return false
        if (isLiveVoiceActiveProvider() || isLiveVoiceSpeakingProvider()) {
            ttsManager.stop()
            return false
        }
        synchronized(lock) {
            activeReplyId = cleanId
            spokenSentencesInActiveReply.clear()
        }
        onBeforeLocalTtsSpeak?.invoke()
        ttsManager.beginStreamedReply()
        return true
    }

    /**
     * Enqueues a single sentence for [replyId].
     * - Drops stale sentences if a newer reply has taken over.
     * - Deduplicates both by [utteranceId] and normalized sentence text within the active reply.
     * - Stays silent if Gemini Live voice is active/speaking.
     */
    fun enqueueSentence(
        replyId: String,
        sentence: String,
        utteranceId: String = "${replyId}_${sentence.hashCode()}"
    ): Boolean {
        val cleanId = replyId.trim()
        val cleanText = sentence.trim()
        if (cleanId.isBlank() || cleanText.isBlank()) return false

        if (isLiveVoiceActiveProvider() || isLiveVoiceSpeakingProvider()) {
            ttsManager.stop()
            return false
        }

        val normalizedSentence = normalizeDedupText(cleanText)
        val isFirstForReply: Boolean
        synchronized(lock) {
            if (activeReplyId != cleanId) {
                return false
            }
            if (utteranceId in spokenUtteranceKeys) {
                return false
            }
            if (normalizedSentence.isNotBlank() && normalizedSentence in spokenSentencesInActiveReply) {
                return false
            }
            isFirstForReply = spokenSentencesInActiveReply.isEmpty()
            rememberBounded(spokenUtteranceKeys, utteranceId)
            if (normalizedSentence.isNotBlank()) {
                spokenSentencesInActiveReply.add(normalizedSentence)
            }
        }

        if (isFirstForReply) {
            onFirstQueuedListener?.invoke(cleanId, VoiceTimingLogger.nowMs())
        }
        ttsManager.speakStreamSentence(cleanText, utteranceId)
        return true
    }

    /**
     * Marks the active streamed reply as complete without disturbing a newer reply.
     */
    fun finishReply(replyId: String) {
        val shouldFinish = synchronized(lock) {
            if (activeReplyId != replyId.trim()) return
            rememberBounded(spokenReplyIds, replyId.trim())
            true
        }
        if (shouldFinish) {
            ttsManager.finishStreamedReply()
        }
    }

    /**
     * Cancels only the specified [replyId] if it is still the active reply.
     */
    fun cancelReply(replyId: String) {
        val shouldStop = synchronized(lock) {
            if (activeReplyId != replyId.trim()) return
            activeReplyId = null
            spokenSentencesInActiveReply.clear()
            true
        }
        if (shouldStop) {
            ttsManager.stop()
        }
    }

    /**
     * Speaks a standalone message or notice under a unique [replyId].
     * - Deduplicates so the exact same [replyId] is never spoken twice.
     * - Stops any previous reply so two replies never overlap.
     * - When [allowViaLive] is true and Gemini Live audio is ready, routes through Live ONLY (Bangla TTS stays silent).
     */
    fun speakOnce(
        replyId: String,
        text: String,
        forceOutLoud: Boolean = false,
        allowViaLive: Boolean = false
    ): Boolean {
        val cleanId = replyId.trim()
        val cleanText = text.trim()
        if (cleanId.isBlank() || cleanText.isBlank()) return false

        val alreadySpoken = synchronized(lock) { cleanId in spokenReplyIds }
        if (alreadySpoken) return false

        // When Gemini Live is active, either route notice through Live or suppress local TTS so only ONE voice speaks
        if (isLiveVoiceActiveProvider() || isLiveVoiceSpeakingProvider()) {
            if (allowViaLive && isLiveAudioReadyProvider() && liveNoticeSender != null) {
                ttsManager.stop()
                val sent = liveNoticeSender.invoke(cleanText)
                if (sent) {
                    synchronized(lock) {
                        activeReplyId = null
                        spokenSentencesInActiveReply.clear()
                        rememberBounded(spokenReplyIds, cleanId)
                    }
                    return true
                }
            }
            if (!forceOutLoud) {
                ttsManager.stop()
                return false
            }
        }

        synchronized(lock) {
            activeReplyId = cleanId
            spokenSentencesInActiveReply.clear()
            rememberBounded(spokenReplyIds, cleanId)
            rememberBounded(spokenUtteranceKeys, cleanId)
        }
        onBeforeLocalTtsSpeak?.invoke()
        onFirstQueuedListener?.invoke(cleanId, VoiceTimingLogger.nowMs())
        ttsManager.speak(
            rawText = cleanText,
            utteranceId = cleanId,
            forceOutLoud = forceOutLoud
        )
        return true
    }

    /**
     * Instant barge-in / interrupt: stops ALL speech (both Bangla TTS and Gemini Live audio) and clears the queue.
     */
    fun stopAll(reason: String = "interrupt") {
        synchronized(lock) {
            activeReplyId = null
            spokenSentencesInActiveReply.clear()
        }
        ttsManager.stop()
        if (isLiveVoiceSpeakingProvider()) {
            liveInterruptHandler?.invoke()
        }
    }

    fun shutdown() {
        stopAll("shutdown")
        ttsManager.shutdown()
    }

    private fun normalizeDedupText(text: String): String {
        return text
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\p{P}\\p{S}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun rememberBounded(target: LinkedHashSet<String>, key: String) {
        if (key in target) return
        target.add(key)
        while (target.size > MAX_DEDUP_ENTRIES) {
            val iter = target.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            } else {
                break
            }
        }
    }

    companion object {
        private const val MAX_DEDUP_ENTRIES = 256
    }
}
