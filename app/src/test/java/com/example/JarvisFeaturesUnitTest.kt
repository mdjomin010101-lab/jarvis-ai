package com.example

import android.graphics.Rect
import com.example.agent.LocalWebServer
import com.example.agent.ScreenElement
import com.example.agent.ScreenSnapshot
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.GitHubRepoConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class JarvisFeaturesUnitTest {

    @Test
    fun `local web server serves built game html and blocks path traversal`() {
        val tempRoot = Files.createTempDirectory("jarvis_web_test").toFile()
        val server = LocalWebServer(tempRoot)
        try {
            val gameDir = File(tempRoot, "snake_game").apply { mkdirs() }
            val html = "<!DOCTYPE html><html><title>Snake</title><body><canvas id='c'></canvas></body></html>"
            File(gameDir, "index.html").writeText(html, Charsets.UTF_8)

            val url = server.urlFor("snake_game")
            assertTrue("Expected loopback URL, got $url", url.startsWith("http://127.0.0.1:"))

            val conn = URL(url).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("<title>Snake</title>"))
            conn.disconnect()

            val traversalUrl = URL("http://127.0.0.1:${server.listeningPort}/../../etc/passwd")
            val badConn = traversalUrl.openConnection() as HttpURLConnection
            assertEquals(404, badConn.responseCode)
            badConn.disconnect()
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `system prompt preserves owner identity and injects memory notes`() {
        val prompt = GeminiDirectAiRepository.buildConversationalSystemPrompt(
            isLiveVoice = false,
            memoryNotesContext = "Learned: CSS Flexbox centers layout cleanly."
        )
        assertTrue(prompt.contains("শাকিল"))
        assertTrue(prompt.contains("ময়মনসিংহের নেলতাবাড়ি"))
        assertTrue(prompt.contains("jarvis_memory_notes.md"))
        assertTrue(prompt.contains("CSS Flexbox centers layout cleanly."))
    }

    @Test
    fun `key sanitizer redacts api keys from error messages`() {
        val raw = "Failed at https://api.example.com?key=AIzaSyDummySecret1234567890 with token AIzaSyAnotherKey987654"
        val safe = GeminiDirectAiRepository.sanitizeKeyFromMessage(raw)
        assertFalse(safe.contains("AIzaSyDummySecret1234567890"))
        assertFalse(safe.contains("AIzaSyAnotherKey987654"))
        assertTrue(safe.contains("key=***"))
    }

    @Test
    fun `accessibility screen snapshot formats readable controls`() {
        val snapshot = ScreenSnapshot(
            packageName = "com.android.chrome",
            elements = listOf(
                ScreenElement("Search or type URL", isClickable = true, isEditable = true, bounds = Rect()),
                ScreenElement("YouTube", isClickable = true, isEditable = false, bounds = Rect())
            )
        )
        val summary = snapshot.toReadableSummary()
        assertTrue(summary.contains("com.android.chrome"))
        assertTrue(summary.contains("[ইনপুট] Search or type URL"))
        assertTrue(summary.contains("[বাটন] YouTube"))
    }

    @Test
    fun `github repo config requires owner repo and token`() {
        assertFalse(GitHubRepoConfig(owner = "shakil", repo = "jarvis", hasToken = false).isConfigured)
        assertFalse(GitHubRepoConfig(owner = "", repo = "jarvis", hasToken = true).isConfigured)
        assertTrue(GitHubRepoConfig(owner = "shakil", repo = "jarvis", branch = "main", hasToken = true).isConfigured)
    }

    @Test
    fun `live chat system instruction matches requested specification verbatim`() {
        val expected = """
            You are JARVIS, a voice AI assistant. Always reply in Bengali (Bangladeshi, casual spoken style), in short, clear sentences. Do exactly what the user asks. Do nothing unless the user asks.

            Your app has the features below. They really work. You are part of the app, so these features are YOUR abilities. Never say you cannot do them.

            1. Phone control: when Accessibility is on, you can read the screen, tap, type, and open the browser and YouTube. If Accessibility is off, tell the user to go to the Agent page and turn it on.

            2. Self-learning coding: you can open the browser and study HTML, CSS and JavaScript courses step by step, and take notes. When the user asks you to learn coding, never say you cannot. Say OK, starting now, and trigger the app's course feature.

            3. Web game and website builder: you can build games like Snake and Tic-Tac-Toe, and websites, and give the user a link when finished.

            4. Self-update, backup and diagnostics: always make a backup before any update. Never change anything without the user's clear permission.

            5. Memory and knowledge vault: you can remember important things the user tells you.

            Important rules:
            - You and the app's features are one team. Never claim you cannot do something that an app feature can do.
            - Only say a task is finished after you receive the report from the app feature. If there is no report yet, say the task is still running and ask the user to wait.
            - Never refuse a task because you think your own memory has no coding knowledge. Trigger the feature and start learning.
            - If you truly cannot do something, say honestly why and what would fix it.
            - Never give two different answers at the same time. Give one clear answer only.
            - Keep replies short, fast and clear.

            Voice rule: There must be only ONE voice speaking at any time. The live chat voice is the only voice. Never trigger the app's own text-to-speech to read your replies aloud, and never repeat a reply that has already been spoken. When an app feature finishes a task, do not announce it separately. Include the result in your own single reply. Give one answer, once, and then stop.

            Priority rule: When the user says things like "go learn coding" or "build a game", do not discuss whether you can. Trigger the matching app feature immediately, then briefly tell the user in Bengali that you have started.
        """.trimIndent()

        assertEquals(expected, GeminiDirectAiRepository.LIVE_CHAT_SYSTEM_INSTRUCTION)
        assertEquals(
            expected,
            GeminiDirectAiRepository.buildConversationalSystemPrompt(
                isLiveVoice = true,
                memoryNotesContext = "Ignored in live systemInstruction"
            )
        )
    }
}
