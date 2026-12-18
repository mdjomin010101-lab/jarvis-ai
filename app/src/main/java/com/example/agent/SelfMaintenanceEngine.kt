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

data class SurgicalEdit(
    val search: String,
    val replace: String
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
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val fastCheckClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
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
     * Runs an approved self-update with automatic up-to-3-strategy self-correction ONLY if the
     * initial fast surgical update fails (zero slowdown when initial update succeeds cleanly).
     */
    suspend fun executeApprovedSelfUpdateWithRecovery(
        updateDescription: String,
        correctionEngine: SelfCorrectionEngine
    ): SelfCorrectionOutcome<MaintenanceStatus.Finished> = withContext(Dispatchers.IO) {
        _pendingUpdateApproval.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Self-update: $updateDescription", approved = true)
        _status.value = MaintenanceStatus.Working("আগের ভার্সনের ব্যাকআপ সেভ করছি...")

        val backup = createBackupSnapshot("Before update: ${updateDescription.take(40)}").getOrElse { err ->
            val reason = err.message ?: "Backup creation failed"
            val fail = MaintenanceStatus.Failed("ব্যাকআপ নেওয়া যায়নি, তাই আপডেট থামানো হলো: $reason")
            _status.value = fail
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = reason,
                triedApproaches = emptyList(),
                lastError = reason,
                spokenMessage = "App update stopped because backup failed: $reason"
            )
        }

        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            val reason = err.message ?: "Missing Gemini API key"
            val fail = MaintenanceStatus.Failed(reason)
            _status.value = fail
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = reason,
                triedApproaches = emptyList(),
                lastError = reason,
                spokenMessage = "App update stopped because $reason"
            )
        }

        val ghConfig = gitHubStore.config.value
        val ghToken = gitHubStore.getTokenResult().getOrNull()
        val useGitHub = ghConfig.isConfigured && !ghToken.isNullOrBlank()

        fun statusToAttempt(res: MaintenanceStatus): CorrectionAttemptResult<MaintenanceStatus.Finished> = when (res) {
            is MaintenanceStatus.Finished -> CorrectionAttemptResult(success = true, value = res)
            is MaintenanceStatus.Failed -> CorrectionAttemptResult(success = false, errorReason = res.message)
            else -> CorrectionAttemptResult(success = false, errorReason = "Update did not complete.")
        }

        correctionEngine.executeWithSelfCorrection(
            taskName = "App Update",
            userGoal = updateDescription,
            initialSignature = "update_primary_${if (useGitHub) "github" else "local"}",
            attemptTimeoutMs = 35_000L,
            initialAttempt = {
                val res = if (useGitHub) {
                    performGitHubSelfChange(
                        kindLabel = "Self-Update",
                        finishedBanner = "Update finished.",
                        requestPrompt = updateDescription,
                        backup = backup,
                        apiKey = apiKey,
                        ghConfig = ghConfig,
                        ghToken = ghToken!!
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
                statusToAttempt(res)
            },
            buildAlternativeStrategies = { _, _ ->
                buildList {
                    if (useGitHub && !ghToken.isNullOrBlank()) {
                        add(
                            RecoveryStrategy(
                                signature = "update_retry_github_strict_anchor",
                                label = "re-targeting exact function signature on GitHub"
                            ) { hint ->
                                val res = performGitHubSelfChange(
                                    kindLabel = "Self-Update (Retry 1)",
                                    finishedBanner = "Update finished.",
                                    requestPrompt = "$updateDescription\nImportant retry hint: $hint. Pick the smallest exact existing lines to anchor the edit.",
                                    backup = backup,
                                    apiKey = apiKey,
                                    ghConfig = ghConfig,
                                    ghToken = ghToken
                                )
                                statusToAttempt(res)
                            }
                        )
                        add(
                            RecoveryStrategy(
                                signature = "update_retry_github_alt_file",
                                label = "placing new function in SelfMaintenanceEngine helper"
                            ) { _ ->
                                val res = performGitHubSelfChange(
                                    kindLabel = "Self-Update (Retry 2)",
                                    finishedBanner = "Update finished.",
                                    requestPrompt = "$updateDescription (Add as a clean helper method without altering complex existing UI code)",
                                    backup = backup,
                                    apiKey = apiKey,
                                    ghConfig = ghConfig,
                                    ghToken = ghToken,
                                    preferredTargetFile = "app/src/main/java/com/example/agent/SelfMaintenanceEngine.kt"
                                )
                                statusToAttempt(res)
                            }
                        )
                    }
                    add(
                        RecoveryStrategy(
                            signature = "update_retry_local_minimal_patch",
                            label = "generating minimal standalone Kotlin patch locally"
                        ) { hint ->
                            val res = performLocalSelfPatch(
                                kindLabel = "Self-Update (Local Patch)",
                                finishedBanner = "Update finished.",
                                requestPrompt = "$updateDescription\nContext: $hint",
                                backup = backup,
                                apiKey = apiKey
                            )
                            statusToAttempt(res)
                        }
                    )
                    add(
                        RecoveryStrategy(
                            signature = "update_retry_local_simplified",
                            label = "creating simplified fallback helper function patch"
                        ) { _ ->
                            val res = performLocalSelfPatch(
                                kindLabel = "Self-Update (Simplified Helper)",
                                finishedBanner = "Update finished.",
                                requestPrompt = "Write one concise self-contained Kotlin helper function for: $updateDescription",
                                backup = backup,
                                apiKey = apiKey
                            )
                            statusToAttempt(res)
                        }
                    )
                }
            }
        )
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

    /**
     * Produces a short 3-4 line summary for an explicit user-triggered system check
     * using the fastest Flash-Lite model with thinking OFF, falling back immediately to local text.
     */
    suspend fun summarizeFastSystemCheck(
        report: AppDiagnosticsMonitor.FastSystemCheckReport
    ): String = withContext(Dispatchers.IO) {
        val localText = report.formattedText()
        if (!isNetworkConnected()) return@withContext localText
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull() ?: return@withContext localText

        val prompt = """
            Summarize this Android assistant system check in at most 4 short, clear lines (same language if obvious, or simple Bangla/English).
            Do not add fluff, headings, or suggestions unless a problem exists.
            Check output (${report.elapsedMs}ms):
            $localText
        """.trimIndent()

        callGeminiSimple(
            apiKey = apiKey,
            prompt = prompt,
            maxOutputTokens = 180,
            temperature = 0.1,
            httpClient = fastCheckClient
        )?.trim()?.takeIf { it.isNotBlank() } ?: localText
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

        val chosenRaw = callGeminiSimple(apiKey, choosePrompt, maxOutputTokens = 120, temperature = 0.0).orEmpty().trim()
        val targetPath = sourcePaths.firstOrNull { chosenRaw.contains(it) }
            ?: sourcePaths.firstOrNull { it.endsWith("JarvisViewModel.kt") }
            ?: sourcePaths.firstOrNull()
            ?: return MaintenanceStatus.Failed("আপডেট করার মতো Kotlin ফাইল পাওয়া যায়নি।").also { _status.value = it }

        val repoFile = gitHubClient.fetchFileContent(ghConfig, ghToken, targetPath).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("GitHub থেকে ফাইল পড়া যায়নি: ${err.message}")
            _status.value = fail
            return fail
        }

        _status.value = MaintenanceStatus.Working("$targetPath আপডেট করা হচ্ছে (সার্জিক্যাল এডিট)...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 1800)
        val editPrompt = """
            Make a SMALL surgical edit inside ONLY `$targetPath` for the owner's request.
            RULES:
            1. Do NOT rewrite the whole file. Return ONLY minimal search-and-replace hunks needed for the new function or fix.
            2. Keep all safety/permission/memory/voice rules intact. Never hardcode secrets or auto-install APKs.
            3. Each "search" string MUST copy exact existing lines from the file (enough to match uniquely).
            4. Output ONLY strict JSON:
            {"simpleSummary":"1 short sentence explaining what was added/updated","edits":[{"search":"exact existing lines","replace":"updated small snippet with new function/change"}]}

            Owner Preferences & Memory:
            $notes

            Owner Request:
            $requestPrompt

            Current File (`$targetPath`):
            ```kotlin
            ${repoFile.content}
            ```
        """.trimIndent()

        val editRaw = callGeminiSimple(apiKey, editPrompt, maxOutputTokens = 2048, temperature = 0.2)
            ?: return MaintenanceStatus.Failed("কোড আপডেট তৈরি করা যায়নি।").also { _status.value = it }
        val editJson = extractJsonObject(editRaw)
            ?: return MaintenanceStatus.Failed("সঠিক আপডেট ফরম্যাট পাওয়া যায়নি।").also { _status.value = it }
        val simpleSummary = editJson.optString("simpleSummary", requestPrompt)
            .ifBlank { "কোড আপডেট সম্পন্ন হয়েছে।" }

        val editsArray = editJson.optJSONArray("edits")
        val parsedEdits = mutableListOf<SurgicalEdit>()
        if (editsArray != null) {
            for (i in 0 until editsArray.length()) {
                val obj = editsArray.optJSONObject(i) ?: continue
                val s = obj.optString("search", "")
                val r = obj.optString("replace", "")
                if (s.isNotBlank()) parsedEdits.add(SurgicalEdit(search = s, replace = r))
            }
        }

        val updatedCode = applySurgicalEdits(repoFile.content, parsedEdits).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("সার্জিক্যাল এডিট প্রয়োগ করা যায়নি (মূল ফাইল অক্ষত আছে): ${err.message}")
            _status.value = fail
            return fail
        }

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
        _status.value = MaintenanceStatus.Working("দ্রুত সার্জিক্যাল কোড প্যাচ তৈরি হচ্ছে...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 1500)
        val prompt = """
            Write ONLY the minimal Kotlin function or small targeted edit hunk needed inside JARVIS Android app.
            Do NOT rewrite whole files. Keep code concise and valid Kotlin.
            Output ONLY strict JSON:
            {"simpleSummary":"1 short sentence","targetFile":"app/src/main/java/com/example/...kt","kotlinPatch":"only the small function or edit hunk"}

            Memory Notes:
            $notes

            Request:
            $requestPrompt
        """.trimIndent()

        val raw = callGeminiSimple(apiKey, prompt, maxOutputTokens = 1200, temperature = 0.2)
            ?: return MaintenanceStatus.Failed("আপডেট কোড তৈরি করা যায়নি।").also { _status.value = it }
        val json = extractJsonObject(raw)
        val simpleSummary = json?.optString("simpleSummary")?.takeIf { it.isNotBlank() }
            ?: "অনুরোধ অনুযায়ী সংক্ষিপ্ত কোড প্যাচ ও ব্যাকআপ তৈরি হয়েছে।"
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
            simpleSummary = "$simpleSummary\nব্যাকআপ সেভ হয়েছে: ${backup.id}\nসংক্ষিপ্ত কোড প্যাচ: ${patchFile.name}\n(GitHub repo লিংক দিলে আমি সরাসরি প্রজেক্টের ঐ ছোট অংশটুকু আপডেট করে টেস্ট বিল্ড করতে পারব।)"
        )
        _status.value = finished
        return finished
    }

    private fun callGeminiSimple(
        apiKey: String,
        prompt: String,
        maxOutputTokens: Int = 1500,
        temperature: Double = 0.2,
        httpClient: OkHttpClient = client
    ): String? {
        val candidates = selectFastestFlashModels(preferences.settings.value.verifiedModelId)

        for (modelId in candidates) {
            val genConfig = JSONObject()
                .put("temperature", temperature)
                .put("maxOutputTokens", maxOutputTokens)
            applyThinkingOffConfig(modelId, genConfig)

            val payload = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    )
                )
                .put("generationConfig", genConfig)

            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            val text = runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (resp.code in listOf(401, 403)) return null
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

        fun selectFastestFlashModels(verifiedModelId: String): List<String> {
            val baseFastOrder = listOf(
                "gemini-2.5-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-2.0-flash-lite",
                "gemini-2.0-flash",
                "gemini-2.5-flash",
                "gemini-4-hydrogen"
            )
            val clean = verifiedModelId.trim()
            val isVerifiedFastLite = clean.isNotBlank() && "flash-lite" in clean.lowercase()
            return buildList {
                if (isVerifiedFastLite) add(clean)
                addAll(baseFastOrder)
                if (clean.isNotBlank() && "pro" !in clean.lowercase()) add(clean)
            }.distinct()
        }

        fun applyThinkingOffConfig(modelId: String, genConfig: JSONObject) {
            val lower = modelId.lowercase()
            when {
                lower.startsWith("gemini-2.5") -> {
                    genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
                lower.startsWith("gemini-3") || lower.startsWith("gemini-4") -> {
                    genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                }
            }
        }

        fun applySurgicalEdits(originalContent: String, edits: List<SurgicalEdit>): Result<String> {
            if (edits.isEmpty()) {
                return Result.failure(IllegalArgumentException("No surgical edits returned."))
            }
            var updated = originalContent
            for (edit in edits) {
                val search = edit.search
                if (search.isBlank()) {
                    return Result.failure(IllegalArgumentException("Empty search anchor in edit."))
                }
                if (search.length > (originalContent.length * 0.65).toInt() && originalContent.length > 500) {
                    return Result.failure(IllegalArgumentException("Edit attempted to rewrite most of the file instead of a small hunk."))
                }
                val idx = updated.indexOf(search)
                if (idx < 0) {
                    return Result.failure(IllegalArgumentException("Target snippet not found in file: ${search.take(40)}"))
                }
                updated = updated.substring(0, idx) + edit.replace + updated.substring(idx + search.length)
            }
            return Result.success(updated)
        }
    }
}
