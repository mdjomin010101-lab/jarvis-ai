package com.example.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedLoginCredentials(
    val email: String,
    val password: String
)

/**
 * Encrypts saved login credentials (email + password) with Android Keystore AES-GCM.
 * SECURITY: Never logs, prints, or returns credential values inside error messages or toString().
 */
class LoginCredentialStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasSavedCredentials(): Boolean {
        return !prefs.getString(KEY_EMAIL_CIPHER, null).isNullOrBlank() &&
            !prefs.getString(KEY_PASS_CIPHER, null).isNullOrBlank()
    }

    fun saveCredentials(email: String, password: String): Boolean {
        val cleanEmail = email.trim()
        if (cleanEmail.isBlank() || password.isBlank()) return false
        return runCatching {
            val emailEnc = encryptValue(cleanEmail)
            val passEnc = encryptValue(password)
            prefs.edit()
                .putString(KEY_EMAIL_IV, emailEnc.first)
                .putString(KEY_EMAIL_CIPHER, emailEnc.second)
                .putString(KEY_PASS_IV, passEnc.first)
                .putString(KEY_PASS_CIPHER, passEnc.second)
                .commit()
        }.getOrDefault(false)
    }

    fun getCredentials(): SavedLoginCredentials? {
        val emailIv = prefs.getString(KEY_EMAIL_IV, null)
        val emailCipher = prefs.getString(KEY_EMAIL_CIPHER, null)
        val passIv = prefs.getString(KEY_PASS_IV, null)
        val passCipher = prefs.getString(KEY_PASS_CIPHER, null)
        if (emailIv.isNullOrBlank() || emailCipher.isNullOrBlank() || passIv.isNullOrBlank() || passCipher.isNullOrBlank()) {
            return null
        }
        return runCatching {
            val email = decryptValue(emailIv, emailCipher)
            val password = decryptValue(passIv, passCipher)
            if (email.isBlank() || password.isBlank()) null else SavedLoginCredentials(email, password)
        }.getOrNull()
    }

    fun clearCredentials() {
        prefs.edit().clear().commit()
    }

    private fun encryptValue(plainText: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val cipherB64 = Base64.encodeToString(
            cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8)),
            Base64.NO_WRAP
        )
        return ivB64 to cipherB64
    }

    private fun decryptValue(ivB64: String, cipherB64: String): String {
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val encrypted = Base64.decode(cipherB64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_LENGTH, iv))
        return String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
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
        private const val KEY_ALIAS = "jarvis_saved_login_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        private const val PREFS_NAME = "jarvis_saved_login_prefs"
        private const val KEY_EMAIL_IV = "login_email_iv"
        private const val KEY_EMAIL_CIPHER = "login_email_cipher"
        private const val KEY_PASS_IV = "login_pass_iv"
        private const val KEY_PASS_CIPHER = "login_pass_cipher"
    }
}
