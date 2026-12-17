package com.example.agent

import android.content.Context
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class BuiltWebProject(
    val slug: String,
    val title: String,
    val url: String,
    val createdAt: Long
)

/**
 * Generates runnable HTML/CSS/JavaScript web games and websites using learned
 * coding notes from `jarvis_memory_notes.md` and serves them via `LocalWebServer`.
 */
class WebProjectBuilder(
    context: Context,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences,
    private val memoryNotesManager: MemoryNotesManager
) {
    private val projectsRoot = File(context.applicationContext.filesDir, "web_projects").apply { mkdirs() }
    private val webServer = LocalWebServer(projectsRoot)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _projects = MutableStateFlow<List<BuiltWebProject>>(emptyList())
    val projects: StateFlow<List<BuiltWebProject>> = _projects.asStateFlow()

    init {
        refreshProjectsList()
    }

    fun getProjectsRootDir(): File = projectsRoot

    fun refreshProjectsList() {
        val dirs = projectsRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val list = dirs.mapNotNull { dir ->
            val index = File(dir, "index.html")
            if (!index.exists()) return@mapNotNull null
            val metaFile = File(dir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            val title = meta?.optString("title").orEmpty().ifBlank { dir.name }
            val createdAt = meta?.optLong("createdAt", index.lastModified()) ?: index.lastModified()
            BuiltWebProject(
                slug = dir.name,
                title = title,
                url = webServer.urlFor(dir.name),
                createdAt = createdAt
            )
        }.sortedByDescending { it.createdAt }
        _projects.value = list
    }

    suspend fun buildWebProject(userPrompt: String): Result<BuiltWebProject> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            return@withContext Result.failure(err)
        }

        // Requirement 4: Read persistent memory notes file before every task!
        val memoryContext = memoryNotesManager.readNotesBeforeTask(maxChars = 4000)

        val verified = preferences.settings.value.verifiedModelId
        val candidateModels = (listOf(verified) + listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-3.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-4-hydrogen"
        )).filter { it.isNotBlank() }.distinct()

        val instruction = """
            You are JARVIS AI building a complete, polished, mobile-friendly single-file HTML5 web game or website for your owner Shakil.
            Output ONLY valid HTML starting with <!DOCTYPE html> and ending with </html>.
            Embed all CSS inside <style> and all JavaScript inside <script>.
            Make sure:
            1. It works cleanly on mobile phone touchscreens AND desktop browsers without any external libraries or CDNs.
            2. It has a crisp, attractive UI, smooth animations, touch buttons/gestures, score/status display if it is a game, and reset/restart controls.
            3. Use the owner's instructions and learned HTML/CSS/JavaScript notes below when designing and coding.

            [JARVIS MEMORY NOTES FROM jarvis_memory_notes.md]
            $memoryContext
            [END MEMORY NOTES]
        """.trimIndent()

        val payload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.6)
                    .put("maxOutputTokens", 8192)
            )

        var lastErrorMsg = "ওয়েব গেম/সাইট তৈরি করা যায়নি।"
        for (modelId in candidateModels) {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val safeDetail = GeminiDirectAiRepository.sanitizeKeyFromMessage(rawBody.take(180))
                        lastErrorMsg = "ওয়েব গেম/সাইট তৈরি করা যায়নি (HTTP ${response.code}): $safeDetail"
                        if (response.code in listOf(400, 401, 403)) {
                            return@withContext Result.failure(IOException(lastErrorMsg))
                        }
                        return@use
                    }

                    val text = extractText(rawBody)
                    if (text == null) {
                        lastErrorMsg = "Gemini থেকে খালি HTML পাওয়া গেছে।"
                        return@use
                    }

                    val html = extractHtmlDocument(text)
                    if (html == null) {
                        lastErrorMsg = "সঠিক HTML ডকুমেন্ট তৈরি হয়নি। আবার চেষ্টা করুন।"
                        return@use
                    }

                    if (modelId != preferences.settings.value.verifiedModelId) {
                        preferences.setVerifiedModelId(modelId)
                    }

                    val now = System.currentTimeMillis()
                    val title = extractHtmlTitle(html) ?: userPrompt.take(40).trim().ifBlank { "Jarvis Web App" }
                    val slug = "app_${now}"
                    val projectDir = File(projectsRoot, slug).apply { mkdirs() }
                    File(projectDir, "index.html").writeText(html, Charsets.UTF_8)
                    File(projectDir, "meta.json").writeText(
                        JSONObject()
                            .put("title", title)
                            .put("prompt", userPrompt.take(240))
                            .put("createdAt", now)
                            .toString(),
                        Charsets.UTF_8
                    )

                    val liveUrl = webServer.urlFor(slug)
                    val built = BuiltWebProject(
                        slug = slug,
                        title = title,
                        url = liveUrl,
                        createdAt = now
                    )
                    memoryNotesManager.appendBuiltProject(title, liveUrl)
                    refreshProjectsList()
                    return@withContext Result.success(built)
                }
            } catch (e: Exception) {
                lastErrorMsg = GeminiDirectAiRepository.sanitizeKeyFromMessage(
                    e.localizedMessage ?: "নেটওয়ার্ক ত্রুটির কারণে ওয়েব প্রজেক্ট তৈরি হয়নি।"
                )
            }
        }
        Result.failure(IOException(lastErrorMsg))
    }

    private fun extractText(rawJson: String): String? = runCatching {
        val parts = JSONObject(rawJson)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
        buildString {
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) {
                    append(p.optString("text", ""))
                }
            }
        }.ifBlank { null }
    }.getOrNull()

    private fun extractHtmlDocument(raw: String): String? {
        val fenceRegex = Regex("```(?:html)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val candidate = fenceRegex.find(raw)?.groupValues?.getOrNull(1)?.trim() ?: raw.trim()
        val docIdx = candidate.indexOf("<!DOCTYPE html", ignoreCase = true)
            .takeIf { it >= 0 } ?: candidate.indexOf("<html", ignoreCase = true)
        if (docIdx < 0) return null
        val endIdx = candidate.lastIndexOf("</html>", ignoreCase = true)
        return if (endIdx > docIdx) {
            candidate.substring(docIdx, endIdx + "</html>".length)
        } else {
            candidate.substring(docIdx)
        }
    }

    private fun extractHtmlTitle(html: String): String? {
        val match = Regex("<title>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE).find(html)
        return match?.groupValues?.getOrNull(1)?.trim()?.take(60)?.ifBlank { null }
    }

    fun shutdown() {
        webServer.stop()
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
