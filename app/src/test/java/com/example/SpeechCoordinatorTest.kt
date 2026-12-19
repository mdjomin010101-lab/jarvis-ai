package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.voice.BanglaTtsManager
import com.example.voice.SpeechCoordinator
import com.example.voice.VoiceTurnTimingMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeechCoordinatorTest {

    @Test
    fun `gemini live is default voice mode and warm friend style rules are present in all voice prompts`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPreferences(context)
        assertTrue("Gemini Live should be default voice mode", prefs.settings.value.liveVoiceMode)

        val livePrompt = GeminiDirectAiRepository.LIVE_CHAT_SYSTEM_INSTRUCTION
        val fastPrompt = GeminiDirectAiRepository.buildFastVoiceSystemPrompt()
        val chatPrompt = GeminiDirectAiRepository.buildConversationalSystemPrompt(isLiveVoice = false)

        val requiredPhrases = listOf(
            "5 to 10 words",
            "Answer first",
            "React first",
            "আমি এটা নেব",
            "Never a menu of options"
        )
        for (phrase in requiredPhrases) {
            assertTrue("Missing '$phrase' in LIVE_CHAT_SYSTEM_INSTRUCTION", livePrompt.contains(phrase))
            assertTrue("Missing '$phrase' in buildFastVoiceSystemPrompt", fastPrompt.contains(phrase))
            assertTrue("Missing '$phrase' in buildConversationalSystemPrompt", chatPrompt.contains(phrase))
        }
    }

    @Test
    fun `deduplicates sentences and reply ids and supersedes older replies`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tts = BanglaTtsManager(context)
        val coordinator = SpeechCoordinator(ttsManager = tts)

        assertTrue(coordinator.beginReply("reply_1"))
        assertTrue(coordinator.enqueueSentence("reply_1", "হুম, বোঝা যাচ্ছে।", "r1_s1"))
        // Exact duplicate utterance key or duplicate sentence text in same reply must be skipped
        assertFalse(coordinator.enqueueSentence("reply_1", "হুম, বোঝা যাচ্ছে।", "r1_s1"))
        assertFalse(coordinator.enqueueSentence("reply_1", "হুম বোঝা যাচ্ছে", "r1_s2"))

        // Starting reply_2 supersedes reply_1; stale sentences for reply_1 are dropped
        assertTrue(coordinator.beginReply("reply_2"))
        assertEquals("reply_2", coordinator.getActiveReplyId())
        assertFalse(coordinator.enqueueSentence("reply_1", "পুরানো বাক্য।", "r1_s3"))
        assertTrue(coordinator.enqueueSentence("reply_2", "আমি এটা নেব।", "r2_s1"))

        coordinator.finishReply("reply_2")
        // Same reply id can never be spoken twice via speakOnce
        assertFalse(coordinator.speakOnce("reply_2", "আবার বলা যাবে না।"))
        coordinator.shutdown()
    }

    @Test
    fun `one voice at a time suppresses local tts while live voice is active and stopAll interrupts both`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tts = BanglaTtsManager(context)
        var liveActive = true
        var liveSpeaking = true
        var liveInterruptCalls = 0
        val liveNotices = mutableListOf<String>()

        val coordinator = SpeechCoordinator(
            ttsManager = tts,
            isLiveVoiceActiveProvider = { liveActive },
            isLiveVoiceSpeakingProvider = { liveSpeaking },
            isLiveAudioReadyProvider = { liveActive },
            liveNoticeSender = {
                liveNotices.add(it)
                true
            },
            liveInterruptHandler = {
                liveInterruptCalls++
                liveSpeaking = false
            }
        )

        // While Live is active, local streamed TTS stays completely silent
        assertFalse(coordinator.beginReply("local_1"))
        assertFalse(coordinator.enqueueSentence("local_1", "হ্যালো।", "local_1_s1"))

        // System notice with allowViaLive routes to Live ONLY and deduplicates by replyId
        assertTrue(coordinator.speakOnce("notice_1", "সাইটটি নিরাপদ।", forceOutLoud = true, allowViaLive = true))
        assertEquals(listOf("সাইটটি নিরাপদ।"), liveNotices)
        assertFalse(coordinator.speakOnce("notice_1", "সাইটটি নিরাপদ।", forceOutLoud = true, allowViaLive = true))
        assertEquals(1, liveNotices.size)

        // Instant stop interrupts Live voice and clears active reply queue
        coordinator.stopAll("user_barge_in")
        assertEquals(1, liveInterruptCalls)
        assertNull(coordinator.getActiveReplyId())

        // Once Live stops, local TTS can speak again
        liveActive = false
        liveSpeaking = false
        assertTrue(coordinator.beginReply("local_2"))
        assertEquals("local_2", coordinator.getActiveReplyId())
        coordinator.shutdown()
    }

    @Test
    fun `voice turn timing metrics log new queue and warm stages`() {
        val metrics = VoiceTurnTimingMetrics(
            requestId = 7L,
            mode = "fast_streaming",
            utterancePreview = "কেমন আছো?",
            endOfSpeechMs = 100L,
            transcriptReadyMs = 140L,
            requestDispatchedMs = 145L,
            modelFirstTokenMs = 300L,
            firstSentenceReadyMs = 340L,
            firstAudioQueuedMs = 345L,
            firstAudioMs = 390L,
            connectionWarm = true,
            modelUsed = "gemini-2.5-flash-lite"
        )
        assertEquals(40L, metrics.endOfSpeechToTranscriptMs)
        assertEquals(5L, metrics.transcriptToRequestMs)
        assertEquals(155L, metrics.requestToFirstTokenMs)
        assertEquals(40L, metrics.firstTokenToFirstSentenceMs)
        assertEquals(5L, metrics.firstSentenceToQueueMs)
        assertEquals(45L, metrics.queueToFirstAudioMs)
        assertEquals(290L, metrics.endOfSpeechToFirstAudioMs)
        val summary = metrics.toLogSummary()
        assertTrue(summary.contains("warm=true"))
        assertTrue(summary.contains("sentence_to_queue=5ms"))
        assertTrue(summary.contains("queue_to_audio=45ms"))
    }
}
