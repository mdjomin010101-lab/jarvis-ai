package com.example.agent

import android.util.Base64
import com.example.data.local.GitHubRepoConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class RepoFileContent(
    val path: String,
    val content: String,
    val sha: String
)

data class RepoMetadata(
    val fullName: String,
    val defaultBranch: String,
    val hasPushPermission: Boolean,
    val hasAdminPermission: Boolean,
    val permissionKnown: Boolean,
    val isPrivate: Boolean
)

data class GitHubWriteTestResult(
    val success: Boolean,
    val message: String,
    val defaultBranch: String = ""
)

data class CiBuildVerification(
    val verified: Boolean,
    val statusText: String,
    val runUrl: String,
    val ciCompleted: Boolean = false,
    val buildPassed: Boolean = false,
    val hasWorkflowRun: Boolean = false
)

sealed interface GitHubApkResolution {
    data class ReleaseReady(
        val releasePageUrl: String,
        val directApkUrl: String,
        val releaseTag: String,
        val releaseTitle: String,
        val apkFileName: String,
        val sizeBytes: Long,
        val downloadVerified: Boolean
    ) : GitHubApkResolution

    data class ActionsArtifactOnly(
        val actionsRunUrl: String,
        val artifactName: String,
        val sizeBytes: Long
    ) : GitHubApkResolution

    data class Unavailable(
        val repoUrl: String,
        val reason: String
    ) : GitHubApkResolution
}

/**
 * Handles real GitHub REST API operations strictly inside JARVIS's own repository:
 * - Inspecting repository & testing write permissions
 * - Creating backup branches before edits
 * - Reading & updating project Kotlin files
 * - Waiting for `.github/workflows/build-apk.yml` CI verification runs and extracting failure logs
 * Never auto-installs APKs.
 */
