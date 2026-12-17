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
}
