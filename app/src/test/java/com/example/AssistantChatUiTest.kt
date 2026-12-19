package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.example.data.local.ChatMessageEntity
import com.example.ui.MediaActionMode
import com.example.ui.screens.AssistantScreen
import com.example.ui.theme.JarvisAiTheme
import com.example.voice.LiveVoiceState
import com.example.voice.TtsStatus
import com.example.voice.VoiceInputState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AssistantChatUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `empty and whitespace input keep send disabled while valid input sends trimmed text`() {
        val sentMessages = mutableListOf<String>()
        composeRule.setContent {
            JarvisAiTheme(darkTheme = true) {
                AssistantScreen(
                    messages = emptyList(),
                    voiceState = VoiceInputState.Idle,
                    liveVoiceState = LiveVoiceState.Idle,
                    liveUserTranscript = "",
                    liveAssistantTranscript = "",
                    ttsStatus = TtsStatus.Ready(isBanglaSupported = true, localeLabel = "bn-BD"),
                    isGenerating = false,
                    generationStatusText = "",
                    streamingReplyText = "",
                    assistantError = null,
                    hasApiKey = true,
                    backgroundVoiceActive = false,
                    pendingAttachment = null,
                    mediaActionMode = MediaActionMode.AUTO,
                    onOpenSettings = {},
                    onStartOrInterruptVoice = {},
                    onStopVoice = {},
                    onClearVoiceError = {},
                    onAttachUri = {},
                    onClearAttachment = {},
                    onSelectMediaMode = {},
                    onSendMessage = { text, _ -> sentMessages.add(text) },
                    onSaveMedia = {},
                    onShareMedia = {},
                    onOpenMedia = {},
                    onSpeakMessage = {},
                    onStopSpeaking = {},
                    onClearError = {},
                    onClearHistory = {},
                    onOpenLink = {},
                    onShowMessage = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_prompt_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("bangla_prompt_input").performTextInput("   ")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_prompt_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("bangla_prompt_input").performTextInput("Hello Jarvis  ")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_prompt_button").assertIsEnabled()
        composeRule.onNodeWithTag("send_prompt_button").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("Hello Jarvis"), sentMessages)
        composeRule.onNodeWithTag("send_prompt_button").assertIsNotEnabled()
    }

    @Test
    fun `chat renders distinct user and assistant bubbles with timestamps loading streaming and error states`() {
        val sampleMessages = listOf(
            ChatMessageEntity(
                id = 1L,
                role = "user",
                text = "What is Kotlin Flow?",
                timestamp = 1_700_000_000_000L
            ),
            ChatMessageEntity(
                id = 2L,
                role = "assistant",
                text = "Flow is a cold asynchronous stream.",
                timestamp = 1_700_000_060_000L
            )
        )
        composeRule.setContent {
            JarvisAiTheme(darkTheme = true) {
                AssistantScreen(
                    messages = sampleMessages,
                    voiceState = VoiceInputState.Idle,
                    liveVoiceState = LiveVoiceState.Idle,
                    liveUserTranscript = "",
                    liveAssistantTranscript = "",
                    ttsStatus = TtsStatus.Ready(isBanglaSupported = true, localeLabel = "bn-BD"),
                    isGenerating = true,
                    generationStatusText = "Thinking...",
                    streamingReplyText = "Partial streamed reply...",
                    assistantError = "Network temporarily unavailable",
                    hasApiKey = true,
                    backgroundVoiceActive = false,
                    pendingAttachment = null,
                    mediaActionMode = MediaActionMode.AUTO,
                    onOpenSettings = {},
                    onStartOrInterruptVoice = {},
                    onStopVoice = {},
                    onClearVoiceError = {},
                    onAttachUri = {},
                    onClearAttachment = {},
                    onSelectMediaMode = {},
                    onSendMessage = { _, _ -> },
                    onSaveMedia = {},
                    onShareMedia = {},
                    onOpenMedia = {},
                    onSpeakMessage = {},
                    onStopSpeaking = {},
                    onClearError = {},
                    onClearHistory = {},
                    onOpenLink = {},
                    onShowMessage = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_message_list").assertIsDisplayed()
        composeRule.onNodeWithTag("streaming_reply_bubble").assertIsDisplayed()
        composeRule.onNodeWithTag("send_prompt_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("chat_message_list")
            .performScrollToNode(hasTestTag("chat_bubble_assistant_2"))
        composeRule.onNodeWithTag("chat_bubble_assistant_2").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_timestamp_2", useUnmergedTree = true).assertExists()

        composeRule.onNodeWithTag("chat_message_list")
            .performScrollToNode(hasTestTag("chat_bubble_user_1"))
        composeRule.onNodeWithTag("chat_bubble_user_1").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_timestamp_1", useUnmergedTree = true).assertExists()
    }
}
