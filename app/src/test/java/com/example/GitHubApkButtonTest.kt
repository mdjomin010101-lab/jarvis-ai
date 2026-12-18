package com.example

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.example.agent.GitHubApkResolution
import com.example.agent.GitHubSelfSyncClient
import com.example.data.local.GitHubRepoConfig
import com.example.ui.MediaActionMode
import com.example.ui.screens.AssistantScreen
import com.example.ui.theme.JarvisAiTheme
import com.example.voice.LiveVoiceState
import com.example.voice.TtsStatus
import com.example.voice.VoiceInputState
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GitHubApkButtonTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `assistant home screen does not show in-app github apk button`() {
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

        composeRule.onNodeWithTag("github_apk_button").assertDoesNotExist()
        composeRule.onNodeWithTag("clear_chat_button").assertExists()
    }

    @Test
    fun `github apk resolver verifies downloadable release apk and falls back to actions artifact`(): Unit = runBlocking {
        var mode = "release"
        var headCalls = 0
        lateinit var baseUrl: String

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            fun reply(code: Int, body: String, extraHeaders: Map<String, String> = emptyMap()) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                extraHeaders.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, if (method == "HEAD") -1 else bytes.size.toLong())
                if (method != "HEAD") {
                    ex.responseBody.use { it.write(bytes) }
                } else {
                    ex.responseBody.close()
                }
            }

            when {
                path.endsWith("/releases") && mode == "release" -> {
                    reply(
                        200,
                        """
                        [
                          {
                            "tag_name": "latest",
                            "name": "Jarvis AI Latest APK",
                            "html_url": "https://github.com/shakil/jarvis/releases/tag/latest",
                            "draft": false,
                            "assets": [
                              {
                                "name": "jarvis-ai-latest.apk",
                                "size": 12456789,
                                "browser_download_url": "$baseUrl/download/jarvis-ai-latest.apk"
                              }
                            ]
                          }
                        ]
                        """.trimIndent()
                    )
                }
                path.endsWith("/releases") -> {
                    reply(200, "[]")
                }
                path == "/download/jarvis-ai-latest.apk" && method == "HEAD" -> {
                    headCalls++
                    ex.responseHeaders.add("Content-Length", "12456789")
                    ex.sendResponseHeaders(200, -1)
                    ex.responseBody.close()
                }
                path.endsWith("/actions/runs") && mode == "actions" -> {
                    reply(
                        200,
                        """{"workflow_runs":[{"id":777,"conclusion":"success","html_url":"https://github.com/shakil/jarvis/actions/runs/777"}]}"""
                    )
                }
                path.endsWith("/actions/runs/777/artifacts") && mode == "actions" -> {
                    reply(
                        200,
                        """{"artifacts":[{"name":"jarvis-ai-apk","size_in_bytes":9876543,"expired":false}]}"""
                    )
                }
                path.endsWith("/actions/runs") -> {
                    reply(200, """{"workflow_runs":[]}""")
                }
                else -> reply(404, """{"message":"not found"}""")
            }
        }
        server.start()

        try {
            val client = GitHubSelfSyncClient(apiBaseUrl = baseUrl)
            val cfg = GitHubRepoConfig(owner = "shakil", repo = "jarvis", branch = "main", hasToken = false)

            // 1. Release with verified .apk asset
            val relRes = client.resolveLatestApkReleaseOrBuild(cfg)
            assertTrue("Expected ReleaseReady, got $relRes", relRes is GitHubApkResolution.ReleaseReady)
            val ready = relRes as GitHubApkResolution.ReleaseReady
            assertEquals("https://github.com/shakil/jarvis/releases/tag/latest", ready.releasePageUrl)
            assertEquals("jarvis-ai-latest.apk", ready.apkFileName)
            assertTrue("Expected real HTTP HEAD verification to pass", ready.downloadVerified && headCalls >= 1)

            // 2. Fallback to Actions artifact when no release exists yet
            mode = "actions"
            val actRes = client.resolveLatestApkReleaseOrBuild(cfg)
            assertTrue("Expected ActionsArtifactOnly, got $actRes", actRes is GitHubApkResolution.ActionsArtifactOnly)
            assertEquals(
                "https://github.com/shakil/jarvis/actions/runs/777",
                (actRes as GitHubApkResolution.ActionsArtifactOnly).actionsRunUrl
            )

            // 3. Honest Unavailable when neither release nor artifact exists
            mode = "none"
            val emptyRes = client.resolveLatestApkReleaseOrBuild(cfg)
            assertTrue("Expected Unavailable, got $emptyRes", emptyRes is GitHubApkResolution.Unavailable)
        } finally {
            server.stop(0)
        }
    }
}
