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

enum class TwoStepApprovalStage {
    AWAITING_FIRST_YES,
    AWAITING_SECOND_YES
}

data class PendingUpdateRequest(
    val id: String,
    val description: String,
    val fromSuggestion: Boolean = false,
    val confirmationStep: TwoStepApprovalStage = TwoStepApprovalStage.AWAITING_FIRST_YES,
    val diagnosticSummaryBn: String = "",
    val rootCauseBriefBn: String = "",
    val targetProblem: DetectedProblem? = null
)

data class PendingProblemFixRequest(
    val problem: DetectedProblem,
    val confirmationStep: TwoStepApprovalStage = TwoStepApprovalStage.AWAITING_FIRST_YES,
    val rootCauseBriefBn: String = ""
)

sealed interface UpdatePermissionDecision {
    data class AskConfirmation(
        val step: TwoStepApprovalStage,
        val promptText: String,
        val request: PendingUpdateRequest
    ) : UpdatePermissionDecision
    data class ApprovedToRun(val request: PendingUpdateRequest) : UpdatePermissionDecision
    data class Cancelled(val message: String) : UpdatePermissionDecision
    data class AlreadyFixed(val message: String) : UpdatePermissionDecision
    data object NotHandled : UpdatePermissionDecision
}

sealed interface ProblemPermissionDecision {
    data class AskConfirmation(
        val step: TwoStepApprovalStage,
        val promptText: String,
        val request: PendingProblemFixRequest
    ) : ProblemPermissionDecision
    data class ApprovedToFix(val problem: DetectedProblem) : ProblemPermissionDecision
    data class Cancelled(val message: String) : ProblemPermissionDecision
    data class AlreadyFixed(val message: String) : ProblemPermissionDecision
    data object NotHandled : ProblemPermissionDecision
}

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
    val simpleSummary: String,
    val kind: String = "Self-Update",
    val problemFingerprint: String = "",
    val foundSummaryBn: String = "",
    val changedSummaryBn: String = "",
    val testedSummaryBn: String = "",
    val worked: Boolean = true,
    val backupRef: String = ""
) {
    fun formatBengaliReport(): String {
        val resultLine = if (worked) {
            "হ্যাঁ, টেস্ট পাস করেছে এবং সফলভাবে কাজ করেছে।"
        } else {
            "না, সমস্যা হওয়ায় আগের কাজের ব্যাকআপে স্বয়ংক্রিয়ভাবে রোলব্যাক করা হয়েছে।"
        }
        return buildString {
            append("আপডেট রিপোর্ট ($kind):\n")
            if (foundSummaryBn.isNotBlank()) append("• কী পাওয়া গেছে: ").append(foundSummaryBn).append("\n")
            append("• কী পরিবর্তন হয়েছে: ").append(changedSummaryBn.ifBlank { "$targetFile ($simpleSummary)" }).append("\n")
            append("• কী টেস্ট করা হয়েছে: ").append(testedSummaryBn.ifBlank { "আলাদা কপি ও কোড স্ট্রাকচার যাচাই" }).append("\n")
            append("• কাজ করেছে কি না: ").append(resultLine)
        }.trim()
    }
}

data class ReadBackVerificationResult(
    val verified: Boolean,
    val verifiedSymbols: List<String> = emptyList(),
    val failureReason: String = "",
    val proofSummary: String = ""
)

sealed interface StagingCompileResult {
    data object SupportedAndPassed : StagingCompileResult
    data class SupportedAndFailed(val errorDetail: String) : StagingCompileResult
    data object NotSupportedOnTarget : StagingCompileResult
}

interface CodeModificationTarget {
    val targetLabel: String
    suspend fun listKotlinSourcePaths(): Result<List<String>>
    suspend fun readSourceFile(path: String): Result<RepoFileContent>
    suspend fun captureHeadCommitSha(): Result<String>
    suspend fun verifyCompileOnStagingIfSupported(
        path: String,
        newContent: String,
        commitMessage: String,
        lastGoodSha: String,
        onProgress: (String) -> Unit = {}
    ): StagingCompileResult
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
    suspend fun rollbackAfterFailure(
        lastGoodSha: String,
        backupBranchName: String,
        modifiedPath: String,
        preEditContent: String,
        reason: String
    ): Result<String>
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

    override suspend fun captureHeadCommitSha(): Result<String> =
        gitHubClient.getBranchHeadShaResult(ghConfig, ghToken)

    override suspend fun verifyCompileOnStagingIfSupported(
        path: String,
        newContent: String,
        commitMessage: String,
        lastGoodSha: String,
        onProgress: (String) -> Unit
    ): StagingCompileResult {
        if (lastGoodSha.isBlank()) return StagingCompileResult.NotSupportedOnTarget
        if (!gitHubClient.checkWorkflowExists(ghConfig, ghToken, "build-apk.yml")) {
            return StagingCompileResult.NotSupportedOnTarget
        }

        val stageBranch = "jarvis-verify-${System.currentTimeMillis()}"
        val created = gitHubClient.createBranchFromSha(ghConfig, ghToken, stageBranch, lastGoodSha)
        if (created.isFailure) {
            return StagingCompileResult.NotSupportedOnTarget
        }

        try {
            val stageCfg = ghConfig.copy(branch = stageBranch)
            val stagePreFile = gitHubClient.fetchFileContent(stageCfg, ghToken, path).getOrElse {
                return StagingCompileResult.NotSupportedOnTarget
            }
            val stageCommitSha = gitHubClient.commitFileUpdate(
                config = stageCfg,
                token = ghToken,
                path = path,
                sha = stagePreFile.sha,
                newContent = newContent,
                commitMessage = "JARVIS Pre-Push Compile Check: ${commitMessage.take(60)}"
            ).getOrElse {
                return StagingCompileResult.NotSupportedOnTarget
            }

            val dispatchRes = gitHubClient.triggerWorkflowDispatch(
                config = ghConfig,
                token = ghToken,
                workflowFileName = "build-apk.yml",
                refBranch = stageBranch
            )
            if (dispatchRes.isFailure) {
                return StagingCompileResult.NotSupportedOnTarget
            }

            onProgress("Pre-push compile check started on temporary staging branch...")
            val stageCi = gitHubClient.waitForCiBuildVerification(
                config = stageCfg,
                token = ghToken,
                expectedCommitSha = stageCommitSha,
                maxWaitMs = 420_000L,
                pollIntervalMs = 5_000L,
                onProgress = { msg -> onProgress("Pre-push build check: $msg") }
            )
            return if (stageCi.verified && stageCi.buildPassed) {
                StagingCompileResult.SupportedAndPassed
            } else {
                StagingCompileResult.SupportedAndFailed(stageCi.statusText)
            }
        } finally {
            gitHubClient.deleteBranch(ghConfig, ghToken, stageBranch)
        }
    }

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

    override suspend fun rollbackAfterFailure(
        lastGoodSha: String,
        backupBranchName: String,
        modifiedPath: String,
        preEditContent: String,
        reason: String
    ): Result<String> {
        if (lastGoodSha.isNotBlank()) {
            val resetRes = gitHubClient.resetBranchToSha(
                config = ghConfig,
                token = ghToken,
                branchName = ghConfig.branch,
                targetSha = lastGoodSha,
                force = true
            )
            if (resetRes.isSuccess) {
                return Result.success("Rolled back ${ghConfig.branch} to last good commit ${lastGoodSha.take(7)}.")
            }
        }
        if (backupBranchName.isNotBlank()) {
            val restoreRes = gitHubClient.restoreFileFromBranch(
                config = ghConfig,
                token = ghToken,
                path = modifiedPath,
                backupBranch = backupBranchName,
                commitMessage = "JARVIS Auto-Rollback: ${reason.take(64)}"
            )
            if (restoreRes.isSuccess) {
                return Result.success("Restored $modifiedPath from backup branch $backupBranchName.")
            }
        }
        return Result.failure(IOException("Automatic rollback was blocked; backup remains at ${backupBranchName.ifBlank { lastGoodSha.take(7) }}."))
    }
}