class GitHubSelfSyncClient(
    apiBaseUrl: String = API_BASE
) {
    private val baseUrl = apiBaseUrl.trimEnd('/')
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun Request.Builder.withGitHubHeaders(token: String): Request.Builder = apply {
        header("Accept", "application/vnd.github+json")
        header("User-Agent", "JarvisAI-Android")
        if (token.isNotBlank()) {
            header("Authorization", "Bearer $token")
        }
    }

    suspend fun inspectRepository(
        config: GitHubRepoConfig,
        token: String
    ): Result<RepoMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            val owner = config.owner.trim()
            val repo = config.repo.trim()
            if (owner.isBlank() || repo.isBlank()) {
                throw IllegalArgumentException("Repository must be in username/repo format.")
            }
            if (token.isBlank()) {
                throw IllegalArgumentException("GitHub personal access token is required.")
            }
            val req = Request.Builder()
                .url("$baseUrl/repos/$owner/$repo")
                .withGitHubHeaders(token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("")
                    val reason = when (resp.code) {
                        401 -> "Invalid or expired GitHub token (HTTP 401)."
                        403 -> "GitHub token lacks access to $owner/$repo (HTTP 403)${if (apiMsg.isNotBlank()) ": $apiMsg" else "."}"
                        404 -> "Repository $owner/$repo was not found or your token cannot access it (HTTP 404)."
                        else -> "GitHub returned HTTP ${resp.code}${if (apiMsg.isNotBlank()) ": $apiMsg" else "."}"
                    }
                    throw IOException(reason)
                }
                val json = JSONObject(body)
                val permissions = json.optJSONObject("permissions")
                RepoMetadata(
                    fullName = json.optString("full_name", "$owner/$repo"),
                    defaultBranch = json.optString("default_branch", "main").ifBlank { "main" },
                    hasPushPermission = permissions?.optBoolean("push", false) == true ||
                        permissions?.optBoolean("maintain", false) == true,
                    hasAdminPermission = permissions?.optBoolean("admin", false) == true,
                    permissionKnown = permissions != null,
                    isPrivate = json.optBoolean("private", false)
                )
            }
        }
    }

    /**
     * Verifies real write access to `owner/repo` by:
     * 1. Inspecting repo metadata & permissions
     * 2. Resolving the target/default branch HEAD SHA
     * 3. Creating and immediately deleting a temporary ref (`refs/heads/jarvis-write-check-...`)
     */
    suspend fun testWriteAccess(
        owner: String,
        repo: String,
        branch: String,
        token: String
    ): GitHubWriteTestResult = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanToken = token.trim()
        if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
            return@withContext GitHubWriteTestResult(
                success = false,
                message = "Enter repository in username/repo format."
            )
        }
        if (cleanToken.isBlank()) {
            return@withContext GitHubWriteTestResult(
                success = false,
                message = "Enter a GitHub personal access token."
            )
        }

        val initialCfg = GitHubRepoConfig(
            owner = cleanOwner,
            repo = cleanRepo,
            branch = branch.trim().ifBlank { "main" },
            hasToken = true
        )
        val meta = inspectRepository(initialCfg, cleanToken).getOrElse { err ->
            return@withContext GitHubWriteTestResult(
                success = false,
                message = err.message ?: "Failed to inspect $cleanOwner/$cleanRepo."
            )
        }

        if (meta.permissionKnown && !meta.hasPushPermission && !meta.hasAdminPermission) {
            return@withContext GitHubWriteTestResult(
                success = false,
                message = "Token only has read access to ${meta.fullName}. Grant 'repo' (classic) or 'Contents: Read and write' (fine-grained) permission.",
                defaultBranch = meta.defaultBranch
            )
        }

        val requestedBranch = branch.trim()
        var resolvedBranch = if (requestedBranch.isNotBlank()) requestedBranch else meta.defaultBranch
        var headShaResult = getBranchHeadSha(
            initialCfg.copy(branch = resolvedBranch),
            cleanToken
        )
        if (headShaResult.isFailure && resolvedBranch != meta.defaultBranch) {
            resolvedBranch = meta.defaultBranch
            headShaResult = getBranchHeadSha(
                initialCfg.copy(branch = resolvedBranch),
                cleanToken
            )
        }
        val headSha = headShaResult.getOrElse { err ->
            return@withContext GitHubWriteTestResult(
                success = false,
                message = "Repository reachable, but branch '$resolvedBranch' could not be read (${err.message}).",
                defaultBranch = meta.defaultBranch
            )
        }

        val tempBranch = "jarvis-write-check-${System.currentTimeMillis()}"
        val payload = JSONObject()
            .put("ref", "refs/heads/$tempBranch")
            .put("sha", headSha)
        val createReq = Request.Builder()
            .url("$baseUrl/repos/$cleanOwner/$cleanRepo/git/refs")
            .withGitHubHeaders(cleanToken)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val createRes = runCatching {
            client.newCall(createReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                resp.code to body
            }
        }
        val (code, body) = createRes.getOrElse { err ->
            return@withContext GitHubWriteTestResult(
                success = false,
                message = "Network error while testing write access: ${err.localizedMessage ?: err.javaClass.simpleName}",
                defaultBranch = resolvedBranch
            )
        }

        if (code !in 200..299) {
            val apiMsg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("")
            val hint = when (code) {
                401 -> "Token is invalid or expired (HTTP 401)."
                403 -> "Write permission denied (HTTP 403). Enable 'repo' scope (classic) or 'Contents: Read and write' (fine-grained)."
                404 -> "Cannot write to $cleanOwner/$cleanRepo (HTTP 404). Fine-grained tokens return 404 when 'Contents' write permission is missing."
                else -> "GitHub rejected write test (HTTP $code)${if (apiMsg.isNotBlank()) ": $apiMsg" else ""}"
            }
            return@withContext GitHubWriteTestResult(
                success = false,
                message = hint,
                defaultBranch = resolvedBranch
            )
        }

        // Clean up temporary probe branch (best-effort)
        runCatching {
            val delReq = Request.Builder()
                .url("$baseUrl/repos/$cleanOwner/$cleanRepo/git/refs/heads/$tempBranch")
                .withGitHubHeaders(cleanToken)
                .delete()
                .build()
            client.newCall(delReq).execute().close()
        }

        GitHubWriteTestResult(
            success = true,
            message = "Connected! Write access verified on ${meta.fullName} (branch: $resolvedBranch).",
            defaultBranch = resolvedBranch
        )
    }

    suspend fun getBranchHeadShaResult(
        config: GitHubRepoConfig,
        token: String
    ): Result<String> = withContext(Dispatchers.IO) {
        getBranchHeadSha(config, token)
    }

    suspend fun createBranchFromSha(
        config: GitHubRepoConfig,
        token: String,
        branchName: String,
        sha: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("ref", "refs/heads/$branchName")
                .put("sha", sha)
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/refs")
                .withGitHubHeaders(token)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val detail = resp.body?.string().orEmpty().take(200)
                    throw IOException("Failed to create GitHub branch '$branchName' (HTTP ${resp.code}): $detail")
                }
            }
            branchName
        }
    }

    suspend fun createBackupBranch(
        config: GitHubRepoConfig,
        token: String,
        backupBranchName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val headSha = getBranchHeadSha(config, token).getOrElse { return@withContext Result.failure(it) }
        createBranchFromSha(config, token, backupBranchName, headSha)
    }

    suspend fun deleteBranch(
        config: GitHubRepoConfig,
        token: String,
        branchName: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/refs/heads/$branchName")
                .withGitHubHeaders(token)
                .delete()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("Could not delete branch '$branchName' (HTTP ${resp.code})")
                }
            }
        }
    }

    suspend fun resetBranchToSha(
        config: GitHubRepoConfig,
        token: String,
        branchName: String,
        targetSha: String,
        force: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("sha", targetSha)
                .put("force", force)
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/refs/heads/$branchName")
                .withGitHubHeaders(token)
                .patch(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("")
                    throw IOException("Rollback ref update failed (HTTP ${resp.code}): ${apiMsg.ifBlank { body.take(140) }}")
                }
            }
            targetSha
        }
    }

    suspend fun restoreFileFromBranch(
        config: GitHubRepoConfig,
        token: String,
        path: String,
        backupBranch: String,
        commitMessage: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val backupCfg = config.copy(branch = backupBranch)
            val backupFile = fetchFileContent(backupCfg, token, path).getOrThrow()
            val currentFile = fetchFileContent(config, token, path).getOrThrow()
            commitFileUpdate(
                config = config,
                token = token,
                path = path,
                sha = currentFile.sha,
                newContent = backupFile.content,
                commitMessage = commitMessage
            ).getOrThrow()
        }
    }

    suspend fun checkWorkflowExists(
        config: GitHubRepoConfig,
        token: String,
        workflowFileName: String = "build-apk.yml"
    ): Boolean = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/workflows/$workflowFileName")
            .withGitHubHeaders(token)
            .get()
            .build()
        runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun triggerWorkflowDispatch(
        config: GitHubRepoConfig,
        token: String,
        workflowFileName: String = "build-apk.yml",
        refBranch: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().put("ref", refBranch)
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/workflows/$workflowFileName/dispatches")
                .withGitHubHeaders(token)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty().take(160)
                    throw IOException("Workflow dispatch failed (HTTP ${resp.code}): $body")
                }
            }
        }
    }

    suspend fun listKotlinSourcePaths(
        config: GitHubRepoConfig,
        token: String
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/trees/${config.branch}?recursive=1")
                .withGitHubHeaders(token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Could not list repository files on branch '${config.branch}' (HTTP ${resp.code})")
                }
                val tree = JSONObject(body).optJSONArray("tree") ?: JSONArray()
                val out = mutableListOf<String>()
                for (i in 0 until tree.length()) {
                    val path = tree.getJSONObject(i).optString("path", "")
                    if (path.startsWith("app/src/main/java/com/example/") && path.endsWith(".kt")) {
                        out.add(path)
                    }
                }
                out
            }
        }
    }

    suspend fun fetchFileContent(
        config: GitHubRepoConfig,
        token: String,
        path: String
    ): Result<RepoFileContent> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/contents/$path?ref=${config.branch}")
                .withGitHubHeaders(token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Could not read $path (HTTP ${resp.code})")
                }
                val json = JSONObject(body)
                val sha = json.getString("sha")
                val encoded = json.getString("content").replace("\n", "")
                val decoded = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                RepoFileContent(path = path, content = decoded, sha = sha)
            }
        }
    }

    suspend fun commitFileUpdate(
        config: GitHubRepoConfig,
        token: String,
        path: String,
        sha: String,
        newContent: String,
        commitMessage: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val encoded = Base64.encodeToString(newContent.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val payload = JSONObject()
                .put("message", commitMessage)
                .put("content", encoded)
                .put("sha", sha)
                .put("branch", config.branch)

            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/contents/$path")
                .withGitHubHeaders(token)
                .put(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("")
                    throw IOException("Failed to commit $path to GitHub (HTTP ${resp.code}): ${apiMsg.ifBlank { body.take(160) }}")
                }
                val commitSha = JSONObject(body).optJSONObject("commit")?.optString("sha", "").orEmpty()
                commitSha.ifBlank { "committed" }
            }
        }
    }

    suspend fun upsertFileBytes(
        config: GitHubRepoConfig,
        token: String,
        path: String,
        contentBytes: ByteArray,
        commitMessage: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = path.trimStart('/')
            val existingSha = runCatching {
                val getReq = Request.Builder()
                    .url("$baseUrl/repos/${config.owner}/${config.repo}/contents/$cleanPath?ref=${config.branch}")
                    .withGitHubHeaders(token)
                    .get()
                    .build()
                client.newCall(getReq).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else JSONObject(resp.body?.string().orEmpty()).optString("sha", "").ifBlank { null }
                }
            }.getOrNull()

            val encoded = Base64.encodeToString(contentBytes, Base64.NO_WRAP)
            val payload = JSONObject()
                .put("message", commitMessage)
                .put("content", encoded)
                .put("branch", config.branch)
            if (!existingSha.isNullOrBlank()) {
                payload.put("sha", existingSha)
            }

            val putReq = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/contents/$cleanPath")
                .withGitHubHeaders(token)
                .put(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(putReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("")
                    throw IOException("Failed to upload $cleanPath (HTTP ${resp.code}): ${apiMsg.ifBlank { body.take(160) }}")
                }
                val commitSha = JSONObject(body).optJSONObject("commit")?.optString("sha", "").orEmpty()
                commitSha.ifBlank { "committed" }
            }
        }
    }

    suspend fun fetchReleasesJson(
        config: GitHubRepoConfig,
        token: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/releases?per_page=15")
                .withGitHubHeaders(token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Could not read releases (HTTP ${resp.code})")
                }
                body
            }
        }
    }

    suspend fun waitForCiBuildVerification(
        config: GitHubRepoConfig,
        token: String,
        expectedCommitSha: String = "",
        maxWaitMs: Long = 420_000L,
        pollIntervalMs: Long = 5_000L,
        onProgress: (String) -> Unit = {}
    ): CiBuildVerification = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + maxWaitMs
        var lastUrl = "https://github.com/${config.owner}/${config.repo}/actions"
        var sawMatchingRun = false
        var lastMatchingStatus = ""
        var workflowsChecked = false
        var repoHasWorkflows = true
        val cleanExpectedSha = expectedCommitSha.trim().takeIf { it.isNotBlank() && it != "committed" }
        var pollIndex = 0

        while (System.currentTimeMillis() < deadline) {
            val sleepMs = if (pollIndex == 0) minOf(pollIntervalMs, 1_500L) else pollIntervalMs
            delay(sleepMs)
            pollIndex++

            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/runs?branch=${config.branch}&per_page=8")
                .withGitHubHeaders(token)
                .get()
                .build()

            val arr = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    JSONObject(resp.body?.string().orEmpty()).optJSONArray("workflow_runs")
                }
            }.getOrNull()

            if (arr != null) {
                var matchedRun: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (cleanExpectedSha == null || obj.optString("head_sha", "").equals(cleanExpectedSha, ignoreCase = true)) {
                        matchedRun = obj
                        break
                    }
                }
                if (matchedRun != null) {
                    sawMatchingRun = true
                    lastUrl = matchedRun.optString("html_url", lastUrl)
                    val runId = matchedRun.optLong("id", 0L)
                    val status = matchedRun.optString("status", "")
                    lastMatchingStatus = status
                    val conclusion = matchedRun.optString("conclusion", "")
                    val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(1L)

                    if (status == "completed") {
                        return@withContext if (conclusion == "success") {
                            CiBuildVerification(
                                verified = true,
                                statusText = "GitHub Actions build succeeded (${elapsedSec}s).",
                                runUrl = lastUrl,
                                ciCompleted = true,
                                buildPassed = true,
                                hasWorkflowRun = true
                            )
                        } else {
                            val detail = if (runId > 0L) {
                                fetchFailedRunSummary(config, token, runId)
                            } else {
                                ""
                            }
                            val reasonText = buildString {
                                append("GitHub Actions বিল্ড ব্যর্থ হয়েছে (conclusion: ${conclusion.ifBlank { "failure" }})।")
                                if (detail.isNotBlank()) {
                                    append(" বিস্তারিত: $detail")
                                }
                                append(" আপনার ব্যাকআপ ব্রাঞ্চ সংরক্ষিত আছে।")
                            }
                            CiBuildVerification(
                                verified = false,
                                statusText = reasonText,
                                runUrl = lastUrl,
                                ciCompleted = true,
                                buildPassed = false,
                                hasWorkflowRun = true
                            )
                        }
                    } else {
                        onProgress("GitHub Actions build in progress ($status, ${elapsedSec}s)...")
                    }
                }
            }

            val elapsedMs = System.currentTimeMillis() - startedAt
            if (!sawMatchingRun && !workflowsChecked && elapsedMs >= minOf(30_000L, maxWaitMs / 2)) {
                workflowsChecked = true
                repoHasWorkflows = checkRepositoryHasWorkflows(config, token)
                if (!repoHasWorkflows) {
                    return@withContext CiBuildVerification(
                        verified = true,
                        statusText = "Code committed and read-back verified on ${config.branch}, but no GitHub Actions workflow exists in ${config.owner}/${config.repo} to run a remote build.",
                        runUrl = lastUrl,
                        ciCompleted = false,
                        buildPassed = false,
                        hasWorkflowRun = false
                    )
                }
                onProgress("Waiting for GitHub Actions workflow to start (${elapsedMs / 1000L}s)...")
            } else if (!sawMatchingRun) {
                onProgress("Waiting for GitHub Actions build run (${elapsedMs / 1000L}s)...")
            }
        }

        if (sawMatchingRun) {
            CiBuildVerification(
                verified = false,
                statusText = "GitHub Actions build did not finish within ${maxWaitMs / 1000L}s (still $lastMatchingStatus). Check the Actions run URL.",
                runUrl = lastUrl,
                ciCompleted = false,
                buildPassed = false,
                hasWorkflowRun = true
            )
        } else {
            CiBuildVerification(
                verified = false,
                statusText = if (repoHasWorkflows) {
                    "Code was committed, but GitHub Actions did not start a build run within ${maxWaitMs / 1000L}s."
                } else {
                    "Code committed, and no GitHub Actions workflow was found."
                },
                runUrl = lastUrl,
                ciCompleted = false,
                buildPassed = false,
                hasWorkflowRun = false
            )
        }
    }

    private fun checkRepositoryHasWorkflows(config: GitHubRepoConfig, token: String): Boolean {
        val req = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/workflows")
            .withGitHubHeaders(token)
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use true
                val json = JSONObject(resp.body?.string().orEmpty())
                json.optInt("total_count", 0) > 0
            }
        }.getOrDefault(true)
    }

    private fun fetchFailedRunSummary(
        config: GitHubRepoConfig,
        token: String,
        runId: Long
    ): String {
        val jobsReq = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/runs/$runId/jobs")
            .withGitHubHeaders(token)
            .get()
            .build()
        val jobsArr = runCatching {
            client.newCall(jobsReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                JSONObject(resp.body?.string().orEmpty()).optJSONArray("jobs")
            }
        }.getOrNull() ?: return ""

        for (i in 0 until jobsArr.length()) {
            val job = jobsArr.optJSONObject(i) ?: continue
            val jobConclusion = job.optString("conclusion", "")
            if (jobConclusion.equals("success", ignoreCase = true) || jobConclusion.equals("skipped", ignoreCase = true)) {
                continue
            }
            val jobName = job.optString("name", "build")
            val jobId = job.optLong("id", 0L)
            var failedStepName = ""
            val steps = job.optJSONArray("steps")
            if (steps != null) {
                for (s in 0 until steps.length()) {
                    val step = steps.optJSONObject(s) ?: continue
                    val stepConcl = step.optString("conclusion", "")
                    if (!stepConcl.equals("success", ignoreCase = true) && !stepConcl.equals("skipped", ignoreCase = true) && stepConcl.isNotBlank()) {
                        failedStepName = step.optString("name", "")
                        break
                    }
                }
            }
            val logSnippet = if (jobId > 0L) fetchJobErrorLogSnippet(config, token, jobId) else ""
            return buildString {
                append("Job '$jobName'")
                if (failedStepName.isNotBlank()) append(" / step '$failedStepName'")
                if (logSnippet.isNotBlank()) append(": $logSnippet")
            }
        }
        return ""
    }

    private fun fetchJobErrorLogSnippet(
        config: GitHubRepoConfig,
        token: String,
        jobId: Long
    ): String {
        val logReq = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/jobs/$jobId/logs")
            .withGitHubHeaders(token)
            .get()
            .build()
        return runCatching {
            client.newCall(logReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val text = resp.body?.string().orEmpty()
                val lines = text.lines()
                val errorLines = lines.filter { line ->
                    val l = line.trim()
                    l.contains("e: ") ||
                        l.contains("FAILURE:") ||
                        l.contains("What went wrong") ||
                        l.contains("Unresolved reference") ||
                        l.contains("No value passed") ||
                        l.contains("Conflicting overloads") ||
                        l.contains("Type mismatch") ||
                        l.contains("Cannot find a parameter") ||
                        l.contains("Compilation error") ||
                        l.contains("##[error]")
                }
                val chosen = if (errorLines.isNotEmpty()) {
                    errorLines.take(4)
                } else {
                    lines.takeLast(6)
                }
                chosen.joinToString(" | ") { it.trim().take(120) }.take(280)
            }
        }.getOrDefault("")
    }

    private fun getBranchHeadSha(config: GitHubRepoConfig, token: String): Result<String> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/git/ref/heads/${config.branch}")
            .withGitHubHeaders(token)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("GitHub branch '${config.branch}' not found (HTTP ${resp.code})")
            }
            JSONObject(body).getJSONObject("object").getString("sha")
        }
    }

    /**
     * Resolves the exact GitHub Release page (or fallback Actions run with APK artifact) for the
     * configured repository and verifies via HTTP that the `.apk` asset actually responds/downloads.
     */
    suspend fun resolveLatestApkReleaseOrBuild(
        config: GitHubRepoConfig,
        optionalToken: String? = null
    ): GitHubApkResolution = withContext(Dispatchers.IO) {
        val cleanOwner = config.owner.trim()
        val cleanRepo = config.repo.trim()
        val repoHtmlUrl = "https://github.com/$cleanOwner/$cleanRepo"
        if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
            return@withContext GitHubApkResolution.Unavailable(
                repoUrl = "",
                reason = "No GitHub repository (owner/repo) is connected yet."
            )
        }

        val token = optionalToken?.trim().orEmpty()
        fun Request.Builder.withOptionalGitHubHeaders(): Request.Builder = apply {
            header("Accept", "application/vnd.github+json")
            header("User-Agent", "JarvisAI-Android")
            if (token.isNotBlank()) {
                header("Authorization", "Bearer $token")
            }
        }

        // 1. Check published GitHub Releases for a real `.apk` asset
        val releasesReq = Request.Builder()
            .url("$baseUrl/repos/$cleanOwner/$cleanRepo/releases?per_page=10")
            .withOptionalGitHubHeaders()
            .get()
            .build()

        val releasesResult = runCatching {
            client.newCall(releasesReq).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }
        val (releasesCode, releasesBody) = releasesResult.getOrElse { err ->
            return@withContext GitHubApkResolution.Unavailable(
                repoUrl = repoHtmlUrl,
                reason = "Could not reach GitHub: ${err.localizedMessage ?: err.javaClass.simpleName}"
            )
        }

        if (releasesCode == 404) {
            return@withContext GitHubApkResolution.Unavailable(
                repoUrl = repoHtmlUrl,
                reason = "Repository $cleanOwner/$cleanRepo was not found (HTTP 404) or is private without a token."
            )
        }

        if (releasesCode in 200..299) {
            val releasesArr = runCatching { JSONArray(releasesBody) }.getOrDefault(JSONArray())
            for (i in 0 until releasesArr.length()) {
                val rel = releasesArr.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val assets = rel.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val assetName = asset.optString("name", "").trim()
                    val downloadUrl = asset.optString("browser_download_url", "").trim()
                    if (assetName.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotBlank()) {
                        val releaseHtml = rel.optString("html_url", "$repoHtmlUrl/releases").trim()
                        val tag = rel.optString("tag_name", "latest").trim()
                        val title = rel.optString("name", tag).ifBlank { tag }
                        val size = asset.optLong("size", 0L)
                        val verified = verifyApkDownloadReachable(downloadUrl, token)
                        return@withContext GitHubApkResolution.ReleaseReady(
                            releasePageUrl = releaseHtml,
                            directApkUrl = downloadUrl,
                            releaseTag = tag,
                            releaseTitle = title,
                            apkFileName = assetName,
                            sizeBytes = size,
                            downloadVerified = verified
                        )
                    }
                }
            }
        }

        // 2. If no GitHub Release with `.apk` exists yet, check latest successful Actions build artifact
        val runsReq = Request.Builder()
            .url("$baseUrl/repos/$cleanOwner/$cleanRepo/actions/runs?status=completed&per_page=8")
            .withOptionalGitHubHeaders()
            .get()
            .build()

        val runsJson = runCatching {
            client.newCall(runsReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                JSONObject(resp.body?.string().orEmpty()).optJSONArray("workflow_runs")
            }
        }.getOrNull()

        if (runsJson != null) {
            for (i in 0 until runsJson.length()) {
                val runObj = runsJson.optJSONObject(i) ?: continue
                if (!runObj.optString("conclusion").equals("success", ignoreCase = true)) continue
                val runId = runObj.optLong("id", 0L)
                val runHtmlUrl = runObj.optString("html_url", "$repoHtmlUrl/actions").trim()
                if (runId <= 0L) continue

                val artReq = Request.Builder()
                    .url("$baseUrl/repos/$cleanOwner/$cleanRepo/actions/runs/$runId/artifacts")
                    .withOptionalGitHubHeaders()
                    .get()
                    .build()
                val artifactsArr = runCatching {
                    client.newCall(artReq).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        JSONObject(resp.body?.string().orEmpty()).optJSONArray("artifacts")
                    }
                }.getOrNull() ?: continue

                for (a in 0 until artifactsArr.length()) {
                    val art = artifactsArr.optJSONObject(a) ?: continue
                    val expired = art.optBoolean("expired", false)
                    val artName = art.optString("name", "").trim()
                    if (!expired && artName.contains("apk", ignoreCase = true)) {
                        return@withContext GitHubApkResolution.ActionsArtifactOnly(
                            actionsRunUrl = runHtmlUrl,
                            artifactName = artName,
                            sizeBytes = art.optLong("size_in_bytes", 0L)
                        )
                    }
                }
            }
        }

        GitHubApkResolution.Unavailable(
            repoUrl = repoHtmlUrl,
            reason = "No published .apk Release or completed APK build artifact was found yet in $cleanOwner/$cleanRepo."
        )
    }

    private fun verifyApkDownloadReachable(downloadUrl: String, token: String): Boolean {
        return runCatching {
            val headReq = Request.Builder()
                .url(downloadUrl)
                .apply {
                    header("User-Agent", "JarvisAI-Android")
                    if (token.isNotBlank()) header("Authorization", "Bearer $token")
                }
                .head()
                .build()
            client.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: 1L
                    return@runCatching len > 0L
                }
                if (resp.code == 405 || resp.code == 403) {
                    val rangeReq = Request.Builder()
                        .url(downloadUrl)
                        .header("Range", "bytes=0-1")
                        .header("User-Agent", "JarvisAI-Android")
                        .apply {
                            if (token.isNotBlank()) header("Authorization", "Bearer $token")
                        }
                        .get()
                        .build()
                    client.newCall(rangeReq).execute().use { rangeResp ->
                        return@runCatching rangeResp.isSuccessful || rangeResp.code == 206
                    }
                }
                false
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val API_BASE = "https://api.github.com"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
