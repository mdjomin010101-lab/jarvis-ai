package com.example.agent

import android.content.Context
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class BuiltWebProject(
    val slug: String,
    val title: String,
    val url: String,
    val createdAt: Long,
    val downloadUrl: String = "$url?download=1"
)

sealed interface WebBuildEvent {
    data class CodeChunk(val accumulatedCode: String) : WebBuildEvent
    data class Completed(val project: BuiltWebProject, val fromCache: Boolean) : WebBuildEvent
    data class Error(val message: String) : WebBuildEvent
}

/**
 * Generates fast, single-file HTML/CSS/JavaScript web games and websites using
 * Gemini Flash / Flash-Lite streaming with zero thinking budget and prompt caching,
 * serving them immediately via `LocalWebServer`.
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
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val promptCache = ConcurrentHashMap<String, BuiltWebProject>()

    private val _projects = MutableStateFlow<List<BuiltWebProject>>(emptyList())
    val projects: StateFlow<List<BuiltWebProject>> = _projects.asStateFlow()

    init {
        refreshProjectsList()
    }

    fun getProjectsRootDir(): File = projectsRoot

    fun getWebServer(): LocalWebServer = webServer

    fun refreshProjectsList() {
        val dirs = projectsRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val list = dirs.mapNotNull { dir ->
            val index = File(dir, "index.html")
            if (!index.exists()) return@mapNotNull null
            val metaFile = File(dir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            val title = meta?.optString("title").orEmpty().ifBlank { dir.name }
            val createdAt = meta?.optLong("createdAt", index.lastModified()) ?: index.lastModified()
            val url = webServer.urlFor(dir.name)
            val built = BuiltWebProject(
                slug = dir.name,
                title = title,
                url = url,
                createdAt = createdAt,
                downloadUrl = "$url?download=1"
            )
            val cachedKey = meta?.optString("promptKey").orEmpty().ifBlank {
                meta?.optString("prompt").orEmpty().let(::normalizePromptKey)
            }
            if (cachedKey.isNotBlank()) {
                promptCache.putIfAbsent(cachedKey, built)
            }
            built
        }.sortedByDescending { it.createdAt }
        _projects.value = list
    }

    fun streamBuildWebProject(userPrompt: String): Flow<WebBuildEvent> = flow {
        val cacheKey = normalizePromptKey(userPrompt)
        val cached = findCachedProject(cacheKey)
        if (cached != null) {
            val cachedHtml = runCatching {
                File(File(projectsRoot, cached.slug), "index.html").readText(Charsets.UTF_8)
            }.getOrDefault("")
            if (cachedHtml.isNotBlank()) {
                emit(WebBuildEvent.CodeChunk(cachedHtml))
            }
            emit(WebBuildEvent.Completed(cached, fromCache = true))
            return@flow
        }

        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            emit(WebBuildEvent.Error(err.message ?: "Settings-এ API Key দিন।"))
            return@flow
        }

        val candidateModels = selectFastFlashModels(preferences.settings.value.verifiedModelId)

        val basePayload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", FAST_GAME_SYSTEM_PROMPT)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt.trim())))
                )
            )

        var lastErrorMsg = "ওয়েব গেম/সাইট তৈরি করা যায়নি।"
        for (modelId in candidateModels) {
            val bodyJson = JSONObject(basePayload.toString()).put(
                "generationConfig",
                buildFastGenerationConfig(modelId)
            )

            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:streamGenerateContent?alt=sse")
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                .build()

            try {
                var fatalStop = false
                var builtProject: BuiltWebProject? = null

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val rawBody = response.body?.string().orEmpty()
                        val safeDetail = GeminiDirectAiRepository.sanitizeKeyFromMessage(rawBody.take(180))
                        lastErrorMsg = "ওয়েব গেম/সাইট তৈরি করা যায়নি (HTTP ${response.code}): $safeDetail"
                        if (response.code in listOf(401, 403)) {
                            fatalStop = true
                        }
                        return@use
                    }

                    val source = response.body?.source()
                    if (source == null) {
                        lastErrorMsg = "Gemini থেকে খালি স্ট্রিম পাওয়া গেছে।"
                        return@use
                    }

                    val accumulated = StringBuilder()
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val jsonPayload = line.removePrefix("data:").trim()
                        if (jsonPayload.isEmpty() || jsonPayload == "[DONE]") continue

                        val chunk = extractStreamChunkText(jsonPayload)
                        if (!chunk.isNullOrEmpty()) {
                            accumulated.append(chunk)
                            emit(WebBuildEvent.CodeChunk(accumulated.toString()))
                        }
                    }

                    val rawText = accumulated.toString().trim()
                    if (rawText.isEmpty()) {
                        lastErrorMsg = "Gemini থেকে খালি HTML পাওয়া গেছে।"
                        return@use
                    }

                    val html = extractHtmlDocument(rawText)
                    if (html == null) {
                        lastErrorMsg = "সঠিক HTML ডকুমেন্ট তৈরি হয়নি। আবার চেষ্টা করুন।"
                        return@use
                    }

                    val validationProblem = validateHtmlMatchesRequest(userPrompt, html)
                    if (validationProblem != null) {
                        lastErrorMsg = validationProblem
                        return@use
                    }

                    builtProject = saveAndIndexBuiltGame(
                        userPrompt = userPrompt,
                        cacheKey = cacheKey,
                        html = html
                    )
                }

                if (builtProject != null) {
                    emit(WebBuildEvent.Completed(builtProject!!, fromCache = false))
                    return@flow
                }
                if (fatalStop) {
                    emit(WebBuildEvent.Error(lastErrorMsg))
                    return@flow
                }
            } catch (e: Exception) {
                val isOfflineError = e is java.net.UnknownHostException ||
                    e is java.net.ConnectException ||
                    e is java.net.NoRouteToHostException
                lastErrorMsg = when {
                    isOfflineError ->
                        "ইন্টারনেট সংযোগ নেই। আগে তৈরি করা গেম/অ্যাপগুলো অফলাইনেই লোকাল ক্যাশ থেকে চলবে।"
                    e is java.net.SocketTimeoutException ->
                        "সার্ভার থেকে সময়মতো উত্তর পাওয়া যায়নি। সংযোগ পরীক্ষা করে আবার চেষ্টা করুন।"
                    else ->
                        GeminiDirectAiRepository.sanitizeKeyFromMessage(
                            e.localizedMessage ?: "নেটওয়ার্ক ত্রুটির কারণে ওয়েব প্রজেক্ট তৈরি হয়নি।"
                        )
                }
                if (isOfflineError) {
                    emit(WebBuildEvent.Error(lastErrorMsg))
                    return@flow
                }
            }
        }
        emit(WebBuildEvent.Error(lastErrorMsg))
    }.flowOn(Dispatchers.IO)

    suspend fun buildWebProject(userPrompt: String): Result<BuiltWebProject> {
        var result: Result<BuiltWebProject>? = null
        streamBuildWebProject(userPrompt).collect { event ->
            when (event) {
                is WebBuildEvent.Completed -> result = Result.success(event.project)
                is WebBuildEvent.Error -> result = Result.failure(IOException(event.message))
                is WebBuildEvent.CodeChunk -> Unit
            }
        }
        return result ?: Result.failure(IOException("ওয়েব গেম/সাইট তৈরি করা যায়নি।"))
    }

    /**
     * Single-shot alternate recovery attempt used ONLY by SelfCorrectionEngine when the primary
     * streaming build failed, timed out, or returned invalid/mismatched HTML.
     */
    suspend fun runAlternateBuildAttempt(
        userPrompt: String,
        modelId: String,
        strategyInstruction: String
    ): CorrectionAttemptResult<BuiltWebProject> {
        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            return CorrectionAttemptResult(success = false, errorReason = err.message ?: "API Key missing.")
        }
        val cacheKey = normalizePromptKey(userPrompt)
        val combinedPrompt = buildString {
            append(strategyInstruction.trim()).append("\n\n")
            append("User request: ").append(userPrompt.trim())
        }
        val payload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", FAST_GAME_SYSTEM_PROMPT)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", combinedPrompt)))
                )
            )
            .put("generationConfig", buildFastGenerationConfig(modelId))

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errText = GeminiDirectAiRepository.sanitizeKeyFromMessage(resp.body?.string().orEmpty().take(160))
                    return CorrectionAttemptResult(success = false, errorReason = "HTTP ${resp.code}: $errText")
                }
                val rawBody = resp.body?.string().orEmpty()
                val parts = JSONObject(rawBody)
                    .getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                val rawText = buildString {
                    for (i in 0 until parts.length()) {
                        val p = parts.getJSONObject(i)
                        if (!p.optBoolean("thought", false)) append(p.optString("text", ""))
                    }
                }
                val html = extractHtmlDocument(rawText)
                    ?: return CorrectionAttemptResult(
                        success = false,
                        errorReason = "Output did not contain a valid HTML document.",
                        wrongResult = true
                    )
                val mismatch = validateHtmlMatchesRequest(userPrompt, html)
                if (mismatch != null) {
                    return CorrectionAttemptResult(
                        success = false,
                        errorReason = mismatch,
                        wrongResult = true
                    )
                }
                val saved = saveAndIndexBuiltGame(userPrompt = userPrompt, cacheKey = cacheKey, html = html)
                CorrectionAttemptResult(success = true, value = saved)
            }
        } catch (e: Exception) {
            CorrectionAttemptResult(
                success = false,
                errorReason = GeminiDirectAiRepository.sanitizeKeyFromMessage(e.localizedMessage ?: "Network error")
            )
        }
    }

    private fun saveAndIndexBuiltGame(
        userPrompt: String,
        cacheKey: String,
        html: String
    ): BuiltWebProject {
        val now = System.currentTimeMillis()
        val title = extractHtmlTitle(html) ?: userPrompt.take(40).trim().ifBlank { "Jarvis Web App" }
        val slug = "app_$now"
        val projectDir = File(projectsRoot, slug).apply { mkdirs() }
        File(projectDir, "index.html").writeText(html, Charsets.UTF_8)
        File(projectDir, "meta.json").writeText(
            JSONObject()
                .put("title", title)
                .put("prompt", userPrompt.take(240))
                .put("promptKey", cacheKey)
                .put("createdAt", now)
                .toString(),
            Charsets.UTF_8
        )

        val liveUrl = webServer.urlFor(slug)
        val built = BuiltWebProject(
            slug = slug,
            title = title,
            url = liveUrl,
            createdAt = now,
            downloadUrl = "$liveUrl?download=1"
        )
        promptCache[cacheKey] = built
        _projects.value = listOf(built) + _projects.value.filterNot { it.slug == built.slug }
        memoryNotesManager.appendBuiltProject(title, liveUrl)
        return built
    }

    private fun findCachedProject(cacheKey: String): BuiltWebProject? {
        if (cacheKey.isBlank()) return null
        val mem = promptCache[cacheKey]
        if (mem != null && File(File(projectsRoot, mem.slug), "index.html").exists()) {
            return mem
        }
        val match = _projects.value.firstOrNull { proj ->
            val metaFile = File(File(projectsRoot, proj.slug), "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            val storedKey = meta?.optString("promptKey").orEmpty().ifBlank {
                meta?.optString("prompt").orEmpty().let(::normalizePromptKey)
            }
            storedKey == cacheKey && File(File(projectsRoot, proj.slug), "index.html").exists()
        }
        if (match != null) {
            promptCache[cacheKey] = match
        }
        return match
    }

    private fun extractStreamChunkText(rawJson: String): String? = runCatching {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts") ?: return null
        buildString {
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) {
                    val t = p.optString("text", "")
                    if (t.isNotEmpty()) append(t)
                }
            }
        }.ifEmpty { null }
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

    fun isOwnLocalGameUrl(url: String): Boolean {
        val port = webServer.listeningPort
        return port > 0 && url.startsWith("http://127.0.0.1:$port/")
    }

    fun shutdown() {
        webServer.stop()
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        internal fun buildFastGenerationConfig(modelId: String): JSONObject {
            val genConfig = JSONObject()
                .put("temperature", 0.4)
                .put("maxOutputTokens", 4096)
            val lower = modelId.lowercase(Locale.US)
            when {
                lower.startsWith("gemini-2.5") -> {
                    genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
                lower.startsWith("gemini-3") -> {
                    genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                }
            }
            return genConfig
        }

        val FAST_GAME_SYSTEM_PROMPT = """
            Write the whole game as ONE single HTML file with <style> and <script> inside it.
            Keep the code short, clean, and simple. No extra comments, no extra features, no external libraries or CDNs.
            Only a working, simple, mobile-touch and desktop playable game.
            Output ONLY raw HTML starting with <!DOCTYPE html> and ending with </html>.
        """.trimIndent()

        fun normalizePromptKey(prompt: String): String {
            return prompt.trim()
                .lowercase(Locale.US)
                .replace(Regex("\\s+"), " ")
        }

        fun validateHtmlMatchesRequest(userPrompt: String, html: String): String? {
            val lowerHtml = html.lowercase(Locale.US)
            if (lowerHtml.length < 180 || (!lowerHtml.contains("<script") && !lowerHtml.contains("<canvas") && !lowerHtml.contains("<style"))) {
                return "Generated HTML was too incomplete or missing working script/style logic."
            }
            val lowerPrompt = userPrompt.lowercase(Locale.US)
            val isGameReq = "game" in lowerPrompt || "গেম" in lowerPrompt
            if (isGameReq && !lowerHtml.contains("<script")) {
                return "Game HTML was missing interactive JavaScript."
            }
            val knownTopics = listOf("snake", "tic-tac-toe", "tictactoe", "tetris", "pong", "chess", "calculator", "flappy", "puzzle", "quiz", "clock")
            val requestedTopic = knownTopics.firstOrNull { lowerPrompt.contains(it.replace("-", "")) || lowerPrompt.contains(it) }
            if (requestedTopic != null) {
                val strippedTopic = requestedTopic.replace("-", "")
                val plainHtml = lowerHtml.replace("-", "")
                if (!plainHtml.contains(strippedTopic) && !lowerHtml.contains("<canvas")) {
                    return "Generated HTML did not match the requested '$requestedTopic' app."
                }
            }
            return null
        }

        fun selectFastFlashModels(verifiedModelId: String): List<String> {
            val verifiedFlash = verifiedModelId.trim().takeIf { id ->
                val lower = id.lowercase(Locale.US)
                id.isNotBlank() &&
                    ("flash" in lower || "hydrogen" in lower) &&
                    "pro" !in lower &&
                    "ultra" !in lower &&
                    "argon" !in lower
            }
            val fastDefaults = listOf(
                "gemini-2.5-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-2.5-flash",
                "gemini-2.0-flash",
                "gemini-3.8-flash"
            )
            // Prefer Flash-Lite first; include verified Flash model right after lite if not already lite
            val ordered = if (verifiedFlash != null && "lite" in verifiedFlash.lowercase(Locale.US)) {
                listOf(verifiedFlash) + fastDefaults
            } else {
                fastDefaults + listOfNotNull(verifiedFlash)
            }
            return ordered.distinct()
        }
    }
}
