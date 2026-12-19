package com.example.agent

import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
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
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Multi-file, step-by-step game builder for large/heavy/detailed browser games.
 * Reuses the same API key, projects root folder, and LocalWebServer as WebProjectBuilder,
 * while using its own OkHttpClient with a long read timeout (>= 120s) and stronger models.
 */
class BigGameBuilder(
    private val webProjectBuilder: WebProjectBuilder,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences,
    private val memoryNotesManager: MemoryNotesManager
) {
    private val projectsRoot: File get() = webProjectBuilder.getProjectsRootDir()
    private val webServer: LocalWebServer get() = webProjectBuilder.getWebServer()

    // Dedicated HTTP client with read timeout >= 120s so large files never cut off mid-stream.
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun buildOrResume(
        userPrompt: String,
        resumeSlug: String? = null
    ): Flow<BigGameBuildEvent> = flow {
        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            emit(BigGameBuildEvent.Error(err.message ?: "Settings-এ Gemini API Key দিন।"))
            return@flow
        }

        val models = selectStrongModels(preferences.settings.value.verifiedModelId)
        val promptKey = WebProjectBuilder.normalizePromptKey(userPrompt)

        // Check for existing unfinished project to resume automatically
        val existingSlug = resumeSlug?.takeIf { File(projectsRoot, it).isDirectory }
            ?: findResumableSlug(promptKey)

        val projectDir: File
        val slug: String
        val plan: GameBuildPlan
        val effectivePrompt: String
        val completedFiles = linkedMapOf<String, String>()
        val createdAt: Long
        var resumed = false

        if (existingSlug != null) {
            val existingDir = File(projectsRoot, existingSlug)
            val metaFile = File(existingDir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            val savedPlanJson = meta?.optJSONObject("plan")
            if (meta != null && savedPlanJson != null) {
                slug = existingSlug
                projectDir = existingDir
                plan = parseBuildPlanJson(savedPlanJson.toString(), meta.optString("prompt", userPrompt))
                effectivePrompt = meta.optString("prompt", userPrompt).ifBlank { userPrompt }
                createdAt = meta.optLong("createdAt", System.currentTimeMillis())
                val doneObj = meta.optJSONObject("completedFiles")
                if (doneObj != null) {
                    val keys = doneObj.keys()
                    while (keys.hasNext()) {
                        val rel = keys.next()
                        val safe = resolveSafeChildFile(projectDir, rel)
                        if (safe != null && safe.exists() && safe.length() > 0L) {
                            completedFiles[rel] = doneObj.optString(rel, "written (${safe.length()} bytes)")
                        }
                    }
                }
                resumed = completedFiles.isNotEmpty()
                emit(BigGameBuildEvent.PlanReady(slug, plan, resumed = resumed))
            } else {
                emit(BigGameBuildEvent.Planning("গেমের বিল্ড প্ল্যান তৈরি করা হচ্ছে..."))
                val planned = requestBuildPlan(apiKey, models, userPrompt)
                    .getOrElse { err ->
                        emit(BigGameBuildEvent.Error(err.message ?: "গেমের বিল্ড প্ল্যান তৈরি করা যায়নি।"))
                        return@flow
                    }
                plan = planned
                effectivePrompt = userPrompt
                createdAt = System.currentTimeMillis()
                slug = createUniqueSlug(plan.slugHint, createdAt)
                projectDir = File(projectsRoot, slug).apply { mkdirs() }
                saveProgressMeta(projectDir, plan, effectivePrompt, promptKey, createdAt, completedFiles, "in_progress", null, emptyList())
                emit(BigGameBuildEvent.PlanReady(slug, plan, resumed = false))
            }
        } else {
            emit(BigGameBuildEvent.Planning("গেমের বিস্তারিত বিল্ড প্ল্যান তৈরি করা হচ্ছে..."))
            val planned = requestBuildPlan(apiKey, models, userPrompt)
                .getOrElse { err ->
                    emit(BigGameBuildEvent.Error(err.message ?: "গেমের বিল্ড প্ল্যান তৈরি করা যায়নি।"))
                    return@flow
                }
            plan = planned
            effectivePrompt = userPrompt
            createdAt = System.currentTimeMillis()
            slug = createUniqueSlug(plan.slugHint, createdAt)
            projectDir = File(projectsRoot, slug).apply { mkdirs() }
            saveProgressMeta(projectDir, plan, effectivePrompt, promptKey, createdAt, completedFiles, "in_progress", null, emptyList())
            emit(BigGameBuildEvent.PlanReady(slug, plan, resumed = false))
        }

        // Download free, openly licensed HTTPS assets first so files know what succeeded
        val assetResults = mutableListOf<AssetDownloadRecord>()
        if (plan.assets.isNotEmpty()) {
            plan.assets.forEachIndexed { idx, asset ->
                val targetFile = resolveSafeChildFile(projectDir, asset.path)
                if (targetFile != null && targetFile.exists() && targetFile.length() > 0L) {
                    assetResults.add(AssetDownloadRecord(asset, downloaded = true, detail = "already present"))
                } else {
                    emit(
                        BigGameBuildEvent.AssetProgress(
                            index = idx + 1,
                            total = plan.assets.size,
                            assetPath = asset.path,
                            message = "Asset ${idx + 1} of ${plan.assets.size}: downloading ${asset.path}"
                        )
                    )
                    val dlResult = downloadAssetSafely(projectDir, asset)
                    assetResults.add(dlResult)
                }
            }
            writeCreditsFile(projectDir, plan, assetResults)
        }

        // Build each file one step per Gemini call, saving immediately after completion
        val totalSteps = plan.files.size
        val stepWarnings = mutableListOf<String>()
        for ((index, planFile) in plan.files.withIndex()) {
            val stepNum = index + 1
            val safeFile = resolveSafeChildFile(projectDir, planFile.path)
            if (safeFile == null) {
                stepWarnings.add("Skipped unsafe file path: ${planFile.path}")
                continue
            }
            if (completedFiles.containsKey(planFile.path) && safeFile.exists() && safeFile.length() > 0L) {
                continue
            }

            emit(
                BigGameBuildEvent.StepProgress(
                    stepIndex = stepNum,
                    totalSteps = totalSteps,
                    filePath = planFile.path,
                    message = "Step $stepNum of $totalSteps, writing ${planFile.path}"
                )
            )

            var generatedCode: String? = null
            var lastError = ""
            // Initial attempt + up to 2 retries = 3 total attempts
            for (attempt in 0..MAX_STEP_RETRIES) {
                if (attempt > 0) {
                    emit(
                        BigGameBuildEvent.StepRetrying(
                            stepIndex = stepNum,
                            totalSteps = totalSteps,
                            filePath = planFile.path,
                            attempt = attempt,
                            error = lastError
                        )
                    )
                    delay(1200L * attempt)
                }

                val modelId = models[attempt % models.size]
                val res = requestSingleFileCode(
                    apiKey = apiKey,
                    modelId = modelId,
                    userPrompt = effectivePrompt,
                    plan = plan,
                    completedFiles = completedFiles,
                    assetRecords = assetResults,
                    targetFile = planFile,
                    previousError = if (attempt > 0) lastError else ""
                )
                if (res.isSuccess) {
                    generatedCode = res.getOrNull()
                    break
                } else {
                    lastError = res.exceptionOrNull()?.message ?: "Unknown generation error"
                }
            }

            if (generatedCode.isNullOrBlank()) {
                saveProgressMeta(
                    projectDir = projectDir,
                    plan = plan,
                    prompt = effectivePrompt,
                    promptKey = promptKey,
                    createdAt = createdAt,
                    completedFiles = completedFiles,
                    status = "failed",
                    failedStep = planFile.path,
                    caveats = stepWarnings + "Failed at Step $stepNum of $totalSteps (${planFile.path}): $lastError"
                )
                emit(
                    BigGameBuildEvent.Error(
                        message = "Step $stepNum of $totalSteps (${planFile.path}) failed after $MAX_STEP_RETRIES retries: $lastError. Progress is saved so you can resume.",
                        canResumeSlug = slug
                    )
                )
                return@flow
            }

            safeFile.parentFile?.mkdirs()
            safeFile.writeText(generatedCode, Charsets.UTF_8)
            val summary = summarizeWrittenFile(planFile.path, generatedCode)
            completedFiles[planFile.path] = summary
            saveProgressMeta(
                projectDir = projectDir,
                plan = plan,
                prompt = effectivePrompt,
                promptKey = promptKey,
                createdAt = createdAt,
                completedFiles = completedFiles,
                status = "in_progress",
                failedStep = null,
                caveats = stepWarnings
            )
        }

        // Final check: verify all planned files exist and index.html links every CSS/JS/MJS file
        emit(BigGameBuildEvent.Finalizing("ফাইনাল চেক করা হচ্ছে: সব ফাইল ও index.html লিংক যাচাই করছি..."))
        val finalCheckWarnings = verifyAndFixIndexLinks(projectDir, plan)
        val missingAssets = assetResults.filter { !it.downloaded }
            .map { "${it.asset.path} (${it.detail})" }
        val allCaveats = buildList {
            addAll(plan.notes)
            addAll(stepWarnings)
            addAll(finalCheckWarnings)
            if (missingAssets.isNotEmpty()) {
                add("Some external assets could not be downloaded (procedural fallback expected): ${missingAssets.joinToString(", ")}")
            }
        }

        val allFiles = projectDir.walkTopDown().filter { it.isFile }.toList()
        val totalSizeBytes = allFiles.sumOf { it.length() }
        val fileCount = allFiles.size
        val perfNotes = buildPhonePerformanceHints(plan, totalSizeBytes)
        val combinedNotes = (allCaveats + perfNotes).distinct()

        val summaryNote = buildFinalReportText(
            title = plan.title,
            fileCount = fileCount,
            totalSizeBytes = totalSizeBytes,
            caveats = combinedNotes
        )

        saveProgressMeta(
            projectDir = projectDir,
            plan = plan,
            prompt = effectivePrompt,
            promptKey = promptKey,
            createdAt = createdAt,
            completedFiles = completedFiles,
            status = "completed",
            failedStep = null,
            caveats = combinedNotes,
            totalSizeBytes = totalSizeBytes,
            fileCount = fileCount,
            summaryNote = summaryNote
        )

        webProjectBuilder.refreshProjectsList()
        val url = webServer.urlFor(slug)
        val builtProject = BuiltWebProject(
            slug = slug,
            title = plan.title,
            url = url,
            createdAt = createdAt,
            downloadUrl = "$url?zip=1"
        )
        val extras = GameProjectExtras(
            slug = slug,
            isBigGame = true,
            zipDownloadUrl = "$url?zip=1",
            fileCount = fileCount,
            totalSizeBytes = totalSizeBytes,
            summaryNote = summaryNote,
            buildStatus = "completed",
            completedSteps = totalSteps,
            totalSteps = totalSteps
        )
        memoryNotesManager.appendBuiltProject(plan.title, url)
        emit(BigGameBuildEvent.Completed(builtProject, extras, summaryNote))
    }.flowOn(Dispatchers.IO)

    fun readProjectExtrasMap(): Map<String, GameProjectExtras> {
        val dirs = projectsRoot.listFiles()?.filter { it.isDirectory } ?: return emptyMap()
        val map = linkedMapOf<String, GameProjectExtras>()
        for (dir in dirs) {
            val metaFile = File(dir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            val isBig = meta?.optBoolean("isBigGame", false) == true
            val url = webServer.urlFor(dir.name)
            val totalSize = meta?.optLong("totalSizeBytes", 0L)?.takeIf { it > 0L }
                ?: dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val fileCount = meta?.optInt("fileCount", 0)?.takeIf { it > 0 }
                ?: dir.walkTopDown().filter { it.isFile }.count()
            val planFilesLen = meta?.optJSONObject("plan")?.optJSONArray("files")?.length() ?: 0
            val doneLen = meta?.optJSONObject("completedFiles")?.length() ?: 0
            val apkState = readApkStateFromMeta(meta)
            map[dir.name] = GameProjectExtras(
                slug = dir.name,
                isBigGame = isBig,
                zipDownloadUrl = "$url?zip=1",
                fileCount = fileCount,
                totalSizeBytes = totalSize,
                summaryNote = meta?.optString("summaryNote", "").orEmpty(),
                buildStatus = meta?.optString("status", "completed").orEmpty().ifBlank { "completed" },
                completedSteps = doneLen,
                totalSteps = planFilesLen,
                apkState = apkState
            )
        }
        return map
    }

    fun listResumableProjects(): List<Pair<String, String>> {
        val dirs = projectsRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
            if (!meta.optBoolean("isBigGame", false)) return@mapNotNull null
            val status = meta.optString("status", "")
            if (status != "in_progress" && status != "failed") return@mapNotNull null
            val title = meta.optString("title", dir.name).ifBlank { dir.name }
            dir.name to title
        }
    }

    fun saveApkStateToMeta(slug: String, apkState: GameApkBuildState) {
        val metaFile = File(File(projectsRoot, slug), "meta.json")
        val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
        when (apkState) {
            is GameApkBuildState.Ready -> {
                meta.put("apkStatus", "ready")
                meta.put("apkReleasePageUrl", apkState.releasePageUrl)
                meta.put("apkDirectUrl", apkState.directApkUrl)
                meta.put("apkFileName", apkState.apkFileName)
                meta.put("apkSizeBytes", apkState.sizeBytes)
                meta.put("apkReleaseTag", apkState.releaseTag)
                meta.remove("apkError")
            }
            is GameApkBuildState.TooLarge -> {
                meta.put("apkStatus", "too_large")
                meta.put("apkSizeBytes", apkState.sizeBytes)
                meta.put("apkError", apkState.reason)
            }
            is GameApkBuildState.Failed -> {
                meta.put("apkStatus", "failed")
                meta.put("apkError", apkState.errorMessage)
            }
            is GameApkBuildState.Building -> {
                meta.put("apkStatus", "building")
            }
            GameApkBuildState.Idle -> Unit
        }
        metaFile.writeText(meta.toString(2), Charsets.UTF_8)
    }

    private fun readApkStateFromMeta(meta: JSONObject?): GameApkBuildState {
        if (meta == null) return GameApkBuildState.Idle
        return when (meta.optString("apkStatus", "")) {
            "ready" -> {
                val direct = meta.optString("apkDirectUrl", "")
                if (direct.isBlank()) GameApkBuildState.Idle else GameApkBuildState.Ready(
                    releasePageUrl = meta.optString("apkReleasePageUrl", ""),
                    directApkUrl = direct,
                    apkFileName = meta.optString("apkFileName", "game.apk"),
                    sizeBytes = meta.optLong("apkSizeBytes", 0L),
                    releaseTag = meta.optString("apkReleaseTag", "")
                )
            }
            "too_large" -> GameApkBuildState.TooLarge(
                sizeBytes = meta.optLong("apkSizeBytes", 0L),
                reason = meta.optString("apkError", "APK exceeded GitHub's 2 GB release limit.")
            )
            "failed" -> GameApkBuildState.Failed(
                errorMessage = meta.optString("apkError", "APK build failed.")
            )
            else -> GameApkBuildState.Idle
        }
    }

    private fun findResumableSlug(promptKey: String): String? {
        if (promptKey.isBlank()) return null
        val dirs = projectsRoot.listFiles()?.filter { it.isDirectory } ?: return null
        for (dir in dirs.sortedByDescending { it.lastModified() }) {
            val metaFile = File(dir, "meta.json")
            val meta = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            val isBig = meta.optBoolean("isBigGame", false)
            val status = meta.optString("status", "")
            val storedKey = meta.optString("promptKey", "")
            if (isBig && storedKey == promptKey && (status == "in_progress" || status == "failed")) {
                return dir.name
            }
        }
        return null
    }

    private fun requestBuildPlan(
        apiKey: String,
        models: List<String>,
        userPrompt: String
    ): Result<GameBuildPlan> {
        var lastError = "Failed to generate build plan."
        for (modelId in models) {
            val payload = JSONObject()
                .put(
                    "system_instruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", PLAN_SYSTEM_PROMPT)))
                )
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", userPrompt.trim())))
                    )
                )
                .put("generationConfig", buildBigGenerationConfig(modelId, responseJson = true))

            val res = callGeminiGenerate(apiKey, modelId, payload)
            if (res.isSuccess) {
                val rawText = res.getOrThrow()
                val parsed = runCatching { parseBuildPlanJson(rawText, userPrompt) }
                if (parsed.isSuccess) return parsed
                lastError = parsed.exceptionOrNull()?.message ?: "Could not parse plan JSON."
            } else {
                lastError = res.exceptionOrNull()?.message ?: lastError
            }
        }
        return Result.failure(IOException(lastError))
    }

    private fun requestSingleFileCode(
        apiKey: String,
        modelId: String,
        userPrompt: String,
        plan: GameBuildPlan,
        completedFiles: Map<String, String>,
        assetRecords: List<AssetDownloadRecord>,
        targetFile: GamePlanFile,
        previousError: String
    ): Result<String> {
        val completedSummary = if (completedFiles.isEmpty()) {
            "None yet."
        } else {
            completedFiles.entries.joinToString("\n") { (path, summary) -> "- $path: $summary" }
        }
        val assetSummary = if (assetRecords.isEmpty()) {
            "No external downloaded assets."
        } else {
            assetRecords.joinToString("\n") { rec ->
                val status = if (rec.downloaded) "DOWNLOADED" else "UNAVAILABLE (build procedural fallback)"
                "- ${rec.asset.path} [${rec.asset.type}] -> $status"
            }
        }
        val planOverview = plan.files.joinToString("\n") { f ->
            "- ${f.path}: ${f.purpose}" + if (f.exports.isNotBlank()) " (exports: ${f.exports})" else ""
        }
        val cdnText = if (plan.cdnLibraries.isEmpty()) "None" else plan.cdnLibraries.joinToString("\n")

        val userText = buildString {
            appendLine("GAME REQUEST / USER PLAN:")
            appendLine(userPrompt.trim())
            appendLine()
            appendLine("GAME TITLE: ${plan.title}")
            appendLine("DESCRIPTION: ${plan.description}")
            appendLine()
            appendLine("FULL FILE PLAN (build order):")
            appendLine(planOverview)
            appendLine()
            appendLine("CDN LIBRARIES:")
            appendLine(cdnText)
            appendLine()
            appendLine("ASSETS STATUS:")
            appendLine(assetSummary)
            appendLine()
            appendLine("FILES ALREADY COMPLETED:")
            appendLine(completedSummary)
            appendLine()
            appendLine("WRITE THIS EXACT FILE NOW: ${targetFile.path}")
            appendLine("PURPOSE: ${targetFile.purpose}")
            if (targetFile.exports.isNotBlank()) {
                appendLine("EXPECTED EXPORTS/INTERFACE: ${targetFile.exports}")
            }
            if (targetFile.dependencies.isNotEmpty()) {
                appendLine("DEPENDENCIES: ${targetFile.dependencies.joinToString(", ")}")
            }
            if (previousError.isNotBlank()) {
                appendLine()
                appendLine("PREVIOUS ATTEMPT ERROR TO FIX: $previousError")
            }
            appendLine()
            appendLine("Output ONLY the complete raw file content for `${targetFile.path}`. No explanations or markdown fences. Make it complete, rich, mobile-touch friendly, and ready to run in a browser.")
        }

        val payload = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", FILE_WRITER_SYSTEM_PROMPT)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userText)))
                )
            )
            .put("generationConfig", buildBigGenerationConfig(modelId, responseJson = false))

        return callGeminiGenerate(apiKey, modelId, payload).mapCatching { raw ->
            val cleaned = stripCodeFences(raw, targetFile.path)
            if (cleaned.isBlank()) {
                throw IOException("Gemini returned empty content for ${targetFile.path}")
            }
            if (targetFile.path.endsWith(".html", ignoreCase = true) && !cleaned.contains("<html", ignoreCase = true)) {
                throw IOException("Generated HTML for ${targetFile.path} is incomplete.")
            }
            cleaned
        }
    }

    private fun callGeminiGenerate(
        apiKey: String,
        modelId: String,
        payload: JSONObject
    ): Result<String> {
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val safeDetail = GeminiDirectAiRepository.sanitizeKeyFromMessage(rawBody.take(220))
                    return Result.failure(IOException("HTTP ${resp.code} ($modelId): $safeDetail"))
                }
                val parts = JSONObject(rawBody)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: return Result.failure(IOException("Empty response from $modelId."))
                val text = buildString {
                    for (i in 0 until parts.length()) {
                        val p = parts.optJSONObject(i) ?: continue
                        if (!p.optBoolean("thought", false)) {
                            append(p.optString("text", ""))
                        }
                    }
                }.trim()
                if (text.isBlank()) {
                    Result.failure(IOException("Model $modelId returned blank text."))
                } else {
                    Result.success(text)
                }
            }
        } catch (e: Exception) {
            Result.failure(
                IOException(
                    GeminiDirectAiRepository.sanitizeKeyFromMessage(
                        e.localizedMessage ?: "Network error contacting Gemini."
                    )
                )
            )
        }
    }

    private fun downloadAssetSafely(
        projectDir: File,
        asset: GamePlanAsset
    ): AssetDownloadRecord {
        if (!isSafeHttpsDownloadUrl(asset.url)) {
            return AssetDownloadRecord(asset, downloaded = false, detail = "blocked non-HTTPS or unsafe URL")
        }
        val target = resolveSafeChildFile(projectDir, asset.path)
            ?: return AssetDownloadRecord(asset, downloaded = false, detail = "blocked unsafe target path")

        return try {
            val req = Request.Builder()
                .url(asset.url)
                .header("User-Agent", "JarvisGameBuilder/1.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return AssetDownloadRecord(asset, downloaded = false, detail = "HTTP ${resp.code}")
                }
                val finalUrl = resp.request.url.toString()
                if (!isSafeHttpsDownloadUrl(finalUrl)) {
                    return AssetDownloadRecord(asset, downloaded = false, detail = "redirected to non-HTTPS or unsafe host")
                }
                val body = resp.body ?: return AssetDownloadRecord(asset, downloaded = false, detail = "empty body")
                target.parentFile?.mkdirs()
                body.byteStream().use { input ->
                    target.outputStream().buffered().use { output ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                }
                if (target.length() == 0L) {
                    runCatching { target.delete() }
                    AssetDownloadRecord(asset, downloaded = false, detail = "zero-byte file")
                } else {
                    AssetDownloadRecord(asset, downloaded = true, detail = "${target.length()} bytes")
                }
            }
        } catch (e: Exception) {
            runCatching { if (target.exists() && target.length() == 0L) target.delete() }
            AssetDownloadRecord(
                asset,
                downloaded = false,
                detail = GeminiDirectAiRepository.sanitizeKeyFromMessage(e.localizedMessage ?: "download failed")
            )
        }
    }

    private fun writeCreditsFile(
        projectDir: File,
        plan: GameBuildPlan,
        assetRecords: List<AssetDownloadRecord>
    ) {
        val text = buildString {
            appendLine("# Credits & Licenses — ${plan.title}")
            appendLine()
            if (plan.cdnLibraries.isNotEmpty()) {
                appendLine("## External Libraries (CDN)")
                plan.cdnLibraries.forEach { lib ->
                    appendLine("- $lib")
                }
                appendLine()
            }
            appendLine("## Assets")
            assetRecords.forEach { rec ->
                val status = if (rec.downloaded) "Downloaded (${rec.detail})" else "Not downloaded (${rec.detail})"
                appendLine("- **${rec.asset.path}** (${rec.asset.type})")
                appendLine("  - Source: ${rec.asset.url.ifBlank { rec.asset.source }}")
                appendLine("  - License: ${rec.asset.license.ifBlank { "Open/Check source" }}")
                appendLine("  - Status: $status")
            }
        }
        resolveSafeChildFile(projectDir, "CREDITS.md")?.writeText(text, Charsets.UTF_8)
    }

    private fun saveProgressMeta(
        projectDir: File,
        plan: GameBuildPlan,
        prompt: String,
        promptKey: String,
        createdAt: Long,
        completedFiles: Map<String, String>,
        status: String,
        failedStep: String?,
        caveats: List<String>,
        totalSizeBytes: Long = 0L,
        fileCount: Int = 0,
        summaryNote: String = ""
    ) {
        val metaFile = File(projectDir, "meta.json")
        val existing = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
        val doneObj = JSONObject()
        completedFiles.forEach { (k, v) -> doneObj.put(k, v) }

        existing.put("title", plan.title)
        existing.put("prompt", prompt)
        existing.put("promptKey", promptKey)
        existing.put("createdAt", createdAt)
        existing.put("updatedAt", System.currentTimeMillis())
        existing.put("isBigGame", true)
        existing.put("status", status)
        existing.put("plan", serializePlan(plan))
        existing.put("completedFiles", doneObj)
        existing.put("creditsFile", if (File(projectDir, "CREDITS.md").exists()) "CREDITS.md" else "")
        existing.put("caveats", JSONArray(caveats))
        if (failedStep != null) {
            existing.put("failedStep", failedStep)
        } else {
            existing.remove("failedStep")
        }
        if (totalSizeBytes > 0L) existing.put("totalSizeBytes", totalSizeBytes)
        if (fileCount > 0) existing.put("fileCount", fileCount)
        if (summaryNote.isNotBlank()) existing.put("summaryNote", summaryNote)

        metaFile.writeText(existing.toString(2), Charsets.UTF_8)
    }

    private fun createUniqueSlug(hint: String, nowMs: Long): String {
        val cleanHint = hint.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(28)
            .ifBlank { "big_game" }
        var candidate = "${cleanHint}_${nowMs}"
        while (File(projectsRoot, candidate).exists()) {
            candidate = "${cleanHint}_${nowMs}_${(10..99).random()}"
        }
        return candidate
    }

    private data class AssetDownloadRecord(
        val asset: GamePlanAsset,
        val downloaded: Boolean,
        val detail: String
    )

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        const val MAX_STEP_RETRIES = 2
        const val BIG_MAX_OUTPUT_TOKENS = 16384

        private val BIG_GAME_KEYWORDS = listOf(
            "big game", "large game", "heavy game", "detailed game", "full game",
            "multi-file", "multi file", "multifile", "3d game", "three.js", "threejs",
            "open world", "open-world", "rpg", "campaign", "story mode", "inventory",
            "boss fight", "multiple levels", "sound effects", "textures", "game plan",
            "architecture", "levels.js", "enemies.js", "audio.js",
            "বড় গেম", "বড় গেম", "ভারী গেম", "বিস্তারিত গেম", "সম্পূর্ণ গেম",
            "থ্রিডি", "৩ডি", "একাধিক ফাইল", "মাল্টি-ফাইল", "অনেক লেভেল", "গেম প্ল্যান"
        )

        private val PLAN_SYSTEM_PROMPT = """
            You are a senior game architect building a multi-file browser game playable on Android phones and desktop browsers.
            Return ONLY valid JSON (no markdown, no explanation) matching this schema:
            {
              "title": "Short game title",
              "slugHint": "ascii_snake_case_name",
              "description": "Short summary of gameplay and architecture",
              "cdnLibraries": ["https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.min.js"],
              "assets": [
                {
                  "path": "assets/sound_jump.ogg",
                  "url": "https://...",
                  "license": "CC0",
                  "source": "Kenney / OpenGameArt / Freesound / PolyHaven",
                  "type": "audio|texture|model",
                  "fallbackDescription": "Procedural Web Audio fallback"
                }
              ],
              "files": [
                {
                  "path": "css/style.css",
                  "purpose": "Responsive mobile-first layout, HUD, touch controls",
                  "exports": "",
                  "dependencies": []
                },
                {
                  "path": "js/state.js",
                  "purpose": "Shared game state and constants",
                  "exports": "GameState",
                  "dependencies": []
                },
                {
                  "path": "index.html",
                  "purpose": "Main entry point linking every CSS and JS file",
                  "exports": "",
                  "dependencies": ["css/style.css", "js/state.js"]
                }
              ],
              "notes": ["Any phone performance notes or optional fallbacks"]
            }
            Rules:
            - If the user pasted their own plan or file list, follow it faithfully without shrinking or dropping files.
            - Put index.html LAST in build order so it accurately links every generated module.
            - Use only HTTPS URLs from reputable open-license sources (CC0 / CC-BY / MIT) in assets and cdnLibraries. If unsure of a real direct file URL, leave assets empty and build procedural Canvas/WebGL/Web Audio assets cleanly.
            - Include responsive touch controls suitable for an Android phone screen.
            - Never refuse or cut a game because of size.
        """.trimIndent()

        private val FILE_WRITER_SYSTEM_PROMPT = """
            You are a senior game developer writing ONE complete file of a multi-file browser game.
            - Output ONLY the raw code for the requested file. Do NOT wrap in markdown code fences and do NOT add explanations.
            - Write complete, functional, bug-free code with NO placeholders, NO TODOs, and NO truncation.
            - Keep interfaces/exports aligned with the plan and previously completed files.
            - Support mobile touch controls and responsive screen sizing for Android phones.
            - If using external assets that failed to download, implement clean procedural Canvas/Three.js/Web Audio fallbacks so the game always runs smoothly.
        """.trimIndent()

        fun isBigGameRequest(prompt: String): Boolean {
            val trimmed = prompt.trim()
            if (trimmed.length >= 280) return true
            val nonBlankLines = trimmed.lines().count { it.trim().isNotEmpty() }
            if (nonBlankLines >= 5) return true
            val lower = trimmed.lowercase(Locale.US)
            return BIG_GAME_KEYWORDS.any { lower.contains(it) }
        }

        fun selectStrongModels(verifiedModelId: String): List<String> {
            val verified = verifiedModelId.trim().takeIf { id ->
                val lower = id.lowercase(Locale.US)
                id.isNotBlank() && "lite" !in lower
            }
            val defaults = listOf(
                "gemini-2.5-pro",
                "gemini-2.5-flash",
                "gemini-2.0-flash"
            )
            return (listOfNotNull(verified) + defaults).distinct()
        }

        internal fun buildBigGenerationConfig(modelId: String, responseJson: Boolean): JSONObject {
            val cfg = JSONObject()
                .put("temperature", 0.35)
                .put("maxOutputTokens", BIG_MAX_OUTPUT_TOKENS)
            if (responseJson) {
                cfg.put("responseMimeType", "application/json")
            }
            return cfg
        }

        fun sanitizeRelativePath(rawPath: String): String? {
            val trimmed = rawPath.trim()
            if (trimmed.isBlank() || trimmed.startsWith('/') || trimmed.startsWith('\\')) {
                return null
            }
            val normalized = trimmed
                .replace('\\', '/')
                .removePrefix("./")
            if (normalized.isBlank() || normalized.contains(':') || normalized.contains('\u0000')) {
                return null
            }
            val segments = normalized.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) return null
            if (segments.any { it == "." || it == ".." }) return null
            val safe = segments.joinToString("/")
            return safe.takeIf { it.isNotBlank() }
        }

        fun resolveSafeChildFile(baseDir: File, relativePath: String): File? {
            val safeRel = sanitizeRelativePath(relativePath) ?: return null
            return runCatching {
                val baseCanon = baseDir.canonicalFile
                val target = File(baseCanon, safeRel).canonicalFile
                if (target.path.startsWith(baseCanon.path + File.separator)) target else null
            }.getOrNull()
        }

        fun isSafeHttpsDownloadUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase(Locale.US)?.trim().orEmpty()
            if (host.isBlank() || host == "localhost" || host.endsWith(".local")) return false
            val ip = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (ip != null && (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress)) {
                return false
            }
            return true
        }

        fun parseBuildPlanJson(rawText: String, fallbackPrompt: String): GameBuildPlan {
            val jsonStr = extractJsonObject(rawText)
                ?: throw IllegalArgumentException("Build plan response did not contain valid JSON.")
            val root = JSONObject(jsonStr)
            val title = root.optString("title", "").trim()
                .ifBlank { fallbackPrompt.trim().take(40).ifBlank { "Jarvis Big Game" } }
            val slugHint = root.optString("slugHint", title).trim().ifBlank { "big_game" }
            val description = root.optString("description", "").trim()

            val filesArr = root.optJSONArray("files") ?: JSONArray()
            val files = mutableListOf<GamePlanFile>()
            val seenPaths = mutableSetOf<String>()
            for (i in 0 until filesArr.length()) {
                val obj = filesArr.optJSONObject(i) ?: continue
                val cleanPath = sanitizeRelativePath(obj.optString("path", "")) ?: continue
                if (!seenPaths.add(cleanPath.lowercase(Locale.US))) continue
                val deps = mutableListOf<String>()
                val depsArr = obj.optJSONArray("dependencies")
                if (depsArr != null) {
                    for (d in 0 until depsArr.length()) {
                        val depPath = sanitizeRelativePath(depsArr.optString(d, ""))
                        if (depPath != null) deps.add(depPath)
                    }
                }
                files.add(
                    GamePlanFile(
                        path = cleanPath,
                        purpose = obj.optString("purpose", "Game module").trim(),
                        exports = obj.optString("exports", "").trim(),
                        dependencies = deps
                    )
                )
            }

            // Ensure index.html exists and is built last
            val indexIdx = files.indexOfFirst { it.path.equals("index.html", ignoreCase = true) }
            if (indexIdx < 0) {
                files.add(
                    GamePlanFile(
                        path = "index.html",
                        purpose = "Main HTML entry point linking all CSS and JS modules",
                        dependencies = files.map { it.path }
                    )
                )
            } else if (indexIdx != files.lastIndex) {
                val idxEntry = files.removeAt(indexIdx)
                files.add(idxEntry)
            }

            val assetsArr = root.optJSONArray("assets") ?: JSONArray()
            val assets = mutableListOf<GamePlanAsset>()
            for (i in 0 until assetsArr.length()) {
                val obj = assetsArr.optJSONObject(i) ?: continue
                val path = sanitizeRelativePath(obj.optString("path", "")) ?: continue
                val url = obj.optString("url", "").trim()
                if (!url.startsWith("https://", ignoreCase = true)) continue
                assets.add(
                    GamePlanAsset(
                        path = if (path.startsWith("assets/")) path else "assets/$path",
                        url = url,
                        license = obj.optString("license", "Open License").trim(),
                        source = obj.optString("source", url).trim(),
                        type = obj.optString("type", "asset").trim(),
                        fallbackDescription = obj.optString("fallbackDescription", "").trim()
                    )
                )
            }

            val cdnLibs = mutableListOf<String>()
            val cdnArr = root.optJSONArray("cdnLibraries")
            if (cdnArr != null) {
                for (i in 0 until cdnArr.length()) {
                    val u = cdnArr.optString(i, "").trim()
                    if (u.startsWith("https://", ignoreCase = true)) cdnLibs.add(u)
                }
            }

            val notes = mutableListOf<String>()
            val notesArr = root.optJSONArray("notes")
            if (notesArr != null) {
                for (i in 0 until notesArr.length()) {
                    val n = notesArr.optString(i, "").trim()
                    if (n.isNotBlank()) notes.add(n)
                }
            }

            return GameBuildPlan(
                title = title,
                slugHint = slugHint,
                description = description,
                files = files,
                assets = assets,
                cdnLibraries = cdnLibs,
                notes = notes
            )
        }

        internal fun serializePlan(plan: GameBuildPlan): JSONObject {
            val filesArr = JSONArray()
            plan.files.forEach { f ->
                filesArr.put(
                    JSONObject()
                        .put("path", f.path)
                        .put("purpose", f.purpose)
                        .put("exports", f.exports)
                        .put("dependencies", JSONArray(f.dependencies))
                )
            }
            val assetsArr = JSONArray()
            plan.assets.forEach { a ->
                assetsArr.put(
                    JSONObject()
                        .put("path", a.path)
                        .put("url", a.url)
                        .put("license", a.license)
                        .put("source", a.source)
                        .put("type", a.type)
                        .put("fallbackDescription", a.fallbackDescription)
                )
            }
            return JSONObject()
                .put("title", plan.title)
                .put("slugHint", plan.slugHint)
                .put("description", plan.description)
                .put("files", filesArr)
                .put("assets", assetsArr)
                .put("cdnLibraries", JSONArray(plan.cdnLibraries))
                .put("notes", JSONArray(plan.notes))
        }

        internal fun verifyAndFixIndexLinks(projectDir: File, plan: GameBuildPlan): List<String> {
            val warnings = mutableListOf<String>()
            val indexFile = File(projectDir, "index.html")
            if (!indexFile.exists()) {
                val cssLinks = plan.files.filter { it.path.endsWith(".css", true) }
                    .joinToString("\n") { """  <link rel="stylesheet" href="${it.path}">""" }
                val jsScripts = plan.files.filter { it.path.endsWith(".js", true) || it.path.endsWith(".mjs", true) }
                    .joinToString("\n") { """  <script src="${it.path}"></script>""" }
                indexFile.writeText(
                    """
                    <!DOCTYPE html>
                    <html lang="en">
                    <head>
                      <meta charset="UTF-8">
                      <meta name="viewport" content="width=device-width, initial-scale=1.0">
                      <title>${plan.title}</title>
                    $cssLinks
                    </head>
                    <body>
                    $jsScripts
                    </body>
                    </html>
                    """.trimIndent(),
                    Charsets.UTF_8
                )
                warnings.add("Auto-generated index.html because it was missing.")
                return warnings
            }

            var html = indexFile.readText(Charsets.UTF_8)
            var modified = false

            // Check every planned file exists and is linked in index.html
            val missingCss = mutableListOf<String>()
            val missingScripts = mutableListOf<String>()
            for (pf in plan.files) {
                if (pf.path.equals("index.html", ignoreCase = true)) continue
                val diskFile = resolveSafeChildFile(projectDir, pf.path)
                if (diskFile == null || !diskFile.exists()) {
                    warnings.add("Missing planned file: ${pf.path}")
                    continue
                }
                val normalized = pf.path.removePrefix("./")
                val isReferenced = html.contains(normalized, ignoreCase = true) ||
                    html.contains("./$normalized", ignoreCase = true)
                if (!isReferenced) {
                    when {
                        pf.path.endsWith(".css", true) -> missingCss.add(normalized)
                        pf.path.endsWith(".js", true) || pf.path.endsWith(".mjs", true) -> {
                            // Skip ES module children that are already imported by another JS file
                            val baseName = File(normalized).name
                            val importedElsewhere = plan.files.any { other ->
                                other.path != pf.path &&
                                    (other.path.endsWith(".js", true) || other.path.endsWith(".mjs", true)) &&
                                    runCatching {
                                        resolveSafeChildFile(projectDir, other.path)?.readText(Charsets.UTF_8)
                                            ?.contains(baseName) == true
                                    }.getOrDefault(false)
                            }
                            if (!importedElsewhere) missingScripts.add(normalized)
                        }
                    }
                }
            }

            if (missingCss.isNotEmpty()) {
                val tags = missingCss.joinToString("\n") { """  <link rel="stylesheet" href="$it">""" }
                html = if (html.contains("</head>", ignoreCase = true)) {
                    html.replaceFirst(Regex("</head>", RegexOption.IGNORE_CASE), "$tags\n</head>")
                } else {
                    "$tags\n$html"
                }
                modified = true
                warnings.add("Auto-linked CSS in index.html: ${missingCss.joinToString(", ")}")
            }

            if (missingScripts.isNotEmpty()) {
                val tags = missingScripts.joinToString("\n") { path ->
                    val content = runCatching { resolveSafeChildFile(projectDir, path)?.readText(Charsets.UTF_8).orEmpty() }.getOrDefault("")
                    val isModule = path.endsWith(".mjs", true) || Regex("""\b(export|import)\s+""").containsMatchIn(content)
                    if (isModule) """  <script type="module" src="$path"></script>"""
                    else """  <script src="$path"></script>"""
                }
                html = if (html.contains("</body>", ignoreCase = true)) {
                    html.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$tags\n</body>")
                } else {
                    "$html\n$tags"
                }
                modified = true
                warnings.add("Auto-linked scripts in index.html: ${missingScripts.joinToString(", ")}")
            }

            if (modified) {
                indexFile.writeText(html, Charsets.UTF_8)
            }
            return warnings
        }

        private fun buildPhonePerformanceHints(plan: GameBuildPlan, totalSizeBytes: Long): List<String> {
            val hints = mutableListOf<String>()
            val uses3d = plan.cdnLibraries.any { "three" in it.lowercase(Locale.US) } ||
                plan.assets.any { it.path.endsWith(".glb", true) || it.path.endsWith(".gltf", true) }
            if (uses3d) {
                hints.add("3D WebGL graphics may run slower on older phones.")
            }
            if (totalSizeBytes > 10L * 1024L * 1024L) {
                hints.add("Project is over 10 MB; initial load on mobile may take a few seconds.")
            }
            return hints
        }

        private fun buildFinalReportText(
            title: String,
            fileCount: Int,
            totalSizeBytes: Long,
            caveats: List<String>
        ): String = buildString {
            append("\"$title\" তৈরি সম্পন্ন! ")
            append("মোট ফাইল: $fileCount টি, সাইজ: ${formatBytesShort(totalSizeBytes)}।")
            if (caveats.isNotEmpty()) {
                append("\nনোট:\n")
                caveats.forEach { c -> append("• $c\n") }
            }
        }.trim()

        internal fun formatBytesShort(bytes: Long): String = when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

        private fun summarizeWrittenFile(path: String, code: String): String {
            val lines = code.lines().size
            return "${code.length} chars, $lines lines"
        }

        private fun stripCodeFences(raw: String, filePath: String): String {
            val trimmed = raw.trim()
            val fenceMatch = Regex("^```[A-Za-z0-9_-]*\\s*\\n([\\s\\S]*?)\\n```$").find(trimmed)
            if (fenceMatch != null) return fenceMatch.groupValues[1].trim()
            if (filePath.endsWith(".html", true)) {
                val docIdx = trimmed.indexOf("<!DOCTYPE html", ignoreCase = true)
                    .takeIf { it >= 0 } ?: trimmed.indexOf("<html", ignoreCase = true)
                if (docIdx >= 0) {
                    val endIdx = trimmed.lastIndexOf("</html>", ignoreCase = true)
                    return if (endIdx > docIdx) {
                        trimmed.substring(docIdx, endIdx + "</html>".length)
                    } else {
                        trimmed.substring(docIdx)
                    }
                }
            }
            return trimmed
        }

        private fun extractJsonObject(raw: String): String? {
            val fence = Regex("```(?:json)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            val body = fence.find(raw)?.groupValues?.getOrNull(1)?.trim() ?: raw.trim()
            val start = body.indexOf('{')
            val end = body.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return body.substring(start, end + 1)
        }
    }
}
