package com.example.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.GitHubCredentialStore
import com.example.data.local.GitHubRepoConfig
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Publishes a finished browser game (small or big) to a separate GitHub games repository
 * using the existing GitHubSelfSyncClient and saved GitHub token, builds a debug APK via
 * GitHub Actions, retries up to 3 times on build errors using CI logs, and installs the APK
 * strictly when the user taps the Install APK button.
 */
class GameApkPublisher(
    private val context: Context,
    private val gitHubClient: GitHubSelfSyncClient,
    private val gitHubStore: GitHubCredentialStore,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun publishAndBuildGameApk(
        projectDir: File,
        slug: String,
        title: String,
        onProgress: (String) -> Unit
    ): GameApkBuildState = withContext(Dispatchers.IO) {
        val primaryConfig = gitHubStore.config.value
        val gamesRepoSetting = preferences.settings.value.gamesGitHubRepo
        val gamesConfig = resolveGamesRepoConfig(gamesRepoSetting, primaryConfig)
            ?: return@withContext GameApkBuildState.Failed(
                "Settings-এ Games GitHub Repository নাম দিন (যেমন: jarvis-games বা username/jarvis-games) এবং GitHub টোকেন সেভ করুন।"
            )

        val token = gitHubStore.getTokenResult().getOrElse {
            return@withContext GameApkBuildState.Failed(
                "GitHub Personal Access Token পাওয়া যায়নি। Agent ট্যাবে GitHub টোকেন সেভ করুন।"
            )
        }

        // Check GitHub's own 2 GB release file limit (we impose no size limit of our own)
        val projectBytes = projectDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (projectBytes >= GITHUB_RELEASE_MAX_BYTES) {
            return@withContext GameApkBuildState.TooLarge(
                sizeBytes = projectBytes,
                reason = "এই গেমটি ২ GB এর বেশি হওয়ায় GitHub Release-এ APK প্রকাশ করা যাবে না। আপনি Play and check ও Download ZIP ব্যবহার করতে পারবেন।"
            )
        }

        onProgress("Games repository (${gamesConfig.repoFullName}) যাচাই করা হচ্ছে...")
        val meta = gitHubClient.inspectRepository(gamesConfig, token).getOrElse { err ->
            return@withContext GameApkBuildState.Failed(
                "Games repo (${gamesConfig.repoFullName}) পাওয়া যায়নি বা অ্যাক্সেস নেই: ${err.message ?: "ত্রুটি"}। প্রথমে GitHub-এ খালি repo তৈরি করুন।"
            )
        }

        val activeConfig = gamesConfig.copy(branch = meta.defaultBranch, hasToken = true)
        val appName = sanitizeAppName(title)
        val packageId = sanitizePackageId(title, slug)
        val releaseTag = "game-${slug.replace(Regex("[^A-Za-z0-9._-]"), "-").lowercase(Locale.US).take(40)}"

        // 1. Upload Android WebViewAssetLoader template + workflow
        onProgress("Android WebView টেমপ্লেট ফাইলগুলো GitHub-এ পাঠানো হচ্ছে...")
        val templateFiles = GameApkTemplate.buildTemplateFiles(
            appName = appName,
            packageId = packageId,
            releaseTag = releaseTag
        ).toMutableMap()

        var lastCommitSha = ""
        for ((path, content) in templateFiles) {
            val res = gitHubClient.upsertFileBytes(
                config = activeConfig,
                token = token,
                path = path,
                contentBytes = content.toByteArray(Charsets.UTF_8),
                commitMessage = "Update game APK template ($appName): $path"
            )
            if (res.isFailure) {
                return@withContext GameApkBuildState.Failed(
                    "টেমপ্লেট ফাইল আপলোড ব্যর্থ ($path): ${res.exceptionOrNull()?.message ?: "ত্রুটি"}"
                )
            }
            lastCommitSha = res.getOrDefault(lastCommitSha)
        }

        // 2. Upload all finished game files into app/src/main/assets/game/
        val gameFiles = projectDir.walkTopDown().filter { it.isFile }.toList()
        val baseCanon = projectDir.canonicalFile
        val basePrefix = baseCanon.path + File.separator
        gameFiles.forEachIndexed { idx, file ->
            val canon = file.canonicalFile
            if (!canon.path.startsWith(basePrefix)) return@forEachIndexed
            val rel = canon.path.removePrefix(basePrefix).replace(File.separatorChar, '/')
            if (rel.equals("meta.json", ignoreCase = true)) return@forEachIndexed
            onProgress("গেম ফাইল আপলোড (${idx + 1}/${gameFiles.size}): $rel")
            val res = gitHubClient.upsertFileBytes(
                config = activeConfig,
                token = token,
                path = "app/src/main/assets/game/$rel",
                contentBytes = canon.readBytes(),
                commitMessage = "Add game asset $rel for $appName"
            )
            if (res.isFailure) {
                return@withContext GameApkBuildState.Failed(
                    "গেম ফাইল আপলোড ব্যর্থ ($rel): ${res.exceptionOrNull()?.message ?: "ত্রুটি"}"
                )
            }
            lastCommitSha = res.getOrDefault(lastCommitSha)
        }

        // 3. Trigger workflow and retry up to 3 times if CI build fails (reading logs to fix!)
        for (attempt in 1..MAX_BUILD_ATTEMPTS) {
            onProgress("GitHub Actions APK বিল্ড চালু করা হচ্ছে (চেষ্টা $attempt/$MAX_BUILD_ATTEMPTS)...")
            val dispatchRes = gitHubClient.triggerWorkflowDispatch(
                config = activeConfig,
                token = token,
                workflowFileName = GameApkTemplate.WORKFLOW_FILE_NAME,
                refBranch = activeConfig.branch
            )
            if (dispatchRes.isFailure) {
                val msg = dispatchRes.exceptionOrNull()?.message.orEmpty()
                if (attempt == MAX_BUILD_ATTEMPTS) {
                    return@withContext GameApkBuildState.Failed("APK workflow চালু করা যায়নি: $msg")
                }
            }

            val verification = gitHubClient.waitForCiBuildVerification(
                config = activeConfig,
                token = token,
                expectedCommitSha = lastCommitSha,
                onProgress = onProgress
            )

            if (verification.verified && verification.buildPassed) {
                onProgress("GitHub Release থেকে APK লিংক যাচাই করা হচ্ছে...")
                val releasesJson = gitHubClient.fetchReleasesJson(activeConfig, token).getOrDefault("")
                val parsedRelease = parseReleaseApkFromJson(releasesJson, preferredTag = releaseTag)
                    ?: parseReleaseApkFromJson(releasesJson, preferredTag = null)
                if (parsedRelease != null) {
                    if (parsedRelease.sizeBytes >= GITHUB_RELEASE_MAX_BYTES) {
                        return@withContext GameApkBuildState.TooLarge(
                            sizeBytes = parsedRelease.sizeBytes,
                            reason = "APK সাইজ ২ GB এর বেশি হওয়ায় GitHub Release-এ রাখা যায়নি। ZIP ও Play and check ব্যবহার করুন।"
                        )
                    }
                    return@withContext GameApkBuildState.Ready(
                        releasePageUrl = parsedRelease.releasePageUrl,
                        directApkUrl = parsedRelease.directApkUrl,
                        apkFileName = parsedRelease.apkFileName,
                        sizeBytes = parsedRelease.sizeBytes,
                        releaseTag = parsedRelease.releaseTag
                    )
                }
                return@withContext GameApkBuildState.Failed(
                    "বিল্ড সফল হয়েছে কিন্তু GitHub Release-এ .apk ফাইল পাওয়া যায়নি।"
                )
            }

            // Detect explicit 2 GB GitHub release rejection
            if (verification.statusText.contains("2GB", ignoreCase = true) ||
                verification.statusText.contains("2147483648")
            ) {
                return@withContext GameApkBuildState.TooLarge(
                    sizeBytes = projectBytes,
                    reason = "GitHub ২ GB এর বেশি APK রিলিজ গ্রহণ করে না। তাই APK প্রকাশ করা যায়নি; Play and check ও Download ZIP ব্যবহার করুন।"
                )
            }

            if (attempt == MAX_BUILD_ATTEMPTS) {
                return@withContext GameApkBuildState.Failed(
                    "APK বিল্ড $MAX_BUILD_ATTEMPTS বার চেষ্টা করেও ব্যর্থ হয়েছে: ${verification.statusText}"
                )
            }

            // Read CI error log snippet from statusText and try AI fix on template files
            onProgress("বিল্ড এরর লগ পড়ে ঠিক করা হচ্ছে (চেষ্টা ${attempt + 1}/$MAX_BUILD_ATTEMPTS)...")
            val fixResult = attemptCiFix(activeConfig, token, templateFiles, verification.statusText)
            if (fixResult != null) {
                val (fixPath, fixContent) = fixResult
                templateFiles[fixPath] = fixContent
                val commitRes = gitHubClient.upsertFileBytes(
                    config = activeConfig,
                    token = token,
                    path = fixPath,
                    contentBytes = fixContent.toByteArray(Charsets.UTF_8),
                    commitMessage = "Auto-fix APK build error in $fixPath (attempt $attempt)"
                )
                if (commitRes.isSuccess) {
                    lastCommitSha = commitRes.getOrDefault(lastCommitSha)
                }
            }
        }

        GameApkBuildState.Failed("APK বিল্ড সম্পন্ন করা যায়নি।")
    }

    /**
     * Downloads the APK from the GitHub Release ONLY when the user taps Install APK,
     * checks install-unknown-apps permission at that moment, and opens the Android installer.
     */
    suspend fun downloadAndLaunchInstaller(
        slug: String,
        apkState: GameApkBuildState.Ready,
        onStatus: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                withContext(Dispatchers.Main) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(permIntent)
                }
                error("অজানা উৎস থেকে APK ইনস্টল করার অনুমতি চালু করে আবার 'Install APK' চাপুন।")
            }

            if (!apkState.directApkUrl.startsWith("https://", ignoreCase = true)) {
                error("অনিরাপদ APK ডাউনলোড লিংক ব্লক করা হয়েছে (HTTPS আবশ্যক)।")
            }

            onStatus("APK ডাউনলোড হচ্ছে...")
            val apkDir = File(context.filesDir, "game_apks").apply { mkdirs() }
            val safeFile = slug.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "game" }
            val apkFile = File(apkDir, "$safeFile.apk")

            val reqHost = runCatching { URI(apkState.directApkUrl).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
            val reqBuilder = Request.Builder()
                .url(apkState.directApkUrl)
                .header("User-Agent", "JarvisAI-Android")
                .get()
            if (reqHost == "github.com" || reqHost == "api.github.com") {
                gitHubStore.getTokenResult().getOrNull()?.let { tok ->
                    reqBuilder.header("Authorization", "Bearer $tok")
                }
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("APK ডাউনলোড ব্যর্থ হয়েছে (HTTP ${resp.code})।")
                }
                if (!resp.request.url.scheme.equals("https", ignoreCase = true)) {
                    error("নিরাপত্তার কারণে non-HTTPS redirect ব্লক করা হয়েছে।")
                }
                val body = resp.body ?: error("খালি APK রেসপন্স পাওয়া গেছে।")
                body.byteStream().use { input ->
                    apkFile.outputStream().buffered().use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
            }

            if (!apkFile.exists() || apkFile.length() == 0L) {
                error("ডাউনলোড হওয়া APK ফাইল খালি বা নষ্ট।")
            }

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            withContext(Dispatchers.Main) {
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
            onStatus("Android ইনস্টলার খোলা হয়েছে।")
        }
    }

    private fun attemptCiFix(
        config: GitHubRepoConfig,
        token: String,
        templateFiles: Map<String, String>,
        ciFailureLog: String
    ): Pair<String, String>? {
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull() ?: return null
        val models = BigGameBuilder.selectStrongModels(preferences.settings.value.verifiedModelId)
        val modelId = models.firstOrNull() ?: "gemini-2.5-flash"

        val candidates = listOf(
            "app/build.gradle.kts",
            "build.gradle.kts",
            "settings.gradle.kts",
            GameApkTemplate.WORKFLOW_PATH,
            "app/src/main/java/com/jarvisgames/player/MainActivity.kt",
            "app/src/main/AndroidManifest.xml"
        )
        val filesContext = candidates.joinToString("\n\n") { path ->
            "=== FILE: $path ===\n${templateFiles[path].orEmpty()}"
        }
        val prompt = buildString {
            appendLine("The GitHub Actions Android game APK build failed with this log:")
            appendLine(ciFailureLog)
            appendLine()
            appendLine("Fix ONE file from below so the build succeeds. Return ONLY JSON: {\"path\":\"...\",\"content\":\"...\"}.")
            appendLine()
            appendLine(filesContext)
        }
        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("maxOutputTokens", 8192)
                    .put("responseMimeType", "application/json")
            )

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                val text = JSONObject(raw)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    .orEmpty()
                val json = JSONObject(text)
                val path = json.optString("path", "").trim()
                val content = json.optString("content", "")
                if (path in candidates && content.isNotBlank()) path to content else null
            }
        }.getOrNull()
    }

    companion object {
        const val GITHUB_RELEASE_MAX_BYTES = 2L * 1024L * 1024L * 1024L // 2 GB
        private const val MAX_BUILD_ATTEMPTS = 3
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun resolveGamesRepoConfig(
            gamesRepoSetting: String,
            primaryConfig: GitHubRepoConfig
        ): GitHubRepoConfig? {
            val trimmed = gamesRepoSetting.trim()
            if (trimmed.isBlank()) return null
            val ownerRepo = GitHubCredentialStore.parseOwnerAndRepo(trimmed)
                ?: if (!trimmed.contains('/') && !trimmed.any { it.isWhitespace() } && primaryConfig.owner.isNotBlank()) {
                    primaryConfig.owner to trimmed
                } else {
                    return null
                }
            return GitHubRepoConfig(
                owner = ownerRepo.first,
                repo = ownerRepo.second,
                branch = "main",
                hasToken = primaryConfig.hasToken
            )
        }

        fun sanitizeAppName(title: String): String {
            val cleaned = title
                .replace(Regex("[\\p{Cntrl}]"), "")
                .trim()
                .take(30)
            return cleaned.ifBlank { "Jarvis Game" }
        }

        fun sanitizePackageId(title: String, slug: String): String {
            val raw = title.ifBlank { slug }.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]"), "")
                .take(24)
            val fallback = slug.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]"), "")
                .take(20)
                .ifBlank { "game" }
            val segment = raw.ifBlank { fallback }
            val safeSegment = if (segment.first().isDigit()) "g$segment" else segment
            return "com.jarvisgames.$safeSegment"
        }

        /**
         * Pure parser for GitHub `/releases` JSON payloads. Picks the first published (non-draft)
         * release containing an HTTPS `.apk` asset, preferring [preferredTag] when specified.
         */
        fun parseReleaseApkFromJson(
            releasesJson: String,
            preferredTag: String? = null
        ): GameReleaseApkInfo? {
            if (releasesJson.isBlank()) return null
            val arr = runCatching { JSONArray(releasesJson) }.getOrNull() ?: return null
            var fallback: GameReleaseApkInfo? = null
            for (i in 0 until arr.length()) {
                val rel = arr.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val tag = rel.optString("tag_name", "").trim()
                val relHtml = rel.optString("html_url", "").trim()
                val relTitle = rel.optString("name", tag).ifBlank { tag }
                val assets = rel.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name", "").trim()
                    val url = asset.optString("browser_download_url", "").trim()
                    val size = asset.optLong("size", 0L)
                    if (name.endsWith(".apk", ignoreCase = true) &&
                        url.startsWith("https://", ignoreCase = true)
                    ) {
                        val info = GameReleaseApkInfo(
                            releasePageUrl = relHtml,
                            directApkUrl = url,
                            releaseTag = tag,
                            releaseTitle = relTitle,
                            apkFileName = name,
                            sizeBytes = size
                        )
                        if (preferredTag.isNullOrBlank() || tag.equals(preferredTag, ignoreCase = true)) {
                            return info
                        }
                        if (fallback == null) fallback = info
                    }
                }
            }
            return fallback
        }
    }
}
