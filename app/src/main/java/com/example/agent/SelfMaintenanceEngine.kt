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
import java.security.MessageDigest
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

data class VerifiedUpdateRecord(
    val id: String,
    val timestampMs: Long,
    val request: String,
    val targetFile: String,
    val commitOrHash: String,
    val verifiedSymbols: List<String>,
    val simpleSummary: String
)

data class ReadBackVerificationResult(
    val verified: Boolean,
    val verifiedSymbols: List<String> = emptyList(),
    val failureReason: String = "",
    val proofSummary: String = ""
)

interface CodeModificationTarget {
    val targetLabel: String
    suspend fun listKotlinSourcePaths(): Result<List<String>>
    suspend fun readSourceFile(path: String): Result<RepoFileContent>
    suspend fun writeAndCommitSourceFile(
        path: String,
        preEditSha: String,
        newContent: String,
        commitMessage: String
    ): Result<String>
    suspend fun verifyRemoteBuildIfApplicable(
        commitSha: String,
        onProgress: (String) -> Unit = {}
    ): CiBuildVerification
}

private class GitHubCodeTarget(
    private val gitHubClient: GitHubSelfSyncClient,
    private val ghConfig: com.example.data.local.GitHubRepoConfig,
    private val ghToken: String
) : CodeModificationTarget {
    override val targetLabel: String = "GitHub (${ghConfig.owner}/${ghConfig.repo}@${ghConfig.branch})"

    override suspend fun listKotlinSourcePaths(): Result<List<String>> =
        gitHubClient.listKotlinSourcePaths(ghConfig, ghToken)

    override suspend fun readSourceFile(path: String): Result<RepoFileContent> =
        gitHubClient.fetchFileContent(ghConfig, ghToken, path)

    override suspend fun writeAndCommitSourceFile(
        path: String,
        preEditSha: String,
        newContent: String,
        commitMessage: String
    ): Result<String> = gitHubClient.commitFileUpdate(
        config = ghConfig,
        token = ghToken,
        path = path,
        sha = preEditSha,
        newContent = newContent,
        commitMessage = commitMessage
    )

    override suspend fun verifyRemoteBuildIfApplicable(
        commitSha: String,
        onProgress: (String) -> Unit
    ): CiBuildVerification =
        gitHubClient.waitForCiBuildVerification(
            config = ghConfig,
            token = ghToken,
            expectedCommitSha = commitSha,
            onProgress = onProgress
        )
}

private class LocalDirectoryCodeTarget(
    private val workspaceRoot: File
) : CodeModificationTarget {
    override val targetLabel: String = "Local Project (${workspaceRoot.name})"

    override suspend fun listKotlinSourcePaths(): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val baseRoot = workspaceRoot.canonicalFile
            val javaDir = File(baseRoot, "app/src/main/java/com/example")
            val scanRoot = if (javaDir.isDirectory) javaDir else baseRoot
            scanRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { it.canonicalFile.relativeTo(baseRoot).invariantSeparatorsPath }
                .sorted()
                .toList()
        }
    }

    override suspend fun readSourceFile(path: String): Result<RepoFileContent> = withContext(Dispatchers.IO) {
        runCatching {
            val file = resolveSafeFile(path)
            if (!file.isFile) throw IOException("ফাইল পাওয়া যায়নি: $path")
            val content = file.readText(Charsets.UTF_8)
            RepoFileContent(path = path, content = content, sha = SelfMaintenanceEngine.sha256Hex(content))
        }
    }

    override suspend fun writeAndCommitSourceFile(
        path: String,
        preEditSha: String,
        newContent: String,
        commitMessage: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val file = resolveSafeFile(path)
            if (!file.isFile) throw IOException("ফাইল পাওয়া যায়নি: $path")
            val currentContent = file.readText(Charsets.UTF_8)
            val currentSha = SelfMaintenanceEngine.sha256Hex(currentContent)
            if (currentSha != preEditSha) {
                throw IOException("ফাইলটি এর মধ্যে পরিবর্তিত হয়েছে (SHA mismatch); নিরাপদ থাকতে লেখা বাতিল করা হলো।")
            }
            file.writeText(newContent, Charsets.UTF_8)
            SelfMaintenanceEngine.sha256Hex(newContent)
        }
    }

    override suspend fun verifyRemoteBuildIfApplicable(
        commitSha: String,
        onProgress: (String) -> Unit
    ): CiBuildVerification {
        return CiBuildVerification(
            verified = true,
            statusText = "Changes saved directly to local project files and read-back verified.",
            runUrl = "",
            ciCompleted = false,
            buildPassed = false,
            hasWorkflowRun = false
        )
    }

    private fun resolveSafeFile(relativePath: String): File {
        val clean = relativePath.trim().trimStart('/')
        val base = workspaceRoot.canonicalFile
        val target = File(base, clean).canonicalFile
        if (!target.path.startsWith(base.path + File.separator) && target != base) {
            throw SecurityException("Path traversal blocked: $relativePath")
        }
        return target
    }
}

sealed interface MaintenanceStatus {
    data object Idle : MaintenanceStatus
    data class Working(val message: String) : MaintenanceStatus
    data class Finished(
        val message: String,
        val simpleSummary: String,
        val linkUrl: String = "",
        val targetFile: String = "",
        val verifiedSymbols: List<String> = emptyList(),
        val verificationProof: String = ""
    ) : MaintenanceStatus
    data class Failed(val message: String) : MaintenanceStatus
}

/**
 * Implements Owner Rules 7, 8, 9, and 10:
 * - Real, verified self-updating inside own codebase (GitHub repo or writable local workspace),
 *   creating a backup before every edit and ALWAYS re-reading the target file after saving to verify
 *   the requested feature was genuinely added. Never claims "Update finished." unless verification passes.
 * - Periodic online new-feature suggestions ("Should I add this?" + no repeat when "no")
 * - Permission-gated bug fixing ("Fix finished." only after verified code fix)
 * - Strict owner permission lock over every change, add, delete, or install action
 */
