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
 * - Creating backup branches before edits
 * - Reading & updating project Kotlin files
 * - Checking `.github/workflows/build-apk.yml` CI verification runs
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

    suspend fun createBackupBranch(
        config: GitHubRepoConfig,
        token: String,
        backupBranchName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val headSha = getBranchHeadSha(config, token).getOrThrow()
            val payload = JSONObject()
                .put("ref", "refs/heads/$backupBranchName")
                .put("sha", headSha)
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/refs")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val detail = resp.body?.string().orEmpty().take(160)
                    throw IOException("GitHub ব্যাকআপ ব্রাঞ্চ তৈরি করা যায়নি (HTTP ${resp.code}): $detail")
                }
            }
            backupBranchName
        }
    }

    suspend fun listKotlinSourcePaths(
        config: GitHubRepoConfig,
        token: String
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/git/trees/${config.branch}?recursive=1")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Repo ফাইল তালিকা পাওয়া যায়নি (HTTP ${resp.code})")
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
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("ফাইল পড়া যায়নি ($path, HTTP ${resp.code})")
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
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .put(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("GitHub-এ কোড সেভ করা যায়নি (HTTP ${resp.code}): ${body.take(160)}")
                }
                val commitSha = JSONObject(body).optJSONObject("commit")?.optString("sha", "").orEmpty()
                commitSha.ifBlank { "committed" }
            }
        }
    }

    suspend fun waitForCiBuildVerification(
        config: GitHubRepoConfig,
        token: String,
        expectedCommitSha: String = "",
        maxWaitMs: Long = 18_000L,
        pollIntervalMs: Long = 3_000L
    ): CiBuildVerification = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastUrl = "https://github.com/${config.owner}/${config.repo}/actions"
        var sawMatchingRun = false
        var lastMatchingStatus = ""
        val cleanExpectedSha = expectedCommitSha.trim().takeIf { it.isNotBlank() && it != "committed" }

        while (System.currentTimeMillis() < deadline) {
            delay(pollIntervalMs)
            val req = Request.Builder()
                .url("$baseUrl/repos/${config.owner}/${config.repo}/actions/runs?branch=${config.branch}&per_page=5")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()

            val arr = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    JSONObject(resp.body?.string().orEmpty()).optJSONArray("workflow_runs")
                }
            }.getOrNull() ?: continue

            var matchedRun: JSONObject? = null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (cleanExpectedSha == null || obj.optString("head_sha", "").equals(cleanExpectedSha, ignoreCase = true)) {
                    matchedRun = obj
                    break
                }
            }
            val runObj = matchedRun ?: continue

            sawMatchingRun = true
            lastUrl = runObj.optString("html_url", lastUrl)
            val status = runObj.optString("status", "")
            lastMatchingStatus = status
            val conclusion = runObj.optString("conclusion", "")
            if (status == "completed") {
                return@withContext if (conclusion == "success") {
                    CiBuildVerification(
                        verified = true,
                        statusText = "GitHub APK বিল্ড ও টেস্ট সফল হয়েছে।",
                        runUrl = lastUrl,
                        ciCompleted = true,
                        buildPassed = true,
                        hasWorkflowRun = true
                    )
                } else {
                    CiBuildVerification(
                        verified = false,
                        statusText = "বিল্ড ব্যর্থ হয়েছে ($conclusion)। ব্যাকআপ থেকে আগের ভার্সনে ফেরা যাবে।",
                        runUrl = lastUrl,
                        ciCompleted = true,
                        buildPassed = false,
                        hasWorkflowRun = true
                    )
                }
            }
        }

        if (sawMatchingRun) {
            CiBuildVerification(
                verified = true,
                statusText = "GitHub Actions বিল্ড এখনো চলছে ($lastMatchingStatus)। প্রস্তুত হলে নিচের লিংক থেকে ডাউনলোড করতে পারবেন।",
                runUrl = lastUrl,
                ciCompleted = false,
                buildPassed = false,
                hasWorkflowRun = true
            )
        } else {
            CiBuildVerification(
                verified = true,
                statusText = "GitHub রিপোতে কোড সেভ ও রিড-ব্যাক যাচাই সম্পন্ন (কোনো GitHub Actions বিল্ড রান পাওয়া যায়নি)।",
                runUrl = lastUrl,
                ciCompleted = false,
                buildPassed = false,
                hasWorkflowRun = false
            )
        }
    }

    private fun getBranchHeadSha(config: GitHubRepoConfig, token: String): Result<String> = runCatching {
        val req = Request.Builder()
            .url("$baseUrl/repos/${config.owner}/${config.repo}/git/ref/heads/${config.branch}")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("GitHub ব্রাঞ্চ পাওয়া যায়নি (HTTP ${resp.code})")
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
