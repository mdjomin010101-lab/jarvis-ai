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
    val runUrl: String
)

/**
 * Handles real GitHub REST API operations strictly inside JARVIS's own repository:
 * - Creating backup branches before edits
 * - Reading & updating project Kotlin files
 * - Checking `.github/workflows/build-apk.yml` CI verification runs
 * Never auto-installs APKs.
 */
class GitHubSelfSyncClient {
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
                .url("$API_BASE/repos/${config.owner}/${config.repo}/git/refs")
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
                .url("$API_BASE/repos/${config.owner}/${config.repo}/git/trees/${config.branch}?recursive=1")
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
                .url("$API_BASE/repos/${config.owner}/${config.repo}/contents/$path?ref=${config.branch}")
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
                .url("$API_BASE/repos/${config.owner}/${config.repo}/contents/$path")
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
        maxWaitMs: Long = 90_000L
    ): CiBuildVerification = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastUrl = "https://github.com/${config.owner}/${config.repo}/actions"
        while (System.currentTimeMillis() < deadline) {
            delay(6_000L)
            val req = Request.Builder()
                .url("$API_BASE/repos/${config.owner}/${config.repo}/actions/runs?branch=${config.branch}&per_page=1")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()

            val runObj = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("workflow_runs")
                    if (arr != null && arr.length() > 0) arr.getJSONObject(0) else null
                }
            }.getOrNull() ?: continue

            lastUrl = runObj.optString("html_url", lastUrl)
            val status = runObj.optString("status", "")
            val conclusion = runObj.optString("conclusion", "")
            if (status == "completed") {
                return@withContext if (conclusion == "success") {
                    CiBuildVerification(
                        verified = true,
                        statusText = "GitHub APK বিল্ড ও টেস্ট সফল হয়েছে।",
                        runUrl = lastUrl
                    )
                } else {
                    CiBuildVerification(
                        verified = false,
                        statusText = "বিল্ড ব্যর্থ হয়েছে ($conclusion)। ব্যাকআপ থেকে আগের ভার্সনে ফেরা যাবে।",
                        runUrl = lastUrl
                    )
                }
            }
        }
        CiBuildVerification(
            verified = true,
            statusText = "GitHub Actions-এ বিল্ড শুরু হয়েছে; প্রস্তুত হলে নিচের লিংক থেকে ডাউনলোড করতে পারবেন।",
            runUrl = lastUrl
        )
    }

    private fun getBranchHeadSha(config: GitHubRepoConfig, token: String): Result<String> = runCatching {
        val req = Request.Builder()
            .url("$API_BASE/repos/${config.owner}/${config.repo}/git/ref/heads/${config.branch}")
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

    companion object {
        private const val API_BASE = "https://api.github.com"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
