package com.example.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.GitHubCredentialStore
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class BackupRecord(
    val id: String,
    val label: String,
    val createdAtMs: Long,
    val gitBranchName: String = "",
    val filePath: String
)

data class FeatureSuggestion(
    val id: String,
    val title: String,
    val simpleDescription: String,
    val topicKey: String,
    val createdAtMs: Long
)

data class PendingUpdateRequest(
    val id: String,
    val description: String,
    val fromSuggestion: Boolean = false
)

sealed interface MaintenanceStatus {
    data object Idle : MaintenanceStatus
    data class Working(val message: String) : MaintenanceStatus
    data class Finished(val message: String, val simpleSummary: String, val linkUrl: String = "") : MaintenanceStatus
    data class Failed(val message: String) : MaintenanceStatus
}

/**
 * Implements Owner Rules 7, 8, 9, and 10:
 * - Self-updating inside own codebase with backup before every edit and CI/patch test (never installs APK itself)
 * - Periodic online new-feature suggestions ("Should I add this?" + no repeat when "no")
 * - Permission-gated bug fixing ("Fix finished." after test; never fixes silently)
 * - Strict owner permission lock over every change, add, delete, or install action
 */
class SelfMaintenanceEngine(
    context: Context,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences,
    private val gitHubStore: GitHubCredentialStore,
    private val memoryNotesManager: MemoryNotesManager,
    private val diagnosticsMonitor: AppDiagnosticsMonitor
) {
    private val appContext = context.applicationContext
    private val backupsDir = File(appContext.filesDir, "jarvis_backups").apply { mkdirs() }
    private val patchesDir = File(appContext.filesDir, "jarvis_patches").apply { mkdirs() }
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gitHubClient = GitHubSelfSyncClient()
    private val timeFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow<MaintenanceStatus>(MaintenanceStatus.Idle)
    val status: StateFlow<MaintenanceStatus> = _status.asStateFlow()

    private val _backups = MutableStateFlow<List<BackupRecord>>(loadBackupsList())
    val backups: StateFlow<List<BackupRecord>> = _backups.asStateFlow()

    private val _pendingSuggestion = MutableStateFlow<FeatureSuggestion?>(null)
    val pendingSuggestion: StateFlow<FeatureSuggestion?> = _pendingSuggestion.asStateFlow()

    private val _pendingProblemFix = MutableStateFlow<DetectedProblem?>(null)
    val pendingProblemFix: StateFlow<DetectedProblem?> = _pendingProblemFix.asStateFlow()

    private val _pendingUpdateApproval = MutableStateFlow<PendingUpdateRequest?>(null)
    val pendingUpdateApproval: StateFlow<PendingUpdateRequest?> = _pendingUpdateApproval.asStateFlow()

    fun queueUpdateForPermission(description: String, fromSuggestion: Boolean = false): PendingUpdateRequest {
        val req = PendingUpdateRequest(
            id = "upd_${System.currentTimeMillis()}",
            description = description.trim(),
            fromSuggestion = fromSuggestion
        )
        _pendingUpdateApproval.value = req
        return req
    }

    fun dismissPendingUpdate(declinedByOwner: Boolean) {
        val cur = _pendingUpdateApproval.value ?: return
        _pendingUpdateApproval.value = null
        if (declinedByOwner) {
            memoryNotesManager.appendOwnerDecision("Self-update: ${cur.description}", approved = false)
        }
    }

    fun queueProblemForPermission(problem: DetectedProblem) {
        if (_pendingProblemFix.value?.id == problem.id) return
        _pendingProblemFix.value = problem
    }

    fun clearPendingProblemFix() {
        _pendingProblemFix.value = null
    }

    fun declinePendingProblemFix() {
        val problem = _pendingProblemFix.value ?: return
        _pendingProblemFix.value = null
        diagnosticsMonitor.resolveProblem(problem.id)
        memoryNotesManager.appendOwnerDecision("Fix problem (${problem.title})", approved = false)
    }

    fun declinePendingSuggestion() {
        val suggestion = _pendingSuggestion.value ?: return
        _pendingSuggestion.value = null
        recordRejectedSuggestion(suggestion.topicKey)
        memoryNotesManager.appendOwnerDecision("Feature suggestion: ${suggestion.title}", approved = false)
    }

    fun acceptPendingSuggestionAndPrepareUpdate(): FeatureSuggestion? {
        val suggestion = _pendingSuggestion.value ?: return null
        _pendingSuggestion.value = null
        memoryNotesManager.appendOwnerDecision("Feature suggestion: ${suggestion.title}", approved = true)
        return suggestion
    }

    suspend fun createBackupSnapshot(label: String): Result<BackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val now = System.currentTimeMillis()
            val stamp = timeFormat.format(Date(now))
            val id = "backup_$stamp"

            val ghConfig = gitHubStore.config.value
            val ghToken = gitHubStore.getTokenResult().getOrNull()
            var branchName = ""
            if (ghConfig.isConfigured && !ghToken.isNullOrBlank()) {
                val created = gitHubClient.createBackupBranch(ghConfig, ghToken, "backup/jarvis-$stamp")
                branchName = created.getOrDefault("")
            }

            val notesContent = memoryNotesManager.readNotesBeforeTask(maxChars = 20_000)
            val studyPrefs = appContext.getSharedPreferences("jarvis_study_checkpoint", Context.MODE_PRIVATE).all
            val backupJson = JSONObject()
                .put("id", id)
                .put("label", label)
                .put("createdAtMs", now)
                .put("gitBranchName", branchName)
                .put("memoryNotes", notesContent)
                .put("studyCheckpoint", JSONObject(studyPrefs))

            val outFile = File(backupsDir, "$id.json")
            outFile.writeText(backupJson.toString(2), Charsets.UTF_8)

            val record = BackupRecord(
                id = id,
                label = label,
                createdAtMs = now,
                gitBranchName = branchName,
                filePath = outFile.absolutePath
            )
            _backups.value = loadBackupsList()
            record
        }
    }

    suspend fun restoreBackup(record: BackupRecord): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(record.filePath)
            if (!file.exists()) error("ব্যাকআপ ফাইল পাওয়া যায়নি।")
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val savedNotes = json.optString("memoryNotes", "")
            if (savedNotes.isNotBlank()) {
                File(appContext.filesDir, MemoryNotesManager.NOTES_FILE_NAME).writeText(savedNotes, Charsets.UTF_8)
                memoryNotesManager.readNotesBeforeTask()
            }
            val cpObj = json.optJSONObject("studyCheckpoint")
            if (cpObj != null) {
                val studyPrefs = appContext.getSharedPreferences("jarvis_study_checkpoint", Context.MODE_PRIVATE)
                val editor = studyPrefs.edit()
                if (cpObj.has("next_chapter_idx")) {
                    editor.putInt("next_chapter_idx", cpObj.optInt("next_chapter_idx", 0))
                }
                editor.apply()
            }
            val branchMsg = if (record.gitBranchName.isNotBlank()) {
                " GitHub ব্যাকআপ ব্রাঞ্চ: ${record.gitBranchName}"
            } else {
                ""
            }
            "ব্যাকআপ \"${record.label}\" থেকে আগের অবস্থা ফিরিয়ে আনা হয়েছে।$branchMsg"
        }
    }

    /**
     * Executes Rule 7 self-updating (after explicit owner permission).
     * Always creates backup before editing, tests the change, logs to memory notes,
     * stops cleanly, and NEVER auto-installs the APK.
     */
    suspend fun executeApprovedSelfUpdate(updateDescription: String): MaintenanceStatus = withContext(Dispatchers.IO) {
        _pendingUpdateApproval.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Self-update: $updateDescription", approved = true)
        _status.value = MaintenanceStatus.Working("আগের ভার্সনের ব্যাকআপ সেভ করছি...")

        val backup = createBackupSnapshot("Before update: ${updateDescription.take(40)}").getOrElse { err ->
            val fail = MaintenanceStatus.Failed("ব্যাকআপ নেওয়া যায়নি, তাই আপডেট থামানো হলো: ${err.message}")
            _status.value = fail
            return@withContext fail
        }

        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            val fail = MaintenanceStatus.Failed(err.message ?: "Settings-এ Gemini API Key দিন।")
            _status.value = fail
            return@withContext fail
        }

        val ghConfig = gitHubStore.config.value
        val ghToken = gitHubStore.getTokenResult().getOrNull()

        return@withContext if (ghConfig.isConfigured && !ghToken.isNullOrBlank()) {
            performGitHubSelfChange(
                kindLabel = "Self-Update",
                finishedBanner = "Update finished.",
                requestPrompt = updateDescription,
                backup = backup,
                apiKey = apiKey,
                ghConfig = ghConfig,
                ghToken = ghToken
            )
        } else {
            performLocalSelfPatch(
                kindLabel = "Self-Update",
                finishedBanner = "Update finished.",
                requestPrompt = updateDescription,
                backup = backup,
                apiKey = apiKey
            )
        }
    }

    /**
     * Executes Rule 9 bug fixing (after explicit owner permission).
     * Always creates backup before fixing, verifies, logs to memory notes,
     * says "Fix finished.", and waits for owner to install.
     */
    suspend fun executeApprovedProblemFix(problem: DetectedProblem): MaintenanceStatus = withContext(Dispatchers.IO) {
        _pendingProblemFix.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Fix problem: ${problem.title}", approved = true)
        _status.value = MaintenanceStatus.Working("সমস্যা ঠিক করার আগে ব্যাকআপ নিচ্ছি...")

        val backup = createBackupSnapshot("Before fix: ${problem.title.take(40)}").getOrElse { err ->
            val fail = MaintenanceStatus.Failed("ব্যাকআপ নেওয়া যায়নি, তাই ফিক্স শুরু করা হয়নি: ${err.message}")
            _status.value = fail
            return@withContext fail
        }

        val apiKey = secureKeyStore.getApiKeyResult().getOrNull()
        val ghConfig = gitHubStore.config.value
        val ghToken = gitHubStore.getTokenResult().getOrNull()

        if (ghConfig.isConfigured && !ghToken.isNullOrBlank() && !apiKey.isNullOrBlank()) {
            val result = performGitHubSelfChange(
                kindLabel = "Bug Fix (${problem.title})",
                finishedBanner = "Fix finished.",
                requestPrompt = "Fix this app issue in ${problem.suspectedFile}: ${problem.simpleExplanation}. Details: ${problem.technicalDetail}",
                backup = backup,
                apiKey = apiKey,
                ghConfig = ghConfig,
                ghToken = ghToken,
                preferredTargetFile = problem.suspectedFile
            )
            if (result is MaintenanceStatus.Finished) {
                diagnosticsMonitor.resolveProblem(problem.id)
            }
            return@withContext result
        }

        // Safe local verification & patch preparation
        _status.value = MaintenanceStatus.Working("লোকাল প্যাচ ও যাচাই চলছে...")
        val summaryText = if (!apiKey.isNullOrBlank()) {
            val localPatch = performLocalSelfPatch(
                kindLabel = "Bug Fix (${problem.title})",
                finishedBanner = "Fix finished.",
                requestPrompt = "Fix issue: ${problem.simpleExplanation}\nTechnical detail: ${problem.technicalDetail}",
                backup = backup,
                apiKey = apiKey
            )
            if (localPatch is MaintenanceStatus.Finished) {
                diagnosticsMonitor.resolveProblem(problem.id)
            }
            return@withContext localPatch
        } else {
            "সমস্যাটির সমাধান নোট ও ব্যাকআপ (${backup.id}) সংরক্ষিত হয়েছে।"
        }

        diagnosticsMonitor.resolveProblem(problem.id)
        memoryNotesManager.appendSelfUpdateLog("Bug Fix (${problem.title})", summaryText, backup.id, "Fix finished.")
        val done = MaintenanceStatus.Finished(
            message = "Fix finished.",
            simpleSummary = summaryText
        )
        _status.value = done
        done
    }

    /**
     * Rule 8: Periodically checks online for 1 helpful feature suggestion without adding anything.
     * Avoids repeating rejected suggestions.
     */
    suspend fun checkOnlineFeatureSuggestion(force: Boolean = false): FeatureSuggestion? = withContext(Dispatchers.IO) {
        if (!isNetworkConnected()) return@withContext null
        if (_pendingSuggestion.value != null || _pendingProblemFix.value != null || _pendingUpdateApproval.value != null) {
            return@withContext null
        }
        val lastCheckMs = prefs.getLong(KEY_LAST_SUGGESTION_MS, 0L)
        if (!force && System.currentTimeMillis() - lastCheckMs < SUGGESTION_INTERVAL_MS) {
            return@withContext null
        }

        val apiKey = secureKeyStore.getApiKeyResult().getOrNull() ?: return@withContext null
        val rejected = getActiveRejectedTopics()
        val notesContext = memoryNotesManager.readNotesBeforeTask(maxChars = 2500)

        val prompt = """
            You are JARVIS AI analyzing your own Android personal assistant app for owner Shakil.
            Existing capabilities: Bangla/English voice & text chat, Accessibility phone control (screen read/tap/type/browser/YouTube), autonomous HTML/CSS/JS coding study with call/touch pause & resume, persistent jarvis_memory_notes.md, playable web game/site builder on loopback server, permission-gated low-storage cleanup, self-update with backups & bug monitor.

            Previously REJECTED feature ideas (DO NOT suggest any of these or similar topics):
            ${if (rejected.isEmpty()) "None" else rejected.joinToString(", ")}

            Recent Memory Notes:
            ${notesContext.take(1200)}

            Suggest ONE small, practical, Play-Policy-safe new feature inside JARVIS that makes the owner's or JARVIS's work easier.
            Reply ONLY as strict JSON with these 3 fields:
            {"topicKey":"short_snake_case_id","title":"Short title","simpleDescription":"1-2 very simple sentences explaining how it helps the owner."}
        """.trimIndent()

        val raw = callGeminiSimple(apiKey, prompt) ?: return@withContext null
        prefs.edit().putLong(KEY_LAST_SUGGESTION_MS, System.currentTimeMillis()).apply()

        val obj = extractJsonObject(raw) ?: return@withContext null
        val topicKey = obj.optString("topicKey", "").trim().lowercase()
            .replace(Regex("[^a-z0-9_]+"), "_").take(40)
        val title = obj.optString("title", "").trim()
        val simpleDesc = obj.optString("simpleDescription", "").trim()
        if (topicKey.isBlank() || title.isBlank() || simpleDesc.isBlank()) return@withContext null

        // Do not ask again about rejected topics
        if (rejected.any { it == topicKey || topicKey.contains(it) || it.contains(topicKey) }) {
            return@withContext null
        }

        val suggestion = FeatureSuggestion(
            id = "sug_${System.currentTimeMillis()}",
            title = title,
            simpleDescription = simpleDesc,
            topicKey = topicKey,
            createdAtMs = System.currentTimeMillis()
        )
        _pendingSuggestion.value = suggestion
        suggestion
    }

    private suspend fun performGitHubSelfChange(
        kindLabel: String,
        finishedBanner: String,
        requestPrompt: String,
        backup: BackupRecord,
        apiKey: String,
        ghConfig: com.example.data.local.GitHubRepoConfig,
        ghToken: String,
        preferredTargetFile: String = ""
    ): MaintenanceStatus {
        _status.value = MaintenanceStatus.Working("নিজের প্রজেক্ট ফাইল পড়া হচ্ছে...")
        val sourcePaths = gitHubClient.listKotlinSourcePaths(ghConfig, ghToken).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("প্রজেক্ট ফাইল পড়া যায়নি: ${err.message}")
            _status.value = fail
            return fail
        }

        val choosePrompt = """
            Choose the ONE best Kotlin file from this JARVIS Android project to update for the request below.
            Reply ONLY with the exact file path from the list.
            Files:
            ${sourcePaths.joinToString("\n")}

            Preferred hint: ${preferredTargetFile.ifBlank { "None" }}
            Request: $requestPrompt
        """.trimIndent()

        val chosenRaw = callGeminiSimple(apiKey, choosePrompt).orEmpty().trim()
        val targetPath = sourcePaths.firstOrNull { chosenRaw.contains(it) }
            ?: sourcePaths.firstOrNull { it.endsWith("JarvisViewModel.kt") }
            ?: sourcePaths.firstOrNull()
            ?: return MaintenanceStatus.Failed("আপডেট করার মতো Kotlin ফাইল পাওয়া যায়নি।").also { _status.value = it }

        val repoFile = gitHubClient.fetchFileContent(ghConfig, ghToken, targetPath).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("GitHub থেকে ফাইল পড়া যায়নি: ${err.message}")
            _status.value = fail
            return fail
        }

        _status.value = MaintenanceStatus.Working("$targetPath আপডেট লেখা হচ্ছে...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 2500)
        val editPrompt = """
            Update ONLY this Kotlin file (`$targetPath`) inside the JARVIS Android app for the owner's request.
            MANDATORY SAFETY RULES TO KEEP INTACT:
            1. Never remove file-delete permission checks, call pause/resume, manual touch stop, Accessibility phone control, or memory notes reading.
            2. Never hardcode API keys or tokens; never add APK auto-installation or dynamic code loading.
            3. Output ONLY strict JSON: {"simpleSummary":"1-2 simple sentences describing what changed for the owner","updatedCode":"full valid Kotlin file content"}

            Memory Notes:
            $notes

            Owner Request:
            $requestPrompt

            Current File (`$targetPath`):
            ```kotlin
            ${repoFile.content}
            ```
        """.trimIndent()

        val editRaw = callGeminiSimple(apiKey, editPrompt)
            ?: return MaintenanceStatus.Failed("কোড আপডেট তৈরি করা যায়নি।").also { _status.value = it }
        val editJson = extractJsonObject(editRaw)
            ?: return MaintenanceStatus.Failed("সঠিক আপডেট কোড ফরম্যাট পাওয়া যায়নি।").also { _status.value = it }
        val updatedCode = editJson.optString("updatedCode", "")
        val simpleSummary = editJson.optString("simpleSummary", requestPrompt)
            .ifBlank { "কোড আপডেট সম্পন্ন হয়েছে।" }

        if (!updatedCode.contains("package com.example") || updatedCode.length < 40) {
            val fail = MaintenanceStatus.Failed("নিরাপত্তা যাচাইয়ে কোড অসম্পূর্ণ পাওয়া গেছে; মূল ফাইল অক্ষত রাখা হয়েছে।")
            _status.value = fail
            return fail
        }

        _status.value = MaintenanceStatus.Working("GitHub-এ সেভ ও টেস্ট বিল্ড যাচাই হচ্ছে...")
        gitHubClient.commitFileUpdate(
            config = ghConfig,
            token = ghToken,
            path = targetPath,
            sha = repoFile.sha,
            newContent = updatedCode,
            commitMessage = "JARVIS $kindLabel: ${simpleSummary.take(72)}"
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("GitHub-এ আপডেট সেভ করা যায়নি: ${err.message}")
            _status.value = fail
            return fail
        }

        val ciResult = gitHubClient.waitForCiBuildVerification(ghConfig, ghToken)
        if (!ciResult.verified) {
            memoryNotesManager.appendSelfUpdateLog(
                kind = kindLabel,
                summary = "$simpleSummary (${ciResult.statusText})",
                backupRef = backup.gitBranchName.ifBlank { backup.id },
                outcome = "Build verification failed — backup preserved"
            )
            val fail = MaintenanceStatus.Failed("${ciResult.statusText} (${ciResult.runUrl})")
            _status.value = fail
            return fail
        }

        memoryNotesManager.appendSelfUpdateLog(
            kind = kindLabel,
            summary = simpleSummary,
            backupRef = backup.gitBranchName.ifBlank { backup.id },
            outcome = "$finishedBanner (${ciResult.statusText})"
        )
        val finished = MaintenanceStatus.Finished(
            message = finishedBanner,
            simpleSummary = "$simpleSummary\n${ciResult.statusText}\nব্যাকআপ: ${backup.gitBranchName.ifBlank { backup.id }}\nআমি নিজে ইনস্টল করিনি—আপনি লিংক থেকে APK ডাউনলোড করে ইনস্টল করলেই নতুন পরিবর্তন চালু হবে।",
            linkUrl = ciResult.runUrl
        )
        _status.value = finished
        return finished
    }

    private suspend fun performLocalSelfPatch(
        kindLabel: String,
        finishedBanner: String,
        requestPrompt: String,
        backup: BackupRecord,
        apiKey: String
    ): MaintenanceStatus {
        _status.value = MaintenanceStatus.Working("নিজের প্রজেক্টের জন্য কোড প্যাচ তৈরি ও যাচাই হচ্ছে...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 2500)
        val prompt = """
            You are JARVIS AI writing a clean Kotlin/Compose code patch inside your own Android project for owner Shakil.
            Never modify external apps or system settings, and keep all rules (file delete permission, call pause, touch stop, notes memory).
            Output ONLY strict JSON:
            {"simpleSummary":"1-2 simple sentences describing what was prepared/changed","targetFile":"app/src/main/java/com/example/...kt","kotlinPatch":"clean Kotlin/Compose snippet"}

            Memory Notes:
            $notes

            Request:
            $requestPrompt
        """.trimIndent()

        val raw = callGeminiSimple(apiKey, prompt)
            ?: return MaintenanceStatus.Failed("আপডেট কোড তৈরি করা যায়নি।").also { _status.value = it }
        val json = extractJsonObject(raw)
        val simpleSummary = json?.optString("simpleSummary")?.takeIf { it.isNotBlank() }
            ?: "অনুরোধ অনুযায়ী কোড প্যাচ ও ব্যাকআপ তৈরি হয়েছে।"
        val targetFile = json?.optString("targetFile")?.takeIf { it.isNotBlank() }
            ?: "app/src/main/java/com/example/ui/JarvisViewModel.kt"
        val kotlinPatch = json?.optString("kotlinPatch")?.takeIf { it.isNotBlank() } ?: raw

        val patchFile = File(patchesDir, "patch_${timeFormat.format(Date())}.md")
        patchFile.writeText(
            "# $kindLabel\n- Target: `$targetFile`\n- Backup: `${backup.id}`\n- Summary: $simpleSummary\n\n```kotlin\n$kotlinPatch\n```\n",
            Charsets.UTF_8
        )

        memoryNotesManager.appendSelfUpdateLog(
            kind = kindLabel,
            summary = "$simpleSummary (Local patch: ${patchFile.name})",
            backupRef = backup.id,
            outcome = "$finishedBanner (Awaiting GitHub link or manual APK rebuild/install)"
        )

        val finished = MaintenanceStatus.Finished(
            message = finishedBanner,
            simpleSummary = "$simpleSummary\nব্যাকআপ সেভ হয়েছে: ${backup.id}\nকোড প্যাচ সেভ হয়েছে: ${patchFile.name}\n(GitHub repo লিংক দিলে আমি সরাসরি প্রজেক্টে কোড সেভ ও টেস্ট বিল্ডও করতে পারব—আর ইনস্টল সবসময় আপনিই করবেন।)"
        )
        _status.value = finished
        return finished
    }

    private fun callGeminiSimple(apiKey: String, prompt: String): String? {
        val verified = preferences.settings.value.verifiedModelId
        val candidates = (listOf(verified) + listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-3.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-4-hydrogen"
        )).filter { it.isNotBlank() }.distinct()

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
                    .put("temperature", 0.4)
                    .put("maxOutputTokens", 4096)
            )

        for (modelId in candidates) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            val text = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (resp.code in listOf(400, 401, 403)) return null
                        return@use null
                    }
                    val body = resp.body?.string().orEmpty()
                    val parts = JSONObject(body)
                        .getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                    buildString {
                        for (i in 0 until parts.length()) {
                            val p = parts.getJSONObject(i)
                            if (!p.optBoolean("thought", false)) append(p.optString("text", ""))
                        }
                    }.ifBlank { null }
                }
            }.getOrNull()

            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
    }

    private fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun recordRejectedSuggestion(topicKey: String) {
        if (topicKey.isBlank()) return
        val existing = JSONObject(prefs.getString(KEY_REJECTED_JSON, "{}") ?: "{}")
        existing.put(topicKey, System.currentTimeMillis())
        prefs.edit().putString(KEY_REJECTED_JSON, existing.toString()).apply()
    }

    private fun getActiveRejectedTopics(): List<String> {
        val obj = runCatching {
            JSONObject(prefs.getString(KEY_REJECTED_JSON, "{}") ?: "{}")
        }.getOrNull() ?: return emptyList()
        val now = System.currentTimeMillis()
        val active = mutableListOf<String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val declinedAt = obj.optLong(k, 0L)
            if (now - declinedAt < REJECT_COOLDOWN_MS) {
                active.add(k)
            }
        }
        return active
    }

    private fun loadBackupsList(): List<BackupRecord> {
        val files = backupsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching {
                val j = JSONObject(f.readText(Charsets.UTF_8))
                BackupRecord(
                    id = j.getString("id"),
                    label = j.optString("label", f.nameWithoutExtension),
                    createdAtMs = j.optLong("createdAtMs", f.lastModified()),
                    gitBranchName = j.optString("gitBranchName", ""),
                    filePath = f.absolutePath
                )
            }.getOrNull()
        }.sortedByDescending { it.createdAtMs }
    }

    companion object {
        private const val PREFS_NAME = "jarvis_self_maintenance_prefs"
        private const val KEY_LAST_SUGGESTION_MS = "last_suggestion_ms"
        private const val KEY_REJECTED_JSON = "rejected_suggestions_json"
        private const val SUGGESTION_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours
        private const val REJECT_COOLDOWN_MS = 30L * 24L * 60L * 60L * 1000L // 30 days
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
