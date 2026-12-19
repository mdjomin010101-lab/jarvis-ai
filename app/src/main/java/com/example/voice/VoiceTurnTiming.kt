package com.example.voice

import android.util.Log

/**
 * Per-utterance stage timestamps (monotonic elapsed milliseconds) and derived latencies
 * for diagnosing end-of-speech -> transcript -> model first token -> first spoken audio delays.
 */
data class VoiceTurnTimingMetrics(
    val requestId: Long,
    val mode: String,
    val utterancePreview: String,
    val endOfSpeechMs: Long,
    val transcriptReadyMs: Long = 0L,
    val requestDispatchedMs: Long = 0L,
    val modelFirstTokenMs: Long = 0L,
    val firstSentenceReadyMs: Long = 0L,
    val firstAudioQueuedMs: Long = 0L,
    val firstAudioMs: Long = 0L,
    val connectionWarm: Boolean = false,
    val modelUsed: String = "",
    val cancelled: Boolean = false
) {
    val endOfSpeechToTranscriptMs: Long
        get() = if (transcriptReadyMs > 0L && endOfSpeechMs > 0L) (transcriptReadyMs - endOfSpeechMs).coerceAtLeast(0L) else -1L

    val transcriptToRequestMs: Long
        get() = if (requestDispatchedMs > 0L && transcriptReadyMs > 0L) (requestDispatchedMs - transcriptReadyMs).coerceAtLeast(0L) else -1L

    val requestToFirstTokenMs: Long
        get() = if (modelFirstTokenMs > 0L && requestDispatchedMs > 0L) (modelFirstTokenMs - requestDispatchedMs).coerceAtLeast(0L) else -1L

    val firstTokenToFirstSentenceMs: Long
        get() = if (firstSentenceReadyMs > 0L && modelFirstTokenMs > 0L) (firstSentenceReadyMs - modelFirstTokenMs).coerceAtLeast(0L) else -1L

    val firstSentenceToQueueMs: Long
        get() = if (firstAudioQueuedMs > 0L && firstSentenceReadyMs > 0L) (firstAudioQueuedMs - firstSentenceReadyMs).coerceAtLeast(0L) else -1L

    val queueToFirstAudioMs: Long
        get() = if (firstAudioMs > 0L && firstAudioQueuedMs > 0L) (firstAudioMs - firstAudioQueuedMs).coerceAtLeast(0L) else -1L

    val firstTokenToFirstAudioMs: Long
        get() = if (firstAudioMs > 0L && modelFirstTokenMs > 0L) (firstAudioMs - modelFirstTokenMs).coerceAtLeast(0L) else -1L

    val endOfSpeechToFirstAudioMs: Long
        get() = if (firstAudioMs > 0L && endOfSpeechMs > 0L) (firstAudioMs - endOfSpeechMs).coerceAtLeast(0L) else -1L

    fun toLogSummary(): String {
        return "reqId=$requestId mode=$mode warm=$connectionWarm model=${modelUsed.ifBlank { "default" }} " +
            "utterance=\"${utterancePreview.take(36)}\" | " +
            "eos_to_transcript=${endOfSpeechToTranscriptMs}ms " +
            "transcript_to_req=${transcriptToRequestMs}ms " +
            "req_to_first_token=${requestToFirstTokenMs}ms " +
            "token_to_sentence=${firstTokenToFirstSentenceMs}ms " +
            "sentence_to_queue=${firstSentenceToQueueMs}ms " +
            "queue_to_audio=${queueToFirstAudioMs}ms " +
            "first_token_to_audio=${firstTokenToFirstAudioMs}ms " +
            "TOTAL_EOS_TO_FIRST_AUDIO=${endOfSpeechToFirstAudioMs}ms"
    }
}

object VoiceTimingLogger {
    private const val TAG = "JarvisVoiceTiming"

    fun nowMs(): Long = (System.nanoTime() / 1_000_000L).coerceAtLeast(1L)

    fun logStage(
        requestId: Long,
        stage: String,
        deltaFromEndOfSpeechMs: Long = -1L,
        detail: String = ""
    ) {
        val deltaPart = if (deltaFromEndOfSpeechMs >= 0L) " +${deltaFromEndOfSpeechMs}ms_from_eos" else ""
        val extra = if (detail.isNotBlank()) " ($detail)" else ""
        Log.i(TAG, "[reqId=$requestId] stage=$stage$deltaPart$extra")
    }

    fun logSummary(metrics: VoiceTurnTimingMetrics) {
        Log.i(TAG, "SUMMARY ${metrics.toLogSummary()}")
    }
}
