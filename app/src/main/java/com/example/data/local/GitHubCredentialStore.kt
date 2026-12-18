package com.example.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class GitHubRepoConfig(
    val owner: String = "",
    val repo: String = "",
    val branch: String = "main",
    val hasToken: Boolean = false
) {
    val repoFullName: String
        get() = if (owner.isNotBlank() && repo.isNotBlank()) "$owner/$repo" else ""

    val hasRepoTarget: Boolean
        get() = owner.isNotBlank() && repo.isNotBlank()

    val isConfigured: Boolean
        get() = owner.isNotBlank() && repo.isNotBlank() && hasToken
}

/**
 * Encrypts the GitHub Personal Access Token using Android Keystore (AES-GCM)
 * so JARVIS can create backup branches and commit self-updates strictly inside the
 * owner's own repository when instructed or approved.
 */
class GitHubCredentialStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfigInternal())
    val config: StateFlow<GitHubRepoConfig> = _config.asStateFlow()

    fun saveRepoAndToken(
        repoFullName: String,
        rawToken: String,
        branch: String = ""
    ): Result<GitHubRepoConfig> {
        val parsed = parseOwnerAndRepo(repoFullName)
            ?: return Result.failure(
                IllegalArgumentException("Enter the repository in the format username/repo (e.g. octocat/jarvis-ai).")
            )
        val effectiveBranch = branch.trim()
            .ifBlank { _config.value.branch.ifBlank { "main" } }
        return saveConfig(
            owner = parsed.first,
            repo = parsed.second,
            branch = effectiveBranch,
            rawToken = rawToken
        )
    }

    fun saveConfig(
        owner: String,
        repo: String,
        branch: String,
        rawToken: String
    ): Result<GitHubRepoConfig> {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanBranch = branch.trim().ifBlank { "main" }
        val cleanToken = rawToken.trim()

        if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
            return Result.failure(IllegalArgumentException("Enter a valid GitHub repository in username/repo format."))
        }

        val hasExistingToken = getTokenResult().isSuccess
        if (cleanToken.isBlank() && !hasExistingToken) {
            return Result.failure(IllegalArgumentException("Please enter your GitHub personal access token."))
        }

        return runCatching {
            val edit = prefs.edit()
                .putString(KEY_OWNER, cleanOwner)
                .putString(KEY_REPO, cleanRepo)
                .putString(KEY_BRANCH, cleanBranch)

            if (cleanToken.isNotBlank()) {
                val secretKey = getOrCreateSecretKey()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
                val cipherB64 = Base64.encodeToString(
                    cipher.doFinal(cleanToken.toByteArray(StandardCharsets.UTF_8)),
                    Base64.NO_WRAP
                )
                edit.putString(KEY_TOKEN_IV, ivB64)
                    .putString(KEY_TOKEN_CIPHER, cipherB64)
            }
            if (!edit.commit()) {
                error("Could not persist GitHub credentials to local storage.")
            }
            if (cleanToken.isNotBlank()) {
                val roundTrip = getTokenResult().getOrThrow()
                if (roundTrip != cleanToken) {
                    error("Encrypted GitHub token verification failed.")
                }
            }
            val updated = loadConfigInternal()
            _config.value = updated
            updated
        }
    }

    fun updateBranch(branch: String) {
        val cleanBranch = branch.trim()
        if (cleanBranch.isBlank()) return
        prefs.edit().putString(KEY_BRANCH, cleanBranch).commit()
        _config.value = loadConfigInternal()
    }

    fun getTokenResult(): Result<String> {
        val ivB64 = prefs.getString(KEY_TOKEN_IV, null)
        val cipherB64 = prefs.getString(KEY_TOKEN_CIPHER, null)
        if (ivB64.isNullOrBlank() || cipherB64.isNullOrBlank()) {
            return Result.failure(IllegalStateException("GitHub personal access token is not saved."))
        }
        return runCatching {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val encrypted = Base64.decode(cipherB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_LENGTH, iv))
            val plain = String(cipher.doFinal(encrypted), StandardCharsets.UTF_8).trim()
            if (plain.isEmpty()) {
                error("Saved GitHub token is empty.")
            }
            plain
        }
    }

    fun clearConfig() {
        prefs.edit().clear().commit()
        _config.value = GitHubRepoConfig()
    }

    private fun loadConfigInternal(): GitHubRepoConfig {
        val owner = prefs.getString(KEY_OWNER, "").orEmpty()
        val repo = prefs.getString(KEY_REPO, "").orEmpty()
        val branch = prefs.getString(KEY_BRANCH, "main").orEmpty().ifBlank { "main" }
        val hasToken = getTokenResult().isSuccess
        return GitHubRepoConfig(
            owner = owner,
            repo = repo,
            branch = branch,
            hasToken = hasToken
        )
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "jarvis_github_pat_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        private const val PREFS_NAME = "jarvis_github_repo_prefs"
        private const val KEY_OWNER = "gh_owner"
        private const val KEY_REPO = "gh_repo"
        private const val KEY_BRANCH = "gh_branch"
        private const val KEY_TOKEN_IV = "gh_token_iv"
        private const val KEY_TOKEN_CIPHER = "gh_token_cipher"

        fun parseOwnerAndRepo(raw: String): Pair<String, String>? {
            var cleaned = raw.trim()
            if (cleaned.isBlank()) return null
            cleaned = cleaned
                .removePrefix("https://github.com/")
                .removePrefix("http://github.com/")
                .removePrefix("github.com/")
                .trim('/')
            if (cleaned.endsWith(".git", ignoreCase = true)) {
                cleaned = cleaned.dropLast(4)
            }
            val parts = cleaned.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size != 2) return null
            val owner = parts[0]
            val repo = parts[1]
            if (owner.any { it.isWhitespace() } || repo.any { it.isWhitespace() }) return null
            return owner to repo
        }
    }
}
