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

class SecureKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _hasApiKey = MutableStateFlow(false)
    val hasApiKey: StateFlow<Boolean> = _hasApiKey.asStateFlow()

    @Volatile
    private var inMemoryTestKey: String? = null

    internal fun setApiKeyForTest(rawKey: String) {
        inMemoryTestKey = rawKey.trim().takeIf { it.isNotEmpty() }
        _hasApiKey.value = inMemoryTestKey != null
    }

    init {
        // Only report hasApiKey = true if the encrypted key can actually be decrypted!
        val check = getApiKeyResult()
        if (check.isFailure && readEncryptedBlob() != null) {
            clearApiKey()
        } else {
            _hasApiKey.value = check.isSuccess
        }
    }

    fun saveApiKey(rawKey: String): Result<Unit> {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("অনুগ্রহ করে একটি বৈধ Gemini API Key লিখুন।"))
        }
        return runCatching {
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))

            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val cipherB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)

            val saved = prefs.edit()
                .putString(KEY_IV, ivB64)
                .putString(KEY_CIPHER, cipherB64)
                .commit()

            if (!saved) {
                error("লোকাল স্টোরেজে Key লেখা যায়নি।")
            }

            // Verify round-trip read immediately so we never report false success
            val roundTrip = getApiKeyResult().getOrThrow()
            if (roundTrip != trimmed) {
                error("সংরক্ষিত Key যাচাই করা যায়নি।")
            }
            _hasApiKey.value = true
        }
    }

    fun getApiKeyResult(): Result<String> {
        inMemoryTestKey?.let { return Result.success(it) }
        val (ivB64, cipherB64) = readEncryptedBlob()
            ?: return Result.failure(IllegalStateException("Settings-এ API Key দিন।"))

        return runCatching {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val encrypted = Base64.decode(cipherB64, Base64.NO_WRAP)
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            val plain = String(cipher.doFinal(encrypted), StandardCharsets.UTF_8).trim()
            if (plain.isEmpty()) {
                error("সংরক্ষিত API Key খালি পাওয়া গেছে। Settings-এ আবার দিন।")
            }
            plain
        }.recoverCatching { err ->
            throw IllegalStateException(
                "সংরক্ষিত API Key পড়া যায়নি (${err.javaClass.simpleName})। Settings-এ আবার সেভ করুন।"
            )
        }
    }

    fun clearApiKey() {
        prefs.edit()
            .remove(KEY_IV)
            .remove(KEY_CIPHER)
            .commit()
        _hasApiKey.value = false
    }

    private fun readEncryptedBlob(): Pair<String, String>? {
        val iv = prefs.getString(KEY_IV, null)
        val cipher = prefs.getString(KEY_CIPHER, null)
        return if (!iv.isNullOrBlank() && !cipher.isNullOrBlank()) iv to cipher else null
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
        private const val KEY_ALIAS = "jarvis_gemini_api_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        private const val PREFS_NAME = "jarvis_secure_keystore_prefs"
        private const val KEY_IV = "gemini_key_iv"
        private const val KEY_CIPHER = "gemini_key_cipher"
    }
}