private class LocalDirectoryCodeTarget(
    private val workspaceRoot: File,
    private val stagingSandboxRootDir: File = workspaceRoot.parentFile ?: workspaceRoot,
    private val stagingVerifier: (suspend (sandboxDir: File, modifiedRelPath: String) -> StagingCompileResult)? = null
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

    override suspend fun captureHeadCommitSha(): Result<String> = Result.success("local")

    /**
     * Copies the workspace into an isolated temporary directory first, applies the edit ONLY inside
     * the separate copy, runs static + cross-file regression + optional test runner checks on that copy,
     * and cleans up without touching live files if anything fails.
     */
    override suspend fun verifyCompileOnStagingIfSupported(
        path: String,
        newContent: String,
        commitMessage: String,
        lastGoodSha: String,
        onProgress: (String) -> Unit
    ): StagingCompileResult = withContext(Dispatchers.IO) {
        val sandboxDir = File(stagingSandboxRootDir, "jarvis_sandbox_copy_${System.currentTimeMillis()}")
        try {
            onProgress("আলাদা স্যান্ডবক্স কপি তৈরি করে টেস্ট করছি...")
            val baseRoot = workspaceRoot.canonicalFile
            val scanRoot = File(baseRoot, "app/src/main/java").takeIf { it.isDirectory } ?: baseRoot
            scanRoot.walkTopDown().forEach { src ->
                if (src.isFile && (src.extension == "kt" || src.extension == "kts" || src.extension == "xml")) {
                    val rel = src.canonicalFile.relativeTo(baseRoot).invariantSeparatorsPath
                    val dst = File(sandboxDir, rel)
                    dst.parentFile?.mkdirs()
                    src.copyTo(dst, overwrite = true)
                }
            }

            val cleanRel = path.trim().trimStart('/')
            val sandboxTarget = File(sandboxDir, cleanRel).canonicalFile
            if (!sandboxTarget.path.startsWith(sandboxDir.canonicalFile.path + File.separator)) {
                return@withContext StagingCompileResult.SupportedAndFailed("Invalid sandbox path: $path")
            }
            val originalContent = if (sandboxTarget.isFile) sandboxTarget.readText(Charsets.UTF_8) else ""
            sandboxTarget.parentFile?.mkdirs()
            sandboxTarget.writeText(newContent, Charsets.UTF_8)

            // 0. Mandatory pre-update safety, protected-path, corruption & delimiter validation
            val preValidation = PreUpdateValidator.validatePatch(
                relativePath = cleanRel,
                originalContent = originalContent,
                updatedContent = newContent
            )
            if (!preValidation.passed) {
                return@withContext StagingCompileResult.SupportedAndFailed(
                    "Pre-update validation blocked patch: ${preValidation.blockedReasons.joinToString("; ")}"
                )
            }

            // 1. Validate structure, duplicates & broken patterns on the isolated copy
            SelfMaintenanceEngine.validateKotlinCompilationSafety(originalContent, newContent)?.let { err ->
                return@withContext StagingCompileResult.SupportedAndFailed("Isolated copy syntax check failed: $err")
            }

            // 2. Cross-feature signature check across all Kotlin files in the isolated sandbox copy
            SelfMaintenanceEngine.validateCrossFeatureRegressionOnSandbox(
                sandboxRoot = sandboxDir,
                modifiedRelPath = cleanRel,
                originalContent = originalContent,
                updatedContent = newContent
            )?.let { crossErr ->
                return@withContext StagingCompileResult.SupportedAndFailed("Cross-feature regression check failed: $crossErr")
            }

            // 3. Optional external/unit sandbox test verifier
            stagingVerifier?.let { verifier ->
                val customResult = verifier(sandboxDir, cleanRel)
                if (customResult is StagingCompileResult.SupportedAndFailed) {
                    return@withContext customResult
                }
            }

            StagingCompileResult.SupportedAndPassed
        } catch (e: Exception) {
            StagingCompileResult.SupportedAndFailed(e.localizedMessage ?: "Sandbox copy test failed")
        } finally {
            runCatching { sandboxDir.deleteRecursively() }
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
            AtomicChecksumFileWriter.writeAtomicallyWithVerification(
                targetFile = file,
                content = newContent
            )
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

    override suspend fun rollbackAfterFailure(
        lastGoodSha: String,
        backupBranchName: String,
        modifiedPath: String,
        preEditContent: String,
        reason: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val file = resolveSafeFile(modifiedPath)
            AtomicChecksumFileWriter.writeAtomicallyWithVerification(
                targetFile = file,
                content = preEditContent
            )
            "Restored local file $modifiedPath to pre-edit state (checksum verified)."
        }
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
        val verificationProof: String = "",
        val bengaliReport: String = ""
    ) : MaintenanceStatus
    data class Failed(
        val message: String,
        val bengaliReport: String = ""
    ) : MaintenanceStatus
}

/**
 * Implements Owner Rules 7, 8, 9, and 10 with strengthened safety:
 * - Pre-update self-diagnosis (logs, crash reports, runtime errors, exact file/function/line, severity rank)
 * - Root-cause tracing and cross-feature impact reporting BEFORE changing code
 * - Isolated copy testing before touching the live app, plus working backup & automatic rollback
 * - Strict TWO-STEP confirmation ("ask twice, wait for clear yes both times") before any update/fix
 * - Simple Bengali update report + concise update history + learning/fixed-problem memory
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
    },
    private val learnedCodeRegistry: LearnedCodeRegistry = LearnedCodeRegistry(context),
    private val localSandboxVerifier: (suspend (sandboxDir: File, modifiedRelPath: String) -> StagingCompileResult)? = null
) {
    private val appContext = context.applicationContext
    private val backupsDir = File(appContext.filesDir, "jarvis_backups").apply { mkdirs() }
    private val sandboxParentDir = File(appContext.filesDir, "jarvis_staging").apply { mkdirs() }
    private val verifiedUpdatesFile = File(appContext.filesDir, VERIFIED_UPDATES_FILE)
    val safetyPolicy: SelfMaintenanceSafetyPolicy = SelfMaintenanceSafetyPolicy()
    val auditLog: MaintenanceAuditLog = MaintenanceAuditLog(
        File(appContext.filesDir, "jarvis_maintenance_audit.jsonl")
    )
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val timeFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun classifyAndMatchPattern(problem: DetectedProblem): ClassifiedError {
        val classified = ErrorClassifier.classify(problem, policy = safetyPolicy)
        auditLog.append(
            MaintenanceAuditEntry(
                id = "audit_${System.currentTimeMillis()}_${problem.id.take(12)}",
                timestampMs = System.currentTimeMillis(),
                eventType = if (classified.matchedPlaybook != null) {
                    AuditEventType.PATTERN_MATCHED
                } else {
                    AuditEventType.ERROR_DETECTED
                },
                targetFile = classified.suspectedModule,
                patternId = classified.matchedPlaybook?.id.orEmpty(),
                category = classified.category,
                validationPassed = true,
                testResult = "classification_confidence=${String.format(Locale.US, "%.2f", classified.confidence)}",
                preSha256 = "",
                postSha256 = "",
                diffSummary = problem.title,
                rolledBack = false,
                notes = classified.matchedPlaybook?.remediationSummary ?: problem.simpleExplanation
            )
        )
        return classified
    }

    fun evaluatePostPatchHealth(telemetry: PostPatchTelemetry): RollbackDecision {
        val decision = PostPatchHealthMonitor.evaluate(telemetry, policy = safetyPolicy)
        if (decision.shouldRollback) {
            auditLog.append(
                MaintenanceAuditEntry(
                    id = "audit_rb_${System.currentTimeMillis()}",
                    timestampMs = System.currentTimeMillis(),
                    eventType = AuditEventType.ROLLBACK_TRIGGERED,
                    targetFile = "",
                    patternId = "",
                    category = ErrorCategory.RUNTIME_EXCEPTION,
                    validationPassed = false,
                    testResult = "post_patch_health_failed",
                    preSha256 = "",
                    postSha256 = "",
                    diffSummary = "",
                    rolledBack = true,
                    notes = decision.reason
                )
            )
        }
        return decision
    }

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

    private val _pendingProblemApproval = MutableStateFlow<PendingProblemFixRequest?>(null)
    val pendingProblemApproval: StateFlow<PendingProblemFixRequest?> = _pendingProblemApproval.asStateFlow()

    @Volatile
    private var lastModelError: String = ""

    private val _pendingUpdateApproval = MutableStateFlow<PendingUpdateRequest?>(null)
    val pendingUpdateApproval: StateFlow<PendingUpdateRequest?> = _pendingUpdateApproval.asStateFlow()

    private val _lastPreUpdateDiagnosis = MutableStateFlow<PreUpdateDiagnosticReport?>(null)
    val lastPreUpdateDiagnosis: StateFlow<PreUpdateDiagnosticReport?> = _lastPreUpdateDiagnosis.asStateFlow()

    fun getFixedProblemFingerprints(): Set<String> {
        val fromRegistry = learnedCodeRegistry.getFixedFingerprints()
        val fromHistory = _verifiedUpdates.value
            .filter { it.worked && it.problemFingerprint.isNotBlank() }
            .map { it.problemFingerprint }
            .toSet()
        return fromRegistry + fromHistory
    }

    fun isProblemAlreadyFixed(problem: DetectedProblem): Boolean {
        val fp = problem.fingerprint.ifBlank {
            AppDiagnosticsMonitor.computeFingerprint(
                problem.title,
                problem.suspectedFile,
                problem.suspectedFunction,
                problem.suspectedLine
            )
        }
        return fp in getFixedProblemFingerprints()
    }

    fun queueUpdateForPermission(
        description: String,
        fromSuggestion: Boolean = false,
        diagnosticReport: PreUpdateDiagnosticReport? = null,
        targetProblem: DetectedProblem? = null
    ): PendingUpdateRequest {
        diagnosticReport?.let { _lastPreUpdateDiagnosis.value = it }
        val req = PendingUpdateRequest(
            id = "upd_${System.currentTimeMillis()}",
            description = description.trim(),
            fromSuggestion = fromSuggestion,
            confirmationStep = TwoStepApprovalStage.AWAITING_FIRST_YES,
            diagnosticSummaryBn = diagnosticReport?.summaryBn.orEmpty(),
            rootCauseBriefBn = diagnosticReport?.rootCauseBriefBn.orEmpty(),
            targetProblem = targetProblem
        )
        _pendingUpdateApproval.value = req
        return req
    }

    /**
     * Strict 2-step permission gate for all code updates/installs:
     * Step 1 ("yes") -> asks 2nd confirmation.
     * Step 2 ("yes") -> unlocks ApprovedToRun.
     * Any "no" cancels without modifying any code.
     */
    fun respondToPendingUpdatePermission(approved: Boolean): UpdatePermissionDecision {
        val cur = _pendingUpdateApproval.value ?: return UpdatePermissionDecision.NotHandled
        if (!approved) {
            _pendingUpdateApproval.value = null
            memoryNotesManager.appendOwnerDecision("Self-update: ${cur.description}", approved = false)
            return UpdatePermissionDecision.Cancelled("ঠিক আছে, আপনার স্পষ্ট অনুমতি ছাড়া কোনো কোড পরিবর্তন বা আপডেট করিনি।")
        }
        return when (cur.confirmationStep) {
            TwoStepApprovalStage.AWAITING_FIRST_YES -> {
                val step2 = cur.copy(confirmationStep = TwoStepApprovalStage.AWAITING_SECOND_YES)
                _pendingUpdateApproval.value = step2
                val impactLine = if (cur.rootCauseBriefBn.isNotBlank()) {
                    "\n\n${cur.rootCauseBriefBn}"
                } else ""
                UpdatePermissionDecision.AskConfirmation(
                    step = TwoStepApprovalStage.AWAITING_SECOND_YES,
                    promptText = "দ্বিতীয় ও চূড়ান্ত অনুমতি (২/২): \"${cur.description}\" পরিবর্তনের আগে ব্যাকআপ নেওয়া হবে, আলাদা কপিতে টেস্ট পাস করলে তবেই লাইভ কোডে যোগ হবে এবং নিজে ইনস্টল হবে না।$impactLine\n\nআপনি কি নিশ্চিতভাবে দ্বিতীয়বার \"Yes (হ্যাঁ)\" বলছেন?",
                    request = step2
                )
            }
            TwoStepApprovalStage.AWAITING_SECOND_YES -> {
                _pendingUpdateApproval.value = null
                UpdatePermissionDecision.ApprovedToRun(cur)
            }
        }
    }

    fun dismissPendingUpdate(declinedByOwner: Boolean) {
        val cur = _pendingUpdateApproval.value ?: return
        _pendingUpdateApproval.value = null
        if (declinedByOwner) {
            memoryNotesManager.appendOwnerDecision("Self-update: ${cur.description}", approved = false)
        }
    }

    fun queueProblemForPermission(problem: DetectedProblem): PendingProblemFixRequest {
        val existing = _pendingProblemApproval.value
        if (existing != null && existing.problem.id == problem.id) return existing
        val rootBrief = buildString {
            append("স্থান: ${problem.locationSummary()}\n")
            if (problem.rootCause.isNotBlank()) append("মূল কারণ: ${problem.rootCause}\n")
            if (problem.affectedFeatures.isNotEmpty()) {
                append("প্রভাবিত ফিচার: ${problem.affectedFeatures.joinToString(", ")}")
            }
        }.trim()
        val req = PendingProblemFixRequest(
            problem = problem,
            confirmationStep = TwoStepApprovalStage.AWAITING_FIRST_YES,
            rootCauseBriefBn = rootBrief
        )
        _pendingProblemFix.value = problem
        _pendingProblemApproval.value = req
        return req
    }

    fun respondToProblemFixPermission(approved: Boolean): ProblemPermissionDecision {
        val cur = _pendingProblemApproval.value ?: return ProblemPermissionDecision.NotHandled
        if (!approved) {
            _pendingProblemApproval.value = null
            _pendingProblemFix.value = null
            diagnosticsMonitor.resolveProblem(cur.problem.id, deleteCrashFile = false)
            memoryNotesManager.appendOwnerDecision("Fix problem (${cur.problem.title})", approved = false)
            return ProblemPermissionDecision.Cancelled("ঠিক আছে, আপনার অনুমতি ছাড়া সমস্যাটি ঠিক করার জন্য কোনো কোড পরিবর্তন করা হয়নি।")
        }
        if (isProblemAlreadyFixed(cur.problem)) {
            _pendingProblemApproval.value = null
            _pendingProblemFix.value = null
            diagnosticsMonitor.resolveProblem(cur.problem.id)
            return ProblemPermissionDecision.AlreadyFixed(
                "এই সমস্যাটি (\"${cur.problem.title}\") আগেই ঠিক করা হয়েছে এবং লার্নিং মেমরিতে সংরক্ষিত আছে—দ্বিতীয়বার পরিবর্তন করা হলো না।"
            )
        }
        return when (cur.confirmationStep) {
            TwoStepApprovalStage.AWAITING_FIRST_YES -> {
                val step2 = cur.copy(confirmationStep = TwoStepApprovalStage.AWAITING_SECOND_YES)
                _pendingProblemApproval.value = step2
                ProblemPermissionDecision.AskConfirmation(
                    step = TwoStepApprovalStage.AWAITING_SECOND_YES,
                    promptText = "দ্বিতীয় ও চূড়ান্ত অনুমতি (২/২): সমস্যা \"${cur.problem.title}\" ঠিক করতে আগে ব্যাকআপ ও আলাদা কপিতে টেস্ট করা হবে।\n${cur.rootCauseBriefBn}\n\nনিশ্চিত করতে দ্বিতীয়বার \"Yes (হ্যাঁ)\" বলুন।",
                    request = step2
                )
            }
            TwoStepApprovalStage.AWAITING_SECOND_YES -> {
                _pendingProblemApproval.value = null
                _pendingProblemFix.value = null
                ProblemPermissionDecision.ApprovedToFix(cur.problem)
            }
        }
    }

    fun clearPendingProblemFix() {
        _pendingProblemFix.value = null
        _pendingProblemApproval.value = null
    }

    fun declinePendingProblemFix() {
        val problem = _pendingProblemFix.value ?: _pendingProblemApproval.value?.problem ?: return
        _pendingProblemFix.value = null
        _pendingProblemApproval.value = null
        diagnosticsMonitor.resolveProblem(problem.id, deleteCrashFile = false)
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
            return LocalDirectoryCodeTarget(
                workspaceRoot = localDir,
                stagingSandboxRootDir = sandboxParentDir,
                stagingVerifier = localSandboxVerifier
            ) to ""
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

    private data class CandidateSelfEdit(
        val target: CodeModificationTarget,
        val kindLabel: String,
        val finishedBanner: String,
        val requestPrompt: String,
        val simpleSummary: String,
        val targetPath: String,
        val preEditFile: RepoFileContent,
        val updatedCode: String,
        val parsedEdits: List<SurgicalEdit>,
        val lastGoodSha: String,
        val backup: BackupRecord,
        val apiKey: String,
        val foundSummaryBn: String = "",
        val problemFingerprint: String = "",
        val fixedProblem: DetectedProblem? = null
    )

    private data class CommittedSelfChange(
        val target: CodeModificationTarget,
        val kindLabel: String,
        val finishedBanner: String,
        val requestPrompt: String,
        val simpleSummary: String,
        val targetPath: String,
        val preEditContent: String,
        val lastGoodSha: String,
        val commitSha: String,
        val readBackCheck: ReadBackVerificationResult,
        val backup: BackupRecord,
        val foundSummaryBn: String = "",
        val problemFingerprint: String = "",
        val fixedProblem: DetectedProblem? = null
    )

    /**
     * Executes Rule 7 self-updating (after explicit owner permission).
     * Verifies Kotlin syntax/compile safety BEFORE pushing to main, stages on temporary branch when supported,
     * and automatically rolls back to the last good commit / backup branch if a build fails.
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

        _status.value = MaintenanceStatus.Working("Step 1/5: Taking backup before editing...")
        val lastGoodSha = target.captureHeadCommitSha().getOrDefault("")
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

        val candidate = prepareAndValidateCandidateEdit(
            target = target,
            kindLabel = "Self-Update",
            finishedBanner = "Update finished.",
            requestPrompt = updateDescription,
            lastGoodSha = lastGoodSha,
            backup = backup,
            apiKey = apiKey
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed(err.message ?: "I could not add this.")
            _status.value = fail
            return@withContext fail
        }

        val committed = stageCompilePushAndReadBack(candidate).getOrElse { err ->
            val fail = MaintenanceStatus.Failed(err.message ?: "I could not add this.")
            _status.value = fail
            return@withContext fail
        }
        return@withContext waitAndFinalizeRemoteBuild(committed)
    }

    /**
     * Runs an approved self-update end-to-end safely:
     * 1. Validates connected GitHub repo, records last good commit SHA & creates backup branch first
     * 2. Generates surgical Kotlin edit & verifies static + duplicate + compiler audit BEFORE pushing (up to 3 recovery strategies)
     * 3. Runs pre-push GitHub Actions staging compile check when supported (aborts without touching main if broken)
     * 4. Pushes to main, verifies via read-back, waits for CI build (up to 7 min), and automatically rolls back to last good commit on failure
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

        _status.value = MaintenanceStatus.Working("Step 1/5: Creating backup (${target.targetLabel})...")
        val lastGoodSha = target.captureHeadCommitSha().getOrDefault("")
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

        fun candidateResultToAttempt(res: Result<CandidateSelfEdit>): CorrectionAttemptResult<CandidateSelfEdit> =
            res.fold(
                onSuccess = { CorrectionAttemptResult(success = true, value = it) },
                onFailure = { CorrectionAttemptResult(success = false, errorReason = it.message ?: "Code edit failed.") }
            )

        // Phase A: Generate & statically/compiler-validate candidate BEFORE any GitHub push
        val editOutcome = correctionEngine.executeWithSelfCorrection(
            taskName = "App Update",
            userGoal = updateDescription,
            initialSignature = "update_primary_real_code",
            attemptTimeoutMs = 90_000L,
            initialAttempt = {
                val res = prepareAndValidateCandidateEdit(
                    target = target,
                    kindLabel = "Self-Update",
                    finishedBanner = "Update finished.",
                    requestPrompt = updateDescription,
                    lastGoodSha = lastGoodSha,
                    backup = backup,
                    apiKey = apiKey
                )
                candidateResultToAttempt(res)
            },
            buildAlternativeStrategies = { _, _ ->
                listOf(
                    RecoveryStrategy(
                        signature = "update_retry_strict_anchor",
                        label = "re-targeting exact existing lines with compile check"
                    ) { hint ->
                        val res = prepareAndValidateCandidateEdit(
                            target = target,
                            kindLabel = "Self-Update (Retry 1)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "$updateDescription\nImportant compile/retry fix: $hint. Copy exact existing lines from the file, use only verified parameter names and types, and avoid duplicate functions.",
                            lastGoodSha = lastGoodSha,
                            backup = backup,
                            apiKey = apiKey
                        )
                        candidateResultToAttempt(res)
                    },
                    RecoveryStrategy(
                        signature = "update_retry_helper_target",
                        label = "adding self-contained helper function inside SelfMaintenanceEngine"
                    ) { hint ->
                        val res = prepareAndValidateCandidateEdit(
                            target = target,
                            kindLabel = "Self-Update (Retry 2)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "$updateDescription\nFix context: $hint. Implement cleanly as a self-contained Kotlin function inside SelfMaintenanceEngine.kt without breaking any callers or interfaces.",
                            lastGoodSha = lastGoodSha,
                            backup = backup,
                            apiKey = apiKey,
                            preferredTargetFile = "app/src/main/java/com/example/agent/SelfMaintenanceEngine.kt"
                        )
                        candidateResultToAttempt(res)
                    },
                    RecoveryStrategy(
                        signature = "update_retry_compact_complete",
                        label = "writing compact self-contained Kotlin implementation"
                    ) { _ ->
                        val res = prepareAndValidateCandidateEdit(
                            target = target,
                            kindLabel = "Self-Update (Retry 3)",
                            finishedBanner = "Update finished.",
                            requestPrompt = "Write one concise, complete, non-stub Kotlin implementation that compiles cleanly for: $updateDescription",
                            lastGoodSha = lastGoodSha,
                            backup = backup,
                            apiKey = apiKey
                        )
                        candidateResultToAttempt(res)
                    }
                )
            }
        )

        val candidate = editOutcome.finalValue
        if (!editOutcome.recovered || candidate == null) {
            val backupRef = backup.gitBranchName.ifBlank { backup.id }
            val honestReason = "I could not add this: ${editOutcome.likelyReason.ifBlank { editOutcome.lastError }} No broken code was pushed; last working version remains preserved at $backupRef."
            _status.value = MaintenanceStatus.Failed(honestReason)
            memoryNotesManager.appendSelfUpdateLog(
                kind = "Self-Update Aborted Pre-Push",
                summary = updateDescription,
                backupRef = backupRef,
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

        // Phase B: Staging compile check (without touching main), push, read-back, & auto-fix if staging fails
        var stageResult = stageCompilePushAndReadBack(candidate)
        if (stageResult.isFailure && !candidate.targetPath.isBlank()) {
            val stageErr = stageResult.exceptionOrNull()?.message.orEmpty()
            if (stageErr.contains("Pre-push build failed", ignoreCase = true) ||
                stageErr.contains("e: ", ignoreCase = true) ||
                stageErr.contains("Unresolved reference", ignoreCase = true)
            ) {
                _status.value = MaintenanceStatus.Working("Pre-push build caught an error; repairing before touching main...")
                val fixedCandidate = prepareAndValidateCandidateEdit(
                    target = target,
                    kindLabel = "Self-Update (Compile Fix)",
                    finishedBanner = "Update finished.",
                    requestPrompt = "$updateDescription\nCRITICAL: The previous Kotlin attempt failed compilation on GitHub Actions with:\n$stageErr\nFix every compiler error cleanly while keeping the requested feature complete.",
                    lastGoodSha = lastGoodSha,
                    backup = backup,
                    apiKey = apiKey,
                    preferredTargetFile = candidate.targetPath
                ).getOrNull()
                if (fixedCandidate != null) {
                    stageResult = stageCompilePushAndReadBack(fixedCandidate)
                }
            }
        }

        val committed = stageResult.getOrElse { err ->
            val failMsg = err.message ?: "I could not add this."
            _status.value = MaintenanceStatus.Failed(failMsg)
            memoryNotesManager.appendSelfUpdateLog(
                kind = "Self-Update Pre-Push Failed",
                summary = updateDescription,
                backupRef = backup.gitBranchName.ifBlank { backup.id },
                outcome = failMsg
            )
            return@withContext SelfCorrectionOutcome(
                recovered = false,
                initialSucceededDirectly = false,
                finalValue = null,
                likelyReason = failMsg,
                triedApproaches = editOutcome.triedApproaches,
                lastError = failMsg,
                spokenMessage = failMsg
            )
        }

        // Phase C: Wait for remote CI build completion + automatic rollback on any build failure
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
     * Executes Rule 9 bug fixing (after explicit two-step owner permission).
     * Refuses duplicate fixes for already-solved problems, traces root cause & cross-feature impact,
     * tests in an isolated copy first, and records the fix in learning memory.
     */
    suspend fun executeApprovedProblemFix(problem: DetectedProblem): MaintenanceStatus = withContext(Dispatchers.IO) {
        _pendingProblemFix.value = null
        _pendingProblemApproval.value = null
        memoryNotesManager.readNotesBeforeTask()

        if (isProblemAlreadyFixed(problem)) {
            val alreadyMsg = "এই সমস্যাটি (\"${problem.title}\") আগেই ঠিক করা হয়েছে এবং লার্নিং মেমরিতে সংরক্ষিত আছে।"
            val fail = MaintenanceStatus.Failed(alreadyMsg, bengaliReport = alreadyMsg)
            _status.value = fail
            return@withContext fail
        }

        memoryNotesManager.appendOwnerDecision("Fix problem: ${problem.title}", approved = true)
        _status.value = MaintenanceStatus.Working("সমস্যা ঠিক করার আগে ব্যাকআপ নিচ্ছি...")

        val (target, missingReason) = resolveWritableCodeTargetWithReason()
        val lastGoodSha = target?.captureHeadCommitSha()?.getOrDefault("").orEmpty()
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

        val fp = problem.fingerprint.ifBlank {
            AppDiagnosticsMonitor.computeFingerprint(
                problem.title,
                problem.suspectedFile,
                problem.suspectedFunction,
                problem.suspectedLine
            )
        }
        val impactNote = if (problem.affectedFeatures.isNotEmpty()) {
            problem.affectedFeatures.joinToString(", ")
        } else "সংশ্লিষ্ট অংশ"
        val foundSummaryBn = "${problem.title} (${problem.locationSummary()}) — মূল কারণ: ${problem.rootCause.ifBlank { problem.simpleExplanation }} (প্রভাবিত: $impactNote)"

        val rootPrompt = buildString {
            append("Fix the ROOT CAUSE (not just symptom) of this issue in ${problem.locationSummary()}: ")
            append(problem.simpleExplanation)
            if (problem.rootCause.isNotBlank()) append("\nRoot cause: ${problem.rootCause}")
            if (problem.affectedFeatures.isNotEmpty()) {
                append("\nCheck compatibility with affected features: ${problem.affectedFeatures.joinToString(", ")}")
            }
            append("\nDetails: ${problem.technicalDetail}")
        }

        val candidate = prepareAndValidateCandidateEdit(
            target = target,
            kindLabel = "Bug Fix (${problem.title})",
            finishedBanner = "Fix finished.",
            requestPrompt = rootPrompt,
            lastGoodSha = lastGoodSha,
            backup = backup,
            apiKey = apiKey,
            preferredTargetFile = problem.suspectedFile,
            foundSummaryBn = foundSummaryBn,
            problemFingerprint = fp,
            fixedProblem = problem
        ).getOrElse { err ->
            val fail = MaintenanceStatus.Failed(
                err.message?.replaceFirst("I could not add this:", "I could not fix this:")
                    ?: "I could not fix this."
            )
            _status.value = fail
            return@withContext fail
        }

        val committed = stageCompilePushAndReadBack(candidate).getOrElse { err ->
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

    private suspend fun prepareAndValidateCandidateEdit(
        target: CodeModificationTarget,
        kindLabel: String,
        finishedBanner: String,
        requestPrompt: String,
        lastGoodSha: String,
        backup: BackupRecord,
        apiKey: String,
        preferredTargetFile: String = "",
        foundSummaryBn: String = "",
        problemFingerprint: String = "",
        fixedProblem: DetectedProblem? = null
    ): Result<CandidateSelfEdit> {
        _status.value = MaintenanceStatus.Working("Step 2/5: Reading Kotlin source files (${target.targetLabel})...")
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

        _status.value = MaintenanceStatus.Working("Step 2/5: Generating surgical edit for $targetPath...")
        val notes = memoryNotesManager.readNotesBeforeTask(maxChars = 1800)
        val fileContentForPrompt = buildCompactFileContextForPrompt(preEditFile.content, requestPrompt)
        val editPrompt = """
            Make a SMALL surgical edit inside ONLY `$targetPath` for the owner's request.
            RULES:
            1. Do NOT rewrite the whole file. Return ONLY minimal search-and-replace hunks adding real, compilable Kotlin code.
            2. If the owner asks to ADD or CHANGE something, add complete valid Kotlin code that really does it (never comment-only or TODO edits). If the owner asks to REMOVE or DELETE a feature, function or setting, make "replace" empty or minimal AND remove every call or reference to it inside this same file so the file still compiles.
            3. Do NOT duplicate any existing function signature or invent nonexistent parameters/methods on other classes.
            4. Keep all safety/permission/memory/voice rules intact. Never hardcode secrets or auto-install APKs.
            5. Each "search" string MUST copy exact verbatim existing lines shown below (enough to match uniquely).
            6. Output ONLY strict JSON:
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

        _status.value = MaintenanceStatus.Working("Step 2/5: Pre-push Kotlin safety verification on $targetPath...")
        val staticCompileErr = validateKotlinCompilationSafety(preEditFile.content, updatedCode, parsedEdits)
        if (staticCompileErr != null) {
            return Result.failure(IOException("I could not add this: pre-push Kotlin check failed ($staticCompileErr)."))
        }

        // Production AI compiler audit before pushing to GitHub (skipped when running deterministic test doubles)
        if (modelCaller == null && apiKey.isNotBlank() && isNetworkConnected()) {
            val auditErr = runPrePushKotlinCompilerAudit(
                apiKey = apiKey,
                targetPath = targetPath,
                preEditContent = preEditFile.content,
                updatedContent = updatedCode,
                edits = parsedEdits
            )
            if (auditErr != null) {
                return Result.failure(IOException("I could not add this: pre-push compiler audit found an error ($auditErr)."))
            }
        }

        val diagBrief = foundSummaryBn.ifBlank {
            _lastPreUpdateDiagnosis.value?.rankedProblems?.firstOrNull()?.let { p ->
                "${p.title} (${p.locationSummary()})"
            } ?: "মালিকের অনুরোধ অনুযায়ী $targetPath-এ আপডেট প্রয়োজন ছিল।"
        }

        return Result.success(
            CandidateSelfEdit(
                target = target,
                kindLabel = kindLabel,
                finishedBanner = finishedBanner,
                requestPrompt = requestPrompt,
                simpleSummary = simpleSummary,
                targetPath = targetPath,
                preEditFile = preEditFile,
                updatedCode = updatedCode,
                parsedEdits = parsedEdits,
                lastGoodSha = lastGoodSha,
                backup = backup,
                apiKey = apiKey,
                foundSummaryBn = diagBrief,
                problemFingerprint = problemFingerprint,
                fixedProblem = fixedProblem
            )
        )
    }

    private suspend fun stageCompilePushAndReadBack(candidate: CandidateSelfEdit): Result<CommittedSelfChange> {
        _status.value = MaintenanceStatus.Working("Step 3/5: Testing candidate fix in a separate copy first...")
        when (val stageOutcome = candidate.target.verifyCompileOnStagingIfSupported(
            path = candidate.targetPath,
            newContent = candidate.updatedCode,
            commitMessage = candidate.simpleSummary,
            lastGoodSha = candidate.lastGoodSha,
            onProgress = { progress -> _status.value = MaintenanceStatus.Working("Step 3/5: $progress") }
        )) {
            is StagingCompileResult.SupportedAndFailed -> {
                val backupRef = candidate.backup.gitBranchName.ifBlank { candidate.backup.id }
                val reportRec = VerifiedUpdateRecord(
                    id = "ver_${System.currentTimeMillis()}",
                    timestampMs = System.currentTimeMillis(),
                    request = candidate.requestPrompt.take(180),
                    targetFile = candidate.targetPath,
                    commitOrHash = candidate.lastGoodSha,
                    verifiedSymbols = emptyList(),
                    simpleSummary = candidate.simpleSummary,
                    kind = candidate.kindLabel,
                    problemFingerprint = candidate.problemFingerprint,
                    foundSummaryBn = candidate.foundSummaryBn,
                    changedSummaryBn = "${candidate.targetPath} এ লাইভ কোড পরিবর্তন করা হয়নি",
                    testedSummaryBn = "আলাদা কপিতে সিনট্যাক্স ও রিগ্রেশন টেস্ট চালানো হয়েছে এবং ত্রুটি পাওয়া গেছে (${stageOutcome.errorDetail.take(120)})",
                    worked = false,
                    backupRef = backupRef
                )
                recordVerifiedUpdate(reportRec)
                return Result.failure(
                    IOException(
                        "I could not add this: Pre-push build failed before touching main (${stageOutcome.errorDetail}). Last working version preserved on backup $backupRef."
                    )
                )
            }
            StagingCompileResult.SupportedAndPassed,
            StagingCompileResult.NotSupportedOnTarget -> Unit
        }

        _status.value = MaintenanceStatus.Working("Step 4/5: Pushing verified ${candidate.targetPath}...")
        val commitSha = candidate.target.writeAndCommitSourceFile(
            path = candidate.targetPath,
            preEditSha = candidate.preEditFile.sha,
            newContent = candidate.updatedCode,
            commitMessage = "JARVIS ${candidate.kindLabel}: ${candidate.simpleSummary.take(72)}"
        ).getOrElse { err ->
            return Result.failure(IOException("I could not add this: could not push code to repository (${err.message})."))
        }

        _status.value = MaintenanceStatus.Working("Step 4/5: Re-reading ${candidate.targetPath} from repository to verify change...")
        val reReadFile = candidate.target.readSourceFile(candidate.targetPath).getOrElse { err ->
            val rb = candidate.target.rollbackAfterFailure(
                lastGoodSha = candidate.lastGoodSha,
                backupBranchName = candidate.backup.gitBranchName,
                modifiedPath = candidate.targetPath,
                preEditContent = candidate.preEditFile.content,
                reason = "Read-back failed"
            )
            val rbNote = rb.getOrNull()?.let { " $it" }.orEmpty()
            return Result.failure(IOException("I could not add this: read-back failed for ${candidate.targetPath} (${err.message}).$rbNote"))
        }

        val readBackCheck = verifyCommittedFeatureInReadBack(
            requestPrompt = candidate.requestPrompt,
            preEditFile = candidate.preEditFile,
            reReadFile = reReadFile,
            appliedEdits = candidate.parsedEdits,
            apiKey = candidate.apiKey
        )
        if (!readBackCheck.verified) {
            val rb = candidate.target.rollbackAfterFailure(
                lastGoodSha = candidate.lastGoodSha,
                backupBranchName = candidate.backup.gitBranchName,
                modifiedPath = candidate.targetPath,
                preEditContent = candidate.preEditFile.content,
                reason = readBackCheck.failureReason
            )
            val rbNote = rb.getOrNull()?.let { " $it" }.orEmpty()
            return Result.failure(IOException("I could not add this: ${readBackCheck.failureReason}$rbNote"))
        }

        return Result.success(
            CommittedSelfChange(
                target = candidate.target,
                kindLabel = candidate.kindLabel,
                finishedBanner = candidate.finishedBanner,
                requestPrompt = candidate.requestPrompt,
                simpleSummary = candidate.simpleSummary,
                targetPath = candidate.targetPath,
                preEditContent = candidate.preEditFile.content,
                lastGoodSha = candidate.lastGoodSha,
                commitSha = commitSha,
                readBackCheck = readBackCheck,
                backup = candidate.backup,
                foundSummaryBn = candidate.foundSummaryBn,
                problemFingerprint = candidate.problemFingerprint,
                fixedProblem = candidate.fixedProblem
            )
        )
    }

    private suspend fun waitAndFinalizeRemoteBuild(committed: CommittedSelfChange): MaintenanceStatus {
        _status.value = MaintenanceStatus.Working(
            "Step 5/5: Pushed ${committed.targetPath}. Waiting for build verification to complete..."
        )
        val ciResult = committed.target.verifyRemoteBuildIfApplicable(committed.commitSha) { progress ->
            _status.value = MaintenanceStatus.Working("Step 5/5: $progress")
        }
        val backupRef = committed.backup.gitBranchName.ifBlank { committed.backup.id }
        val verifiedListText = committed.readBackCheck.verifiedSymbols.joinToString(", ").ifBlank { committed.targetPath }
        if (!ciResult.verified) {
            _status.value = MaintenanceStatus.Working("Build failed! Rolling back automatically to last good commit...")
            val rollbackRes = committed.target.rollbackAfterFailure(
                lastGoodSha = committed.lastGoodSha,
                backupBranchName = committed.backup.gitBranchName,
                modifiedPath = committed.targetPath,
                preEditContent = committed.preEditContent,
                reason = ciResult.statusText
            )
            val rollbackNote = rollbackRes.fold(
                onSuccess = { " Auto-rollback succeeded: $it" },
                onFailure = { " ${it.message.orEmpty()}" }
            )
            val failRecord = VerifiedUpdateRecord(
                id = "ver_${System.currentTimeMillis()}",
                timestampMs = System.currentTimeMillis(),
                request = committed.requestPrompt.take(180),
                targetFile = committed.targetPath,
                commitOrHash = committed.lastGoodSha.ifBlank { committed.commitSha },
                verifiedSymbols = emptyList(),
                simpleSummary = "${committed.simpleSummary} (রোলব্যাক করা হয়েছে)",
                kind = committed.kindLabel,
                problemFingerprint = "",
                foundSummaryBn = committed.foundSummaryBn.ifBlank { committed.requestPrompt.take(140) },
                changedSummaryBn = "${committed.targetPath}-এ পরিবর্তনের চেষ্টা হয়েছিল, কিন্তু রোলব্যাক করে আগের সংস্করণ ফিরিয়ে আনা হয়েছে",
                testedSummaryBn = "রিমোট বিল্ড / টেস্ট চালানো হয়েছিল (${ciResult.statusText})",
                worked = false,
                backupRef = backupRef
            )
            recordVerifiedUpdate(failRecord)
            val bnReport = failRecord.formatBengaliReport()
            memoryNotesManager.appendSelfUpdateLog(
                kind = committed.kindLabel,
                summary = "${committed.simpleSummary} (${ciResult.statusText})",
                backupRef = backupRef,
                outcome = "Build verification failed —$rollbackNote (backup: $backupRef)\n$bnReport"
            )
            val linkText = if (ciResult.runUrl.isNotBlank()) " (${ciResult.runUrl})" else ""
            val fail = MaintenanceStatus.Failed(
                message = "I could not add this: ${ciResult.statusText}$rollbackNote$linkText",
                bengaliReport = bnReport
            )
            _status.value = fail
            return fail
        }

        val okRecord = VerifiedUpdateRecord(
            id = "ver_${System.currentTimeMillis()}",
            timestampMs = System.currentTimeMillis(),
            request = committed.requestPrompt.take(180),
            targetFile = committed.targetPath,
            commitOrHash = committed.commitSha,
            verifiedSymbols = committed.readBackCheck.verifiedSymbols,
            simpleSummary = committed.simpleSummary,
            kind = committed.kindLabel,
            problemFingerprint = committed.problemFingerprint,
            foundSummaryBn = committed.foundSummaryBn.ifBlank { committed.requestPrompt.take(160) },
            changedSummaryBn = "${committed.targetPath} ফাইলে ${committed.simpleSummary} ($verifiedListText)",
            testedSummaryBn = "আলাদা কপিতে সিনট্যাক্স ও ক্রস-ফিচার টেস্ট, ফাইল রিড-ব্যাক এবং বিল্ড যাচাই সম্পন্ন (${ciResult.statusText})",
            worked = true,
            backupRef = backupRef
        )
        val bnReport = okRecord.formatBengaliReport()
        recordVerifiedUpdate(okRecord)

        // Remember fixed problem in learning memory so it is never fixed twice
        committed.fixedProblem?.let { prob ->
            val fp = committed.problemFingerprint.ifBlank {
                AppDiagnosticsMonitor.computeFingerprint(
                    prob.title,
                    prob.suspectedFile,
                    prob.suspectedFunction,
                    prob.suspectedLine
                )
            }
            learnedCodeRegistry.recordFixedProblem(
                FixedProblemRecord(
                    fingerprint = fp,
                    title = prob.title,
                    suspectedFile = prob.suspectedFile,
                    suspectedFunction = prob.suspectedFunction,
                    suspectedLine = prob.suspectedLine,
                    rootCause = prob.rootCause.ifBlank { prob.simpleExplanation },
                    fixSummaryBn = "${committed.simpleSummary} ($verifiedListText)",
                    commitOrBackupRef = backupRef
                )
            )
            memoryNotesManager.appendFixedProblemMemory(
                title = prob.title,
                location = prob.locationSummary(),
                rootCause = prob.rootCause.ifBlank { prob.simpleExplanation },
                fixSummaryBn = okRecord.changedSummaryBn
            )
        }

        val logSummary = "${committed.simpleSummary} [Verified file: ${committed.targetPath} | Added: $verifiedListText]"
        memoryNotesManager.appendSelfUpdateLog(
            kind = committed.kindLabel,
            summary = logSummary,
            backupRef = backupRef,
            outcome = "${committed.finishedBanner} (${committed.readBackCheck.proofSummary})\n$bnReport"
        )

        val finished = MaintenanceStatus.Finished(
            message = committed.finishedBanner,
            simpleSummary = "${committed.simpleSummary}\nModified file: ${committed.targetPath}\nVerified code: $verifiedListText\nBuild: ${ciResult.statusText}\nBackup: $backupRef",
            linkUrl = ciResult.runUrl,
            targetFile = committed.targetPath,
            verifiedSymbols = committed.readBackCheck.verifiedSymbols,
            verificationProof = committed.readBackCheck.proofSummary,
            bengaliReport = bnReport
        )
        _status.value = finished
        return finished
    }

    private fun runPrePushKotlinCompilerAudit(
        apiKey: String,
        targetPath: String,
        preEditContent: String,
        updatedContent: String,
        edits: List<SurgicalEdit>
    ): String? {
        val addedLines = extractAddedExecutableLines(preEditContent, updatedContent).take(50).joinToString("\n")
        val editSnippets = edits.joinToString("\n---\n") { it.replace.take(900) }
        val auditPrompt = """
            Act as a strict Kotlin 2.x compiler check. Inspect this proposed edit to `$targetPath` BEFORE pushing.
            Check for:
            1. Duplicate function or class declarations
            2. Unresolved references, missing imports, or wrong named parameters
            3. Misuse of kotlin.Result<T> (e.g. calling .success, .proofSummary, .failureReason directly without getOrNull()/fold)
            4. Missing interface overrides or mismatched return/parameter types

            Newly added executable lines:
            ```kotlin
            $addedLines
            ```
            Edited hunks:
            ```kotlin
            $editSnippets
            ```

            Reply ONLY with strict JSON:
            {"compiles":true,"error":""} OR {"compiles":false,"error":"exact 1-line compiler error"}
        """.trimIndent()
        val raw = callGeminiSimple(
            apiKey = apiKey,
            prompt = auditPrompt,
            maxOutputTokens = 200,
            temperature = 0.0,
            httpClient = fastCheckClient
        ) ?: return null
        val json = extractJsonObject(raw) ?: return null
        if (!json.optBoolean("compiles", true)) {
            return json.optString("error", "Kotlin compiler audit flagged an issue").ifBlank {
                "Kotlin compiler audit flagged a potential build error"
            }
        }
        return null
    }

    private fun buildCompactFileContextForPrompt(fullContent: String, requestPrompt: String): String {
        if (fullContent.length <= 48_000) return fullContent
        val head = fullContent.take(12_000)
        val tail = fullContent.takeLast(16_000)
        val keywords = requestPrompt.lowercase()
            .split(Regex("[^a-z0-9_]+"))
            .filter { it.length >= 4 }
            .distinct()
            .take(8)
        val midBuilder = StringBuilder()
        val middle = fullContent.substring(12_000, fullContent.length - 16_000)
        val usedRanges = mutableListOf<IntRange>()
        for (kw in keywords) {
            var searchFrom = 0
            while (searchFrom < middle.length && midBuilder.length < 18_000) {
                val idx = middle.indexOf(kw, startIndex = searchFrom, ignoreCase = true)
                if (idx < 0) break
                val start = (idx - 1200).coerceAtLeast(0)
                val end = (idx + 2400).coerceAtMost(middle.length)
                searchFrom = end
                if (usedRanges.any { start <= it.last && end >= it.first }) continue
                usedRanges.add(start..end)
                midBuilder.append("\n// ... [section matching '$kw'] ...\n")
                midBuilder.append(middle.substring(start, end))
            }
            if (midBuilder.length >= 18_000) break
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

        val removalWords = listOf(
            "remove", "delete", "মুছ", "রিমুভ", "ডিলিট", "সরাও", "সরাই", "সরিয়ে", "বাদ দাও", "বাদ দিয়ে"
        )
        val isRemovalRequest = removalWords.any { requestPrompt.lowercase().contains(it) } && extractAddedExecutableLines(preEditFile.content, reReadFile.content).isEmpty()
        val normalizedReRead = normalizeWhitespaceLines(reReadFile.content)
        if (isRemovalRequest) {
            if (appliedEdits.isEmpty()) {
                return ReadBackVerificationResult(
                    verified = false,
                    failureReason = "Removal verification failed: no applied edits were recorded for ${reReadFile.path}."
                )
            }
            val removedExecLines = extractAddedExecutableLines(reReadFile.content, preEditFile.content)
            if (removedExecLines.isEmpty()) {
                return ReadBackVerificationResult(
                    verified = false,
                    failureReason = "Read-back found only comments/whitespace removed in ${reReadFile.path}; no executable code was deleted."
                )
            }
            for (edit in appliedEdits) {
                val normSearch = normalizeWhitespaceLines(edit.search)
                if (edit.replace.isBlank()) {
                    if (normSearch.isNotBlank() &&
                        (reReadFile.content.contains(edit.search) || normalizedReRead.contains(normSearch))
                    ) {
                        return ReadBackVerificationResult(
                            verified = false,
                            failureReason = "Removal verification failed: target snippet is still present in ${reReadFile.path}."
                        )
                    }
                } else {
                    val normReplace = normalizeWhitespaceLines(edit.replace)
                    if (!reReadFile.content.contains(edit.replace) &&
                        !normalizedReRead.contains(normReplace)
                    ) {
                        return ReadBackVerificationResult(
                            verified = false,
                            failureReason = "Re-read of ${reReadFile.path} does not contain the updated removal hunk."
                        )
                    }
                }
            }
            val removedSymbols = extractAddedKotlinSymbols(reReadFile.content, preEditFile.content)
            val shown = removedSymbols.ifEmpty { removedExecLines.take(3).map { it.take(48) } }
            return ReadBackVerificationResult(
                verified = true,
                verifiedSymbols = shown,
                proofSummary = "Read-back verified removal of ${shown.joinToString(", ")} in ${reReadFile.path}"
            )
        }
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
            var attemptStripThinking = false
            while (true) {
                val genConfig = JSONObject()
                    .put("temperature", temperature)
                    .put("maxOutputTokens", maxOutputTokens)
                if (!attemptStripThinking) {
                    applyThinkingOffConfig(modelId, genConfig)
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
                    .put("generationConfig", genConfig)

                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent")
                    .header("x-goog-api-key", apiKey)
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()

                var retryWithoutThinking = false
                val text = runCatching {
                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            val apiMsg = runCatching { JSONObject(body).optJSONObject("error")?.optString("message", "") }
                                .getOrNull().orEmpty()
                            val lowerMsg = apiMsg.lowercase()
                            if (!attemptStripThinking && resp.code == 400 &&
                                ("thinking" in lowerMsg || "thinkinglevel" in lowerMsg || "thinking_level" in lowerMsg)
                            ) {
                                retryWithoutThinking = true
                                return@use null
                            }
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
                if (retryWithoutThinking) {
                    attemptStripThinking = true
                    continue
                }
                break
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
                    .put("kind", rec.kind)
                    .put("problemFingerprint", rec.problemFingerprint)
                    .put("foundSummaryBn", rec.foundSummaryBn)
                    .put("changedSummaryBn", rec.changedSummaryBn)
                    .put("testedSummaryBn", rec.testedSummaryBn)
                    .put("worked", rec.worked)
                    .put("backupRef", rec.backupRef)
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
                            simpleSummary = o.optString("simpleSummary"),
                            kind = o.optString("kind", "Self-Update"),
                            problemFingerprint = o.optString("problemFingerprint", ""),
                            foundSummaryBn = o.optString("foundSummaryBn", ""),
                            changedSummaryBn = o.optString("changedSummaryBn", ""),
                            testedSummaryBn = o.optString("testedSummaryBn", ""),
                            worked = o.optBoolean("worked", true),
                            backupRef = o.optString("backupRef", "")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getLatestVerifiedAdditionsSummary(): String {
        val latest = _verifiedUpdates.value.firstOrNull()
            ?: return "কোনো ভেরিফাইড কোড আপডেট এখনো সম্পন্ন হয়নি।"
        return latest.formatBengaliReport()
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
            val strongFirst = listOf(
                "gemini-2.5-pro",
                "gemini-2.5-flash"
            )
            val baseFastOrder = listOf(
                "gemini-2.5-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-2.0-flash-lite",
                "gemini-2.0-flash",
                "gemini-4-hydrogen"
            )
            val clean = verifiedModelId.trim()
            return buildList {
                addAll(strongFirst)
                addAll(baseFastOrder)
                if (clean.isNotBlank()) add(clean)
            }.distinct()
        }

        fun applyThinkingOffConfig(modelId: String, genConfig: JSONObject) {
            GeminiDirectAiRepository.applySafeThinkingConfig(modelId, genConfig)
        }

        /**
         * Comprehensive pre-push Kotlin safety check catching structural syntax errors,
         * duplicate declarations, stub TODOs, and common broken patterns BEFORE pushing.
         */
        fun validateKotlinCompilationSafety(
            beforeCode: String,
            afterCode: String,
            edits: List<SurgicalEdit> = emptyList()
        ): String? {
            validateKotlinSyntaxStructure(afterCode)?.let { return it }
            detectDuplicateKotlinDeclarations(afterCode)?.let { return it }
            detectKnownBrokenKotlinPatterns(beforeCode, afterCode, edits)?.let { return it }
            return null
        }

        /**
         * Cross-feature safety check run on an isolated sandbox copy before touching the live app:
         * ensures existing public functions removed from [modifiedRelPath] aren't still referenced by other files.
         */
        private data class ScopedFunctionDecl(
            val packageName: String,
            val ownerType: String, // empty for top-level
            val name: String,
            val isInternal: Boolean
        )

        private fun extractAccessibleFunctionDecls(code: String): Set<ScopedFunctionDecl> {
            val pkg = Regex("""^\s*package\s+([A-Za-z0-9_.]+)""", RegexOption.MULTILINE)
                .find(code)?.groupValues?.getOrNull(1).orEmpty()
            val funRegex = Regex("""^\s*((?:(?:private|internal|public|protected|override|suspend|inline|open|operator|infix|tailrec|external)\s+)*)fun\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_.*<>?]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
            val typeRegex = Regex("""^\s*(?:(?:private|internal|public|protected|sealed|data|open|abstract|enum|inner)\s+)*(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
            val companionRegex = Regex("""^\s*(?:(?:private|internal|public|protected)\s+)*companion\s+object\b""")

            val result = mutableSetOf<ScopedFunctionDecl>()
            val scopeStack = mutableListOf<Pair<Int, String>>()
            var pendingScope: String? = null
            var braceDepth = 0
            var inBlockComment = false

            for (rawLine in code.lines()) {
                val trimmed = rawLine.trim()
                if (inBlockComment) {
                    if ("*/" in trimmed) inBlockComment = false
                    continue
                }
                if (trimmed.startsWith("/*")) {
                    if ("*/" !in trimmed) inBlockComment = true
                    continue
                }
                if (trimmed.startsWith("//")) continue

                val typeMatch = typeRegex.find(trimmed)
                if (typeMatch != null && !trimmed.contains("fun ")) {
                    pendingScope = typeMatch.groupValues[1]
                } else if (companionRegex.containsMatchIn(trimmed)) {
                    pendingScope = "Companion"
                }

                val funMatch = funRegex.find(trimmed)
                if (funMatch != null && braceDepth <= scopeStack.size + 1) {
                    val modifiers = funMatch.groupValues[1]
                    val fnName = funMatch.groupValues[2]
                    val isPrivate = Regex("""\bprivate\b""").containsMatchIn(modifiers)
                    if (!isPrivate) {
                        val isInternal = Regex("""\binternal\b""").containsMatchIn(modifiers)
                        val enclosing = scopeStack
                            .map { it.second }
                            .lastOrNull { it != "Companion" }
                            .orEmpty()
                        result.add(
                            ScopedFunctionDecl(
                                packageName = pkg,
                                ownerType = enclosing,
                                name = fnName,
                                isInternal = isInternal
                            )
                        )
                    }
                }

                val opens = trimmed.count { it == '{' }
                val closes = trimmed.count { it == '}' }
                if (opens > 0 && pendingScope != null) {
                    scopeStack.add((braceDepth + 1) to pendingScope)
                    pendingScope = null
                }
                braceDepth = (braceDepth + opens - closes).coerceAtLeast(0)
                while (scopeStack.isNotEmpty() && braceDepth < scopeStack.last().first) {
                    scopeStack.removeAt(scopeStack.lastIndex)
                }
            }
            return result
        }

        fun validateCrossFeatureRegressionOnSandbox(
            sandboxRoot: File,
            modifiedRelPath: String,
            originalContent: String,
            updatedContent: String
        ): String? {
            val beforeFns = extractAccessibleFunctionDecls(originalContent)
            val afterFns = extractAccessibleFunctionDecls(updatedContent)
            val removedFns = beforeFns - afterFns
            if (removedFns.isEmpty()) return null

            sandboxRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val rel = runCatching {
                        file.canonicalFile.relativeTo(sandboxRoot.canonicalFile).invariantSeparatorsPath
                    }.getOrDefault("")
                    if (rel == modifiedRelPath) return@forEach
                    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                    val otherPkg = Regex("""^\s*package\s+([A-Za-z0-9_.]+)""", RegexOption.MULTILINE)
                        .find(text)?.groupValues?.getOrNull(1).orEmpty()

                    for (removed in removedFns) {
                        val samePkg = removed.packageName.isNotBlank() && removed.packageName == otherPkg
                        val referencesOwnerOrPkg = if (removed.ownerType.isBlank()) {
                            samePkg || text.contains("import ${removed.packageName}.${removed.name}") ||
                                text.contains("import ${removed.packageName}.*")
                        } else {
                            samePkg ||
                                text.contains("import ${removed.packageName}.${removed.ownerType}") ||
                                text.contains("import ${removed.packageName}.*") ||
                                Regex("""\b${Regex.escape(removed.ownerType)}\b""").containsMatchIn(text)
                        }
                        if (!referencesOwnerOrPkg) continue

                        // Match call sites (not declarations like `fun foo(`)
                        val callRegex = Regex("""(?<!fun\s)\b${Regex.escape(removed.name)}\s*\(""")
                        val hasCall = text.lines().any { line ->
                            val t = line.trim()
                            !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*") &&
                                callRegex.containsMatchIn(t)
                        }
                        if (hasCall) {
                            val label = if (removed.ownerType.isNotBlank()) "${removed.ownerType}.${removed.name}()" else "${removed.name}()"
                            return "Removing '$label' in $modifiedRelPath would break caller in $rel"
                        }
                    }
                }
            return null
        }

        fun detectDuplicateKotlinDeclarations(code: String): String? {
            val seenFunctions = mutableSetOf<String>()
            val funRegex = Regex("""^\s*(?:private|internal|public|protected|override|suspend|inline|open|\s)*fun\s+(?:<[^>]+>\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(([^)]*)\)""")
            val typeDeclRegex = Regex("""^\s*(?:private|internal|public|protected|sealed|data|open|abstract|enum|\s)*(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
            val companionRegex = Regex("""^\s*(?:private|internal|public|protected|\s)*companion\s+object\b""")
            val scopeStack = mutableListOf<Pair<Int, String>>() // (braceDepthAfterOpening, scopeName)
            var pendingScopeName: String? = null
            var braceDepth = 0

            for (line in code.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) {
                    continue
                }

                val typeMatch = typeDeclRegex.find(trimmed)
                if (typeMatch != null && !trimmed.contains("fun ")) {
                    pendingScopeName = typeMatch.groupValues[1]
                } else if (companionRegex.containsMatchIn(trimmed)) {
                    pendingScopeName = "Companion"
                }

                val match = funRegex.find(trimmed)
                if (match != null && braceDepth <= scopeStack.size + 1) {
                    val fnName = match.groupValues[1]
                    val rawParams = match.groupValues[2]
                    val normalizedTypes = rawParams
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString(",") { param ->
                            val typePart = param.substringAfter(':', "").substringBefore('=').trim()
                            typePart.replace(Regex("\\s+"), "")
                        }
                    val enclosing = scopeStack.joinToString(".") { it.second }.ifBlank { "top" }
                    val sigKey = "$enclosing:$braceDepth:$fnName($normalizedTypes)"
                    if (!seenFunctions.add(sigKey)) {
                        return "Duplicate function declaration '$enclosing.$fnName($normalizedTypes)'"
                    }
                }

                val opens = trimmed.count { it == '{' }
                val closes = trimmed.count { it == '}' }
                if (opens > 0 && pendingScopeName != null) {
                    scopeStack.add((braceDepth + 1) to pendingScopeName)
                    pendingScopeName = null
                }
                braceDepth = (braceDepth + opens - closes).coerceAtLeast(0)
                while (scopeStack.isNotEmpty() && braceDepth < scopeStack.last().first) {
                    scopeStack.removeAt(scopeStack.lastIndex)
                }
            }
            return null
        }

        fun detectKnownBrokenKotlinPatterns(
            beforeCode: String,
            afterCode: String,
            edits: List<SurgicalEdit>
        ): String? {
            val addedLines = extractAddedExecutableLines(beforeCode, afterCode)
            if (addedLines.any { "todo(" in it.lowercase() || "notimplementederror" in it.lowercase() }) {
                return "Incomplete TODO or NotImplementedError added"
            }
            if (addedLines.any { "utonomousStudyState" in it && "AutonomousStudyState" !in it }) {
                return "Misspelled type 'utonomousStudyState' (missing 'A')"
            }
            if (addedLines.any { "reportProblem(" in it && "problemId =" in it }) {
                return "reportProblem expects 'key =' rather than 'problemId ='"
            }
            for (edit in edits) {
                if ("TODO(" in edit.replace) {
                    return "TODO() stub in edit hunk"
                }
            }
            return null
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