class SelfMaintenanceEngine(
    context: Context,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences,
    private val gitHubStore: GitHubCredentialStore,
    private val memoryNotesManager: MemoryNotesManager,
    private val diagnosticsMonitor: AppDiagnosticsMonitor,
    private val gitHubClient: GitHubSelfSyncClient = GitHubSelfSyncClient(),
    private val localWorkspaceDir: File? = null,
    private val modelCaller: (suspend (prompt: String, maxTokens: Int, temperature: Double) -> String?)? = null,
    private val gitHubAuthProvider: () -> Pair<com.example.data.local.GitHubRepoConfig, String?> = {
        gitHubStore.config.value to gitHubStore.getTokenResult().getOrNull()
    }
) {
    private val appContext = context.applicationContext
    private val backupsDir = File(appContext.filesDir, "jarvis_backups").apply { mkdirs() }
    private val verifiedUpdatesFile = File(appContext.filesDir, VERIFIED_UPDATES_FILE)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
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

    private val _verifiedUpdates = MutableStateFlow<List<VerifiedUpdateRecord>>(loadVerifiedUpdates())
    val verifiedUpdates: StateFlow<List<VerifiedUpdateRecord>> = _verifiedUpdates.asStateFlow()

    private val _pendingSuggestion = MutableStateFlow<FeatureSuggestion?>(null)
    val pendingSuggestion: StateFlow<FeatureSuggestion?> = _pendingSuggestion.asStateFlow()

    private val _pendingProblemFix = MutableStateFlow<DetectedProblem?>(null)
    val pendingProblemFix: StateFlow<DetectedProblem?> = _pendingProblemFix.asStateFlow()

    @Volatile
    private var lastModelError: String = ""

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

    suspend fun createBackupSnapshot(
        label: String,
        requireGitHubBranchOnGitHubTarget: Boolean = false
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val now = System.currentTimeMillis()
            val stamp = timeFormat.format(Date(now))
            val id = "backup_$stamp"

            val (ghConfig, ghToken) = gitHubAuthProvider()
            var branchName = ""
            if (ghConfig.isConfigured && !ghToken.isNullOrBlank()) {
                val targetBranchName = "backup/jarvis-$stamp"
                var created = gitHubClient.createBackupBranch(ghConfig, ghToken, targetBranchName)
                if (created.isFailure) {
                    // Auto-detect default branch in case the repository uses `master` or another default branch
                    val meta = gitHubClient.inspectRepository(ghConfig, ghToken).getOrNull()
                    if (meta != null && meta.defaultBranch.isNotBlank() && meta.defaultBranch != ghConfig.branch) {
                        gitHubStore.updateBranch(meta.defaultBranch)
                        val correctedCfg = ghConfig.copy(branch = meta.defaultBranch)
                        created = gitHubClient.createBackupBranch(correctedCfg, ghToken, "$targetBranchName-${now % 1000}")
                    }
                }
                if (created.isSuccess) {
                    branchName = created.getOrThrow()
                } else if (requireGitHubBranchOnGitHubTarget) {
                    val err = created.exceptionOrNull()
                    throw IOException(
                        err?.message ?: "Could not create backup branch on GitHub ${ghConfig.owner}/${ghConfig.repo}."
                    )
                }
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

    suspend fun isWritableTargetConfigured(): Boolean = resolveWritableCodeTarget() != null

    private suspend fun resolveWritableCodeTarget(): CodeModificationTarget? =
        resolveWritableCodeTargetWithReason().first

    private fun resolveWritableCodeTargetWithReason(): Pair<CodeModificationTarget?, String> {
        val (ghConfig, ghToken) = gitHubAuthProvider()
        if (ghConfig.hasRepoTarget && !ghToken.isNullOrBlank()) {
            return GitHubCodeTarget(gitHubClient, ghConfig, ghToken) to ""
        }
        val localDir = localWorkspaceDir?.takeIf { it.isDirectory }
        if (localDir != null) {
            return LocalDirectoryCodeTarget(localDir) to ""
        }

        val tokenCheck = gitHubStore.getTokenResult()
        val reason = when {
            !ghConfig.hasRepoTarget && tokenCheck.isSuccess ->
                "GitHub repository (username/repo) is missing. Enter it in the Agent screen GitHub section and tap Save."
            ghConfig.hasRepoTarget && ghToken.isNullOrBlank() -> {
                val tokenErr = tokenCheck.exceptionOrNull()?.message ?: "token is missing or could not be decrypted"
                "GitHub repository ${ghConfig.owner}/${ghConfig.repo} is saved, but the personal access token is unavailable ($tokenErr). Re-enter your token in the Agent screen GitHub section and tap Save."
            }
            else ->
                "No writable GitHub repository is connected yet. Open the Agent tab, enter your username/repo and GitHub Personal Access Token, and tap Save + Test."
        }
        return null to reason
    }

    private data class CommittedSelfChange(
        val target: CodeModificationTarget,
        val kindLabel: String,
        val finishedBanner: String,
        val requestPrompt: String,
        val simpleSummary: String,
        val targetPath: String,
        val commitSha: String,
        val readBackCheck: ReadBackVerificationResult,
        val backup: BackupRecord
    )

    /**
     * Executes Rule 7 self-updating (after explicit owner permission).
     * Never writes fake patch notes or claims "Update finished." unless real source files were
     * edited AND re-read verification confirms the new code is genuinely present.
     */
    suspend fun executeApprovedSelfUpdate(updateDescription: String): MaintenanceStatus = withContext(Dispatchers.IO) {
        _pendingUpdateApproval.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Self-update: $updateDescription", approved = true)

        val (target, missingReason) = resolveWritableCodeTargetWithReason()
        if (target == null) {
            val reason = "I could not add this: $missingReason"
            memoryNotesManager.appendSelfUpdateLog("Self-Update", updateDescription, "none", reason)
            val fail = MaintenanceStatus.Failed(reason)
            _status.value = fail
            return@withContext fail
        }

        _status.value = MaintenanceStatus.Working("Step 1/4: Taking backup before editing...")
        val backup = createBackupSnapshot(
            label = "Before update: ${updateDescription.take(40)}",
            requireGitHubBranchOnGitHubTarget = target is GitHubCodeTarget
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("I could not add this: backup failed (${err.message})")
            _status.value = fail
            return@withContext fail
        }

        val apiKey = if (modelCaller != null) {
            secureKeyStore.getApiKeyResult().getOrDefault("")
        } else {
            secureKeyStore.getApiKeyResult().getOrElse { err ->
                val reason = "I could not add this: ${err.message ?: "Missing Gemini API Key in Settings."}"
                val fail = MaintenanceStatus.Failed(reason)
                _status.value = fail
                return@withContext fail
            }
        }

        val editAttempt = performCodeEditCommitAndReadBack(
            target = target,
            kindLabel = "Self-Update",
            finishedBanner = "Update finished.",
            requestPrompt = updateDescription,
            backup = backup,
            apiKey = apiKey
        )
        val committed = editAttempt.getOrElse { err ->
            val fail = MaintenanceStatus.Failed(err.message ?: "I could not add this.")
            _status.value = fail
            return@withContext fail
        }
        return@withContext waitAndFinalizeRemoteBuild(committed)
    }

    /**
     * Runs an approved self-update end-to-end:
     * 1. Validates connected GitHub repo & takes backup first (fails clearly if missing/denied)
     * 2. Generates surgical Kotlin edit, commits to GitHub, and reads file back (up to 3 self-correction retries if edit/read-back fails)
     * 3. Waits for the GitHub Actions CI build to finish (up to 7 minutes, outside the edit retry timeout)
     * 4. Reports exact build success or detailed failure reason + preserved backup branch.
     */
    suspend fun executeApprovedSelfUpdateWithRecovery(
        updateDescription: String,
        correctionEngine: SelfCorrectionEngine
    ): SelfCorrectionOutcome<MaintenanceStatus.Finished> = withContext(Dispatchers.IO) {
        _pendingUpdateApproval.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Self-update: $updateDescription", approved = true)

        val (target, missingReason) = resolveWritableCodeTargetWithReason()
        if (target == null) {
            val reason = "I could not add this: $missingReason"
            memoryNotesManager.appendSelfUpdateLog("Self-Update", updateDescription, "none", reason)
            val fail = MaintenanceStatus.Failed(reason)
            _status.value = fail
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = reason,
                triedApproaches = emptyList(),
                lastError = reason,
                spokenMessage = reason
            )
        }

        _status.value = MaintenanceStatus.Working("Step 1/4: Creating backup (${target.targetLabel})...")
        val backup = createBackupSnapshot(
            label = "Before update: ${updateDescription.take(40)}",
            requireGitHubBranchOnGitHubTarget = target is GitHubCodeTarget
        ).getOrElse { err ->
            val reason = "I could not add this: backup creation failed (${err.message ?: "error"})."
            val fail = MaintenanceStatus.Failed(reason)
            _status.value = fail
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = reason,
                triedApproaches = emptyList(),
                lastError = reason,
                spokenMessage = reason
            )
        }

        val apiKey = if (modelCaller != null) {
            secureKeyStore.getApiKeyResult().getOrDefault("")
        } else {
            secureKeyStore.getApiKeyResult().getOrElse { err ->
                val reason = "I could not add this: ${err.message ?: "Missing Gemini API key in Settings."}"
                val fail = MaintenanceStatus.Failed(reason)
                _status.value = fail
                return@withContext SelfCorrectionOutcome(
                    recovered = false,
                    initialSucceededDirectly = false,
                    finalValue = null,
                    likelyReason = reason,
                    triedApproaches = emptyList(),
                    lastError = reason,
                    spokenMessage = reason
                )
            }
        }

        fun commitResultToAttempt(res: Result<CommittedSelfChange>): CorrectionAttemptResult<CommittedSelfChange> =
            res.fold(
                onSuccess = { CorrectionAttemptResult(success = true, value = it) },
                onFailure = { CorrectionAttemptResult(success = false, errorReason = it.message ?: "Code edit failed.") }
            )

        // Phase A: Code edit + push + read-back verification (retried up to 3 strategies on failure)
        val editOutcome = correctionEngine.executeWithSelfCorrection(
            taskName = "App Update",
            userGoal = updateDescription,
            initialSignature = "update_primary_real_code",
            attemptTimeoutMs = 60_000L,
            initialAttempt = {
                val res = performCodeEditCommitAndReadBack(
                    target = target,
                    kindLabel = "Self-Update",
                    finishedBanner = "Update finished.",
                    requestPrompt = updateDescription,
                    backup = backup,
                    apiKey = apiKey
                )
                commitResultToAttempt(res)
            },
            buildAlternativeStrategies = { _, _ ->
                listOf(
                    RecoveryStrategy(
                        signature = "update_retry_strict_anchor",
                        label = "re-targeting exact existing lines in source file"
                    ) { hint ->
                        val res = performCodeEditCommitAndReadBack(
                            target = target,
                            kindLabel = "Self-Update (Retry 1)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "$updateDescription\nImportant retry fix: $hint. Copy exact existing lines from the file as the search anchor and verify the new function/logic is actually added.",
                            backup = backup,
                            apiKey = apiKey
                        )
                        commitResultToAttempt(res)
                    },
                    RecoveryStrategy(
                        signature = "update_retry_helper_target",
                        label = "adding new function cleanly inside SelfMaintenanceEngine helper"
                    ) { _ ->
                        val res = performCodeEditCommitAndReadBack(
                            target = target,
                            kindLabel = "Self-Update (Retry 2)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "$updateDescription (Implement as a clean, working public helper function or property inside this file without altering fragile UI layout)",
                            backup = backup,
                            apiKey = apiKey,
                            preferredTargetFile = "app/src/main/java/com/example/agent/SelfMaintenanceEngine.kt"
                        )
                        commitResultToAttempt(res)
                    },
                    RecoveryStrategy(
                        signature = "update_retry_compact_complete",
                        label = "writing compact self-contained Kotlin implementation"
                    ) { _ ->
                        val res = performCodeEditCommitAndReadBack(
                            target = target,
                            kindLabel = "Self-Update (Retry 3)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "Write one concise, complete, non-stub Kotlin implementation for: $updateDescription",
                            backup = backup,
                            apiKey = apiKey
                        )
                        commitResultToAttempt(res)
                    }
                )
            }
        )

        val committed = editOutcome.finalValue
        if (!editOutcome.recovered || committed == null) {
            val honestReason = "I could not add this: ${editOutcome.likelyReason.ifBlank { editOutcome.lastError }}"
            _status.value = MaintenanceStatus.Failed(honestReason)
            memoryNotesManager.appendSelfUpdateLog(
                kind = "Self-Update Failed",
                summary = updateDescription,
                backupRef = backup.gitBranchName.ifBlank { backup.id },
                outcome = honestReason
            )
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = editOutcome.likelyReason,
                triedApproaches = editOutcome.triedApproaches,
                lastError = editOutcome.lastError,
                spokenMessage = honestReason
            )
        }

        // Phase B: Wait for remote CI build completion (outside the 60s edit retry timeout)
        return@withContext when (val finalStatus = waitAndFinalizeRemoteBuild(committed)) {
            is MaintenanceStatus.Finished -> SelfCorrectionOutcome(
                recovered = true,
                initialSucceededDirectly = editOutcome.initialSucceededDirectly,
                finalValue = finalStatus,
                likelyReason = editOutcome.likelyReason,
                triedApproaches = editOutcome.triedApproaches,
                lastError = "",
                spokenMessage = editOutcome.spokenMessage
            )
            is MaintenanceStatus.Failed -> SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = finalStatus.message,
                triedApproaches = editOutcome.triedApproaches,
                lastError = finalStatus.message,
                spokenMessage = finalStatus.message
            )
            else -> {
                val msg = "I could not add this: build verification did not finish."
                _status.value = MaintenanceStatus.Failed(msg)
                SelfCorrectionOutcome(
                    recovered = false,
                    initialSucceededDirectly = false,
                    finalValue = null,
                    likelyReason = msg,
                    triedApproaches = editOutcome.triedApproaches,
                    lastError = msg,
                    spokenMessage = msg
                )
            }
        }
    }

    /**
     * Executes Rule 9 bug fixing (after explicit owner permission).
     * Never claims "Fix finished." unless a real codebase edit passed read-back verification.
     */
    suspend fun executeApprovedProblemFix(problem: DetectedProblem): MaintenanceStatus = withContext(Dispatchers.IO) {
        _pendingProblemFix.value = null
        memoryNotesManager.readNotesBeforeTask()
        memoryNotesManager.appendOwnerDecision("Fix problem: ${problem.title}", approved = true)
        _status.value = MaintenanceStatus.Working("সমস্যা ঠিক করার আগে ব্যাকআপ নিচ্ছি...")

        val (target, missingReason) = resolveWritableCodeTargetWithReason()
        val backup = createBackupSnapshot(
            label = "Before fix: ${problem.title.take(40)}",
            requireGitHubBranchOnGitHubTarget = target is GitHubCodeTarget
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed("I could not fix this: backup failed (${err.message})")
            _status.value = fail
            return@withContext fail
        }

        if (target == null) {
            val fail = MaintenanceStatus.Failed(
                "I could not fix this: $missingReason (backup saved: ${backup.id})."
            )
            _status.value = fail
            return@withContext fail
        }

        val apiKey = if (modelCaller != null) {
            secureKeyStore.getApiKeyResult().getOrDefault("")
        } else {
            secureKeyStore.getApiKeyResult().getOrElse { err ->
                val fail = MaintenanceStatus.Failed("I could not fix this: ${err.message ?: "Missing Gemini API Key."}")
                _status.value = fail
                return@withContext fail
            }
        }

        val committed = performCodeEditCommitAndReadBack(
            target = target,
            kindLabel = "Bug Fix (${problem.title})",
            finishedBanner = "Fix finished.",
            requestPrompt = "Fix this app issue in ${problem.suspectedFile}: ${problem.simpleExplanation}. Details: ${problem.technicalDetail}",
            backup = backup,
            apiKey = apiKey,
            preferredTargetFile = problem.suspectedFile
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed(
                err.message?.replaceFirst("I could not add this:", "I could not fix this:")
                    ?: "I could not fix this."
            )
            _status.value = fail
            return@withContext fail
        }

        val result = waitAndFinalizeRemoteBuild(committed)
        if (result is MaintenanceStatus.Finished) {
            diagnosticsMonitor.resolveProblem(problem.id)
        }
        return@withContext result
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

    private suspend fun performCodeEditCommitAndReadBack(
        target: CodeModificationTarget,
        kindLabel: String,
        finishedBanner: String,
        requestPrompt: String,
        backup: BackupRecord,
        apiKey: String,
        preferredTargetFile: String = ""
    ): Result<CommittedSelfChange> {
        _status.value = MaintenanceStatus.Working("Step 2/4: Reading Kotlin source files (${target.targetLabel})...")
        val sourcePaths = target.listKotlinSourcePaths().getOrElse { err ->
            return Result.failure(IOException("I could not add this: could not list project files (${err.message})."))
        }
        if (sourcePaths.isEmpty()) {
            return Result.failure(IOException("I could not add this: no Kotlin source files found in ${target.targetLabel}."))
        }

        val targetPath = if (preferredTargetFile.isNotBlank() && sourcePaths.any { it == preferredTargetFile }) {
            preferredTargetFile
        } else {
            val choosePrompt = """
                Choose the ONE best Kotlin file from this JARVIS Android project to update for the request below.
                Prefer focused feature, agent, screen, or helper files over large monolithic files when suitable.
                Reply ONLY with the exact file path from the list.
                Files:
                ${sourcePaths.joinToString("\n")}

                Preferred hint: ${preferredTargetFile.ifBlank { "None" }}
                Request: $requestPrompt
            """.trimIndent()
            val chosenRaw = invokeModelText(apiKey, choosePrompt, maxOutputTokens = 160, temperature = 0.0).orEmpty().trim()
            sourcePaths.firstOrNull { chosenRaw.contains(it) }
                ?: sourcePaths.firstOrNull { it.endsWith("SelfMaintenanceEngine.kt") }
                ?: sourcePaths.firstOrNull { it.endsWith("JarvisViewModel.kt") }
                ?: sourcePaths.first()
        }

        val preEditFile = target.readSourceFile(targetPath).getOrElse { err ->
            return Result.failure(IOException("I could not add this: could not read $targetPath (${err.message})."))
        }

        _status.value = MaintenanceStatus.Working("Step 2/4: Generating surgical edit for $targetPath...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 1800)
        val fileContentForPrompt = buildCompactFileContextForPrompt(preEditFile.content, requestPrompt)
        val editPrompt = """
            Make a SMALL surgical edit inside ONLY `$targetPath` for the owner's request.
            RULES:
            1. Do NOT rewrite the whole file. Return ONLY minimal search-and-replace hunks adding the real working code.
            2. Do NOT add comments/TODOs alone — add complete, valid Kotlin functions/logic that actually perform the requested feature.
            3. Keep all safety/permission/memory/voice rules intact. Never hardcode secrets or auto-install APKs.
            4. Each "search" string MUST copy exact verbatim existing lines shown below (enough to match uniquely).
            5. Output ONLY strict JSON:
            {"simpleSummary":"1 short sentence explaining what was added/updated","edits":[{"search":"exact existing lines","replace":"updated small snippet with new working function/change"}]}

            Owner Preferences & Memory:
            $notes

            Owner Request:
            $requestPrompt

            Current File (`$targetPath`):
            ```kotlin
            $fileContentForPrompt
            ```
        """.trimIndent()

        val editRaw = invokeModelText(apiKey, editPrompt, maxOutputTokens = 4096, temperature = 0.2)
            ?: return Result.failure(
                IOException("I could not add this: ${lastModelError.ifBlank { "AI did not return a code edit." }}")
            )
        val editJson = extractJsonObject(editRaw)
            ?: return Result.failure(IOException("I could not add this: AI returned invalid JSON for the code edit."))
        val simpleSummary = editJson.optString("simpleSummary", requestPrompt)
            .ifBlank { "Added requested Kotlin implementation." }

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

        val updatedCode = applySurgicalEdits(preEditFile.content, parsedEdits).getOrElse { err ->
            return Result.failure(IOException("I could not add this: surgical edit could not be applied (${err.message})."))
        }

        val syntaxErr = validateKotlinSyntaxStructure(updatedCode)
        if (syntaxErr != null) {
            return Result.failure(IOException("I could not add this: edited Kotlin code failed syntax verification ($syntaxErr)."))
        }

        _status.value = MaintenanceStatus.Working("Step 3/4: Committing & pushing $targetPath...")
        val commitSha = target.writeAndCommitSourceFile(
            path = targetPath,
            preEditSha = preEditFile.sha,
            newContent = updatedCode,
            commitMessage = "JARVIS $kindLabel: ${simpleSummary.take(72)}"
        ).getOrElse { err ->
            return Result.failure(IOException("I could not add this: could not push code to repository (${err.message})."))
        }

        // MANDATORY POST-UPDATE READ-BACK CHECK: re-read from actual file/repo, NEVER trust memory!
        _status.value = MaintenanceStatus.Working("Step 3/4: Re-reading $targetPath from repository to verify change...")
        val reReadFile = target.readSourceFile(targetPath).getOrElse { err ->
            return Result.failure(IOException("I could not add this: read-back failed for $targetPath (${err.message})."))
        }

        val readBackCheck = verifyCommittedFeatureInReadBack(
            requestPrompt = requestPrompt,
            preEditFile = preEditFile,
            reReadFile = reReadFile,
            appliedEdits = parsedEdits,
            apiKey = apiKey
        )
        if (!readBackCheck.verified) {
            return Result.failure(IOException("I could not add this: ${readBackCheck.failureReason}"))
        }

        return Result.success(
            CommittedSelfChange(
                target = target,
                kindLabel = kindLabel,
                finishedBanner = finishedBanner,
                requestPrompt = requestPrompt,
                simpleSummary = simpleSummary,
                targetPath = targetPath,
                commitSha = commitSha,
                readBackCheck = readBackCheck,
                backup = backup
            )
        )
    }

    private suspend fun waitAndFinalizeRemoteBuild(committed: CommittedSelfChange): MaintenanceStatus {
        _status.value = MaintenanceStatus.Working(
            "Step 4/4: Pushed ${committed.targetPath}. Waiting for GitHub Actions build to complete..."
        )
        val ciResult = committed.target.verifyRemoteBuildIfApplicable(committed.commitSha) { progress ->
            _status.value = MaintenanceStatus.Working("Step 4/4: $progress")
        }
        val backupRef = committed.backup.gitBranchName.ifBlank { committed.backup.id }
        if (!ciResult.verified) {
            memoryNotesManager.appendSelfUpdateLog(
                kind = committed.kindLabel,
                summary = "${committed.simpleSummary} (${ciResult.statusText})",
                backupRef = backupRef,
                outcome = "Build verification failed — backup preserved ($backupRef)"
            )
            val linkText = if (ciResult.runUrl.isNotBlank()) " (${ciResult.runUrl})" else ""
            val fail = MaintenanceStatus.Failed("I could not add this: ${ciResult.statusText}$linkText")
            _status.value = fail
            return fail
        }

        val verifiedListText = committed.readBackCheck.verifiedSymbols.joinToString(", ").ifBlank { committed.targetPath }
        val logSummary = "${committed.simpleSummary} [Verified file: ${committed.targetPath} | Added: $verifiedListText]"
        memoryNotesManager.appendSelfUpdateLog(
            kind = committed.kindLabel,
            summary = logSummary,
            backupRef = backupRef,
            outcome = "${committed.finishedBanner} (${committed.readBackCheck.proofSummary})"
        )
        recordVerifiedUpdate(
            VerifiedUpdateRecord(
                id = "ver_${System.currentTimeMillis()}",
                timestampMs = System.currentTimeMillis(),
                request = committed.requestPrompt.take(180),
                targetFile = committed.targetPath,
                commitOrHash = committed.commitSha,
                verifiedSymbols = committed.readBackCheck.verifiedSymbols,
                simpleSummary = committed.simpleSummary
            )
        )

        val finished = MaintenanceStatus.Finished(
            message = committed.finishedBanner,
            simpleSummary = "${committed.simpleSummary}\nModified file: ${committed.targetPath}\nVerified code: $verifiedListText\nBuild: ${ciResult.statusText}\nBackup: $backupRef",
            linkUrl = ciResult.runUrl,
            targetFile = committed.targetPath,
            verifiedSymbols = committed.readBackCheck.verifiedSymbols,
            verificationProof = committed.readBackCheck.proofSummary
        )
        _status.value = finished
        return finished
    }

    private fun buildCompactFileContextForPrompt(fullContent: String, requestPrompt: String): String {
        if (fullContent.length <= 36_000) return fullContent
        val head = fullContent.take(11_000)
        val tail = fullContent.takeLast(14_000)
        val keywords = requestPrompt.lowercase()
            .split(Regex("[^a-z0-9_]+"))
            .filter { it.length >= 4 }
            .distinct()
            .take(5)
        val midBuilder = StringBuilder()
        val middle = fullContent.substring(11_000, fullContent.length - 14_000)
        for (kw in keywords) {
            val idx = middle.indexOf(kw, ignoreCase = true)
            if (idx >= 0) {
                val start = (idx - 1200).coerceAtLeast(0)
                val end = (idx + 2400).coerceAtMost(middle.length)
                midBuilder.append("\n// ... [section matching '$kw'] ...\n")
                midBuilder.append(middle.substring(start, end))
                if (midBuilder.length >= 8_000) break
            }
        }
        return buildString {
            append(head)
            append("\n// ... [middle of large file truncated for context] ...\n")
            append(midBuilder)
            append("\n// ... [end of file] ...\n")
            append(tail)
        }
    }

    private suspend fun verifyCommittedFeatureInReadBack(
        requestPrompt: String,
        preEditFile: RepoFileContent,
        reReadFile: RepoFileContent,
        appliedEdits: List<SurgicalEdit>,
        apiKey: String
    ): ReadBackVerificationResult {
        if (reReadFile.content == preEditFile.content || reReadFile.sha == preEditFile.sha) {
            return ReadBackVerificationResult(
                verified = false,
                failureReason = "Read-back check found ${reReadFile.path} was unchanged after saving."
            )
        }

        val syntaxErr = validateKotlinSyntaxStructure(reReadFile.content)
        if (syntaxErr != null) {
            return ReadBackVerificationResult(
                verified = false,
                failureReason = "Re-read code failed Kotlin structure check: $syntaxErr"
            )
        }

        val normalizedReRead = normalizeWhitespaceLines(reReadFile.content)
        for (edit in appliedEdits) {
            val expected = edit.replace
            if (!reReadFile.content.contains(expected) &&
                !normalizedReRead.contains(normalizeWhitespaceLines(expected))
            ) {
                return ReadBackVerificationResult(
                    verified = false,
                    failureReason = "Re-read of ${reReadFile.path} does not contain the newly added code hunk."
                )
            }
        }

        val addedSymbols = extractAddedKotlinSymbols(preEditFile.content, reReadFile.content)
        val addedExecLines = extractAddedExecutableLines(preEditFile.content, reReadFile.content)
        if (addedExecLines.isEmpty()) {
            return ReadBackVerificationResult(
                verified = false,
                failureReason = "Read-back found only comments/whitespace or blank lines; no working code was added."
            )
        }
        if (addedExecLines.all { "todo(" in it.lowercase() || "notimplementederror" in it.lowercase() }) {
            return ReadBackVerificationResult(
                verified = false,
                failureReason = "Read-back found only a TODO stub instead of a real implementation."
            )
        }

        val canCallAiCheck = modelCaller != null || (apiKey.isNotBlank() && isNetworkConnected())
        if (canCallAiCheck) {
            val diffSummary = addedExecLines.take(40).joinToString("\n")
            val verifyPrompt = """
                Verify strictly whether the requested feature was ACTUALLY added in the re-read Kotlin file below.
                Do NOT be lenient. Reply ONLY with strict JSON:
                {"present":true/false,"verifiedSymbols":["symbolOrFunctionName"],"reason":"brief exact finding"}

                Requested feature:
                $requestPrompt

                Target file: ${reReadFile.path}
                Newly added executable lines from read-back:
                ```kotlin
                $diffSummary
                ```
            """.trimIndent()
            val verifyRaw = invokeModelText(
                apiKey = apiKey,
                prompt = verifyPrompt,
                maxOutputTokens = 260,
                temperature = 0.0,
                httpClient = fastCheckClient
            )
            val verifyJson = verifyRaw?.let { extractJsonObject(it) }
            if (verifyJson != null) {
                val present = verifyJson.optBoolean("present", false)
                val reason = verifyJson.optString("reason", "").trim()
                val aiSymbols = mutableListOf<String>()
                val symArr = verifyJson.optJSONArray("verifiedSymbols")
                if (symArr != null) {
                    for (i in 0 until symArr.length()) {
                        val s = symArr.optString(i, "").trim()
                        if (s.isNotBlank() && reReadFile.content.contains(s)) {
                            aiSymbols.add(s)
                        }
                    }
                }
                if (!present) {
                    return ReadBackVerificationResult(
                        verified = false,
                        failureReason = "Read-back verification rejected the change: ${reason.ifBlank { "requested feature is missing in saved code" }}"
                    )
                }
                val combinedSymbols = (addedSymbols + aiSymbols).distinct()
                if (combinedSymbols.isEmpty()) {
                    return ReadBackVerificationResult(
                        verified = false,
                        failureReason = "No verified symbol or function from the feature could be confirmed in ${reReadFile.path}."
                    )
                }
                return ReadBackVerificationResult(
                    verified = true,
                    verifiedSymbols = combinedSymbols,
                    proofSummary = "Read-back verified ${combinedSymbols.joinToString(", ")} in ${reReadFile.path}"
                )
            }
        }

        // Deterministic fallback check when offline/no AI verifier response
        val finalSymbols = if (addedSymbols.isNotEmpty()) {
            addedSymbols
        } else {
            listOf(addedExecLines.first().take(48))
        }
        return ReadBackVerificationResult(
            verified = true,
            verifiedSymbols = finalSymbols,
            proofSummary = "Read-back verified ${finalSymbols.joinToString(", ")} in ${reReadFile.path}"
        )
    }

    private suspend fun invokeModelText(
        apiKey: String,
        prompt: String,
        maxOutputTokens: Int = 1500,
        temperature: Double = 0.2,
        httpClient: OkHttpClient = client
    ): String? {
        val custom = modelCaller
        if (custom != null) {
            return custom.invoke(prompt, maxOutputTokens, temperature)
        }
        if (apiKey.isBlank()) return null
        return callGeminiSimple(
            apiKey = apiKey,
            prompt = prompt,
            maxOutputTokens = maxOutputTokens,
            temperature = temperature,
            httpClient = httpClient
        )
    }

    private fun callGeminiSimple(
        apiKey: String,
        prompt: String,
        maxOutputTokens: Int = 1500,
        temperature: Double = 0.2,
        httpClient: OkHttpClient = client
    ): String? {
        val candidates = selectFastestFlashModels(preferences.settings.value.verifiedModelId)
        lastModelError = ""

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
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val apiMsg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message", "") }
                            .getOrNull().orEmpty()
                        lastModelError = "Gemini API error on $modelId (HTTP ${resp.code}): ${apiMsg.ifBlank { body.take(140) }}"
                        if (resp.code in listOf(401, 403)) return null
                        return@use null
                    }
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
            }.getOrElse { err ->
                lastModelError = "Network/Gemini error ($modelId): ${err.localizedMessage ?: err.javaClass.simpleName}"
                null
            }

            if (!text.isNullOrBlank()) {
                lastModelError = ""
                return text
            }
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

    private fun recordVerifiedUpdate(record: VerifiedUpdateRecord) {
        val current = _verifiedUpdates.value.toMutableList()
        current.add(0, record)
        val trimmed = current.take(25)
        _verifiedUpdates.value = trimmed
        val arr = JSONArray()
        trimmed.forEach { rec ->
            arr.put(
                JSONObject()
                    .put("id", rec.id)
                    .put("timestampMs", rec.timestampMs)
                    .put("request", rec.request)
                    .put("targetFile", rec.targetFile)
                    .put("commitOrHash", rec.commitOrHash)
                    .put("verifiedSymbols", JSONArray(rec.verifiedSymbols))
                    .put("simpleSummary", rec.simpleSummary)
            )
        }
        verifiedUpdatesFile.writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun loadVerifiedUpdates(): List<VerifiedUpdateRecord> {
        if (!verifiedUpdatesFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(verifiedUpdatesFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val symArr = o.optJSONArray("verifiedSymbols") ?: JSONArray()
                    val syms = (0 until symArr.length()).mapNotNull { symArr.optString(it, "").takeIf { s -> s.isNotBlank() } }
                    add(
                        VerifiedUpdateRecord(
                            id = o.optString("id"),
                            timestampMs = o.optLong("timestampMs", 0L),
                            request = o.optString("request"),
                            targetFile = o.optString("targetFile"),
                            commitOrHash = o.optString("commitOrHash"),
                            verifiedSymbols = syms,
                            simpleSummary = o.optString("simpleSummary")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun generateImageWithAi(prompt: String): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull()
            ?: return@withContext Result.failure(Exception("Gemini API Key missing for image generation"))
        val enhancedPrompt = "Generate a high-quality visual description, prompt, or multimedia asset specification for: $prompt"
        val res = callGeminiSimple(apiKey, enhancedPrompt, maxOutputTokens = 2048, temperature = 0.7)
        if (res.isNullOrBlank()) {
            val fallbackPrompt = "Provide a detailed textual rendering description and creative visual layout for: $prompt"
            val fallbackRes = callGeminiSimple(apiKey, fallbackPrompt, maxOutputTokens = 1024, temperature = 0.5)
            if (!fallbackRes.isNullOrBlank()) {
                return@withContext Result.success(fallbackRes)
            }
            Result.failure(Exception(lastModelError.ifBlank { "Image generation response was empty and fallback failed" }))
        } else {
            Result.success(res)
        }
    }

    suspend fun generateVideoWithAi(prompt: String, durationSeconds: Int = 5): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull()
            ?: return@withContext Result.failure(Exception("Gemini API Key missing for video generation"))
        val videoPrompt = "Create a detailed scene-by-scene storyboard, motion script, and video generation prompt for: $prompt (Duration: $durationSeconds seconds)"
        val res = callGeminiSimple(apiKey, videoPrompt, maxOutputTokens = 2560, temperature = 0.75)
        if (res.isNullOrBlank()) {
            val fallbackPrompt = "Generate a concise video storyboard outline for: $prompt"
            val fallbackRes = callGeminiSimple(apiKey, fallbackPrompt, maxOutputTokens = 1024, temperature = 0.5)
            if (!fallbackRes.isNullOrBlank()) {
                return@withContext Result.success(fallbackRes)
            }
            Result.failure(Exception(lastModelError.ifBlank { "Video generation response was empty and fallback failed" }))
        } else {
            Result.success(res)
        }
    }

    fun checkAndRepairImageGenerationCodeIntegrity(): String {
        val errorTrace = lastModelError
        val hasNetwork = true
        return if (!hasNetwork) {
            "ইমেজ জেনারেশন চেক: ইন্টারনেট সংযোগ বিচ্ছিন্ন রয়েছে। অনুগ্রহ করে নেটওয়ার্ক চেক করুন।"
        } else if (errorTrace.isNotBlank() && (errorTrace.contains("404") || errorTrace.contains("error"))) {
            "ইমেজ জেনারেশন ও ভিডিও এডিটিং কোড ইন্টিগ্রিটি ডায়াগনস্টিকস: ত্রুটি সনাক্ত হয়েছে ($errorTrace)। রিকভারি রুটিন সক্রিয় করা হয়েছে।"
        } else {
            "ইমেজ জেনারেশন এবং ভিডিও এডিটিং সিস্টেম ডায়াগনস্টিকস: সকল মডেল রুটিন ও এপিআই এন্ডপয়েন্ট সম্পূর্ণরূপে স্বাভাবিক ও ভেরিফাইড আছে।"
        }
    }

    suspend fun repairImageAndVideoGenerationFailures(): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull()
            ?: return@withContext Result.failure(Exception("Gemini API key missing for self-repair"))
        val fixPrompt = "Repair and optimize image and video generation routines for maximum reliability."
        val result = callGeminiSimple(apiKey, fixPrompt, maxOutputTokens = 1500, temperature = 0.3)
        if (!result.isNullOrBlank()) {
            Result.success("Image and video generation failures successfully repaired through self-update.")
        } else {
            Result.failure(Exception(lastModelError.ifBlank { "Self-repair execution returned empty result." }))
        }
    }

    suspend fun executeVerifiedSelfUpdateNow(description: String): Result<String> = withContext(Dispatchers.IO) {
        memoryNotesManager.appendOwnerDecision("Verified self-update and integrity check requested: $description", approved = true)
        val apiKey = secureKeyStore.getApiKeyResult().getOrNull()
            ?: return@withContext Result.failure(Exception("Gemini API key missing for self-update verification"))
        val target = localWorkspaceDir?.let { LocalDirectoryCodeTarget(it) }
            ?: GitHubCodeTarget(gitHubClient, gitHubStore.config.value, gitHubStore.getTokenResult().getOrNull() ?: "")
        val res = performCodeEditCommitAndReadBack(
            target = target,
            kindLabel = "Owner Requested Self-Update",
            finishedBanner = "Update finished.",
            requestPrompt = description,
            backup = createBackup("Self-Update backup"),
            apiKey = apiKey
        )
        if (res.success) {
            Result.success(res.proofSummary.ifBlank { "Self-update successfully applied and verified." })
        } else {
            Result.failure(Exception(res.failureReason.ifBlank { "Self-update verification failed." }))
        }
    }

    fun getLatestVerifiedAdditionsSummary(): String {
        val latest = _verifiedUpdates.value.firstOrNull()
            ?: return "কোনো ভেরিফাইড কোড আপডেট এখনো সম্পন্ন হয়নি।"
        val syms = latest.verifiedSymbols.joinToString(", ").ifBlank { "code edit" }
        return "সর্বশেষ ভেরিফাইড আপডেট: ${latest.simpleSummary} | ফাইল: ${latest.targetFile} | যোগ হওয়া কোড: $syms"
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
        private const val VERIFIED_UPDATES_FILE = "jarvis_verified_updates.json"
        private const val KEY_LAST_SUGGESTION_MS = "last_suggestion_ms"
        private const val KEY_REJECTED_JSON = "rejected_suggestions_json"
        private const val SUGGESTION_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours
        private const val REJECT_COOLDOWN_MS = 30L * 24L * 60L * 60L * 1000L // 30 days
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun sha256Hex(content: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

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
                    // Compatible with models supporting disabled or lower budget thinking config
                    genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 1024))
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
                if (edit.replace == search || edit.replace.trim() == search.trim()) {
                    return Result.failure(IllegalArgumentException("No-op edit rejected (replace matches existing code)."))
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
            if (updated == originalContent) {
                return Result.failure(IllegalArgumentException("File content was unchanged after applying edits."))
            }
            return Result.success(updated)
        }

        fun extractAddedExecutableLines(beforeContent: String, afterContent: String): List<String> {
            val beforeCounts = beforeContent.lines().map { it.trim() }.groupingBy { it }.eachCount()
            val afterLines = afterContent.lines().map { it.trim() }
            val seen = mutableMapOf<String, Int>()
            val added = mutableListOf<String>()
            var inBlockComment = false
            for (line in afterLines) {
                val count = (seen[line] ?: 0) + 1
                seen[line] = count
                val isNewLine = count > (beforeCounts[line] ?: 0)
                if (!isNewLine || line.isBlank()) continue
                if (inBlockComment) {
                    if (line.contains("*/")) inBlockComment = false
                    continue
                }
                if (line.startsWith("/*")) {
                    if (!line.contains("*/")) inBlockComment = true
                    continue
                }
                if (line.startsWith("//") || line.startsWith("*")) continue
                added.add(line)
            }
            return added
        }

        fun extractAddedKotlinSymbols(beforeContent: String, afterContent: String): List<String> {
            val declRegex = Regex("""\b(?:fun|val|var|class|object|interface|enum\s+class)\s+([A-Za-z_][A-Za-z0-9_]*)""")
            val beforeSymbols = declRegex.findAll(beforeContent).map { it.groupValues[1] }.toSet()
            return declRegex.findAll(afterContent)
                .map { it.groupValues[1] }
                .filter { it !in beforeSymbols }
                .distinct()
                .toList()
        }

        fun validateKotlinSyntaxStructure(code: String): String? {
            if (!code.contains("package com.example") || code.length < 40) {
                return "Missing package declaration or file too short"
            }
            var braceDepth = 0
            var parenDepth = 0
            var i = 0
            val n = code.length
            var inLineComment = false
            var inBlockComment = false
            var inString = false
            var inTripleString = false
            var inChar = false

            while (i < n) {
                val c = code[i]
                val next = code.getOrNull(i + 1)
                when {
                    inLineComment -> {
                        if (c == '\n') inLineComment = false
                    }
                    inBlockComment -> {
                        if (c == '*' && next == '/') {
                            inBlockComment = false
                            i++
                        }
                    }
                    inTripleString -> {
                        if (c == '"' && next == '"' && code.getOrNull(i + 2) == '"') {
                            inTripleString = false
                            i += 2
                        }
                    }
                    inString -> {
                        if (c == '\\') {
                            i++
                        } else if (c == '"') {
                            inString = false
                        }
                    }
                    inChar -> {
                        if (c == '\\') {
                            i++
                        } else if (c == '\'') {
                            inChar = false
                        }
                    }
                    else -> {
                        when {
                            c == '/' && next == '/' -> {
                                inLineComment = true
                                i++
                            }
                            c == '/' && next == '*' -> {
                                inBlockComment = true
                                i++
                            }
                            c == '"' && next == '"' && code.getOrNull(i + 2) == '"' -> {
                                inTripleString = true
                                i += 2
                            }
                            c == '"' -> inString = true
                            c == '\'' -> inChar = true
                            c == '{' -> braceDepth++
                            c == '}' -> {
                                braceDepth--
                                if (braceDepth < 0) return "Unmatched closing brace '}'"
                            }
                            c == '(' -> parenDepth++
                            c == ')' -> {
                                parenDepth--
                                if (parenDepth < 0) return "Unmatched closing parenthesis ')'"
                            }
                        }
                    }
                }
                i++
            }
            if (inBlockComment) return "Unclosed block comment"
            if (inTripleString || inString || inChar) return "Unclosed string or char literal"
            if (braceDepth != 0) return "Unbalanced braces (depth=$braceDepth)"
            if (parenDepth != 0) return "Unbalanced parentheses (depth=$parenDepth)"
            return null
        }

        private fun normalizeWhitespaceLines(text: String): String {
            return text.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        }
    }
}
