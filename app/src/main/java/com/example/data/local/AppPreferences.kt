package com.example.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val darkHudTheme: Boolean = true,
    val autoSpeakReplies: Boolean = true,
    val continuousVoiceMode: Boolean = true,
    val liveVoiceMode: Boolean = true,
    val speechRate: Float = 1.0f,
    val voiceSensitivity: Float = 0.75f,
    val patientListeningEnabled: Boolean = true,
    val askBeforeOnlineSearch: Boolean = true,
    val askBeforeExternalApp: Boolean = true,
    val verifiedModelId: String = "",
    val verifiedLiveModelId: String = "",
    val verifiedImageModelId: String = "",
    val verifiedVideoModelId: String = "",
    val gamesGitHubRepo: String = "",
    val hasShownWelcome: Boolean = false
)

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_ai_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings = UserSettings(
        darkHudTheme = prefs.getBoolean(KEY_DARK_HUD, true),
        autoSpeakReplies = prefs.getBoolean(KEY_AUTO_SPEAK, true),
        continuousVoiceMode = prefs.getBoolean(KEY_CONTINUOUS_VOICE, true),
        liveVoiceMode = prefs.getBoolean(KEY_LIVE_VOICE_MODE, true),
        speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f),
        voiceSensitivity = prefs.getFloat(KEY_VOICE_SENSITIVITY, 0.75f).coerceIn(0.1f, 1.0f),
        patientListeningEnabled = prefs.getBoolean(KEY_PATIENT_LISTENING, true),
        askBeforeOnlineSearch = prefs.getBoolean(KEY_ASK_ONLINE, true),
        askBeforeExternalApp = prefs.getBoolean(KEY_ASK_EXTERNAL, true),
        verifiedModelId = prefs.getString(KEY_VERIFIED_MODEL, "").orEmpty(),
        verifiedLiveModelId = prefs.getString(KEY_VERIFIED_LIVE_MODEL, "").orEmpty(),
        verifiedImageModelId = prefs.getString(KEY_VERIFIED_IMAGE_MODEL, "").orEmpty(),
        verifiedVideoModelId = prefs.getString(KEY_VERIFIED_VIDEO_MODEL, "").orEmpty(),
        gamesGitHubRepo = prefs.getString(KEY_GAMES_GITHUB_REPO, "").orEmpty(),
        hasShownWelcome = prefs.getBoolean(KEY_HAS_SHOWN_WELCOME, false)
    )

    fun setDarkHudTheme(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_HUD, enabled).apply()
        _settings.value = _settings.value.copy(darkHudTheme = enabled)
    }

    fun setAutoSpeakReplies(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SPEAK, enabled).apply()
        _settings.value = _settings.value.copy(autoSpeakReplies = enabled)
    }

    fun setContinuousVoiceMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONTINUOUS_VOICE, enabled).apply()
        _settings.value = _settings.value.copy(continuousVoiceMode = enabled)
    }

    fun setLiveVoiceMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LIVE_VOICE_MODE, enabled).apply()
        _settings.value = _settings.value.copy(liveVoiceMode = enabled)
    }

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 1.6f)
        prefs.edit().putFloat(KEY_SPEECH_RATE, clamped).apply()
        _settings.value = _settings.value.copy(speechRate = clamped)
    }

    fun setVoiceSensitivity(sensitivity: Float) {
        val clamped = sensitivity.coerceIn(0.1f, 1.0f)
        prefs.edit().putFloat(KEY_VOICE_SENSITIVITY, clamped).apply()
        _settings.value = _settings.value.copy(voiceSensitivity = clamped)
    }

    fun setPatientListeningEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PATIENT_LISTENING, enabled).apply()
        _settings.value = _settings.value.copy(patientListeningEnabled = enabled)
    }

    fun setAskBeforeOnlineSearch(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ASK_ONLINE, enabled).apply()
        _settings.value = _settings.value.copy(askBeforeOnlineSearch = enabled)
    }

    fun setAskBeforeExternalApp(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ASK_EXTERNAL, enabled).apply()
        _settings.value = _settings.value.copy(askBeforeExternalApp = enabled)
    }

    fun setVerifiedModelId(modelId: String) {
        prefs.edit().putString(KEY_VERIFIED_MODEL, modelId.trim()).apply()
        _settings.value = _settings.value.copy(verifiedModelId = modelId.trim())
    }

    fun setVerifiedLiveModelId(modelId: String) {
        prefs.edit().putString(KEY_VERIFIED_LIVE_MODEL, modelId.trim()).apply()
        _settings.value = _settings.value.copy(verifiedLiveModelId = modelId.trim())
    }

    fun setVerifiedImageModelId(modelId: String) {
        prefs.edit().putString(KEY_VERIFIED_IMAGE_MODEL, modelId.trim()).apply()
        _settings.value = _settings.value.copy(verifiedImageModelId = modelId.trim())
    }

    fun setVerifiedVideoModelId(modelId: String) {
        prefs.edit().putString(KEY_VERIFIED_VIDEO_MODEL, modelId.trim()).apply()
        _settings.value = _settings.value.copy(verifiedVideoModelId = modelId.trim())
    }

    fun setGamesGitHubRepo(repoName: String) {
        val cleaned = repoName.trim()
        prefs.edit().putString(KEY_GAMES_GITHUB_REPO, cleaned).apply()
        _settings.value = _settings.value.copy(gamesGitHubRepo = cleaned)
    }

    fun markWelcomeShown() {
        prefs.edit().putBoolean(KEY_HAS_SHOWN_WELCOME, true).apply()
        _settings.value = _settings.value.copy(hasShownWelcome = true)
    }

    companion object {
        private const val KEY_DARK_HUD = "dark_hud"
        private const val KEY_AUTO_SPEAK = "auto_speak"
        private const val KEY_CONTINUOUS_VOICE = "continuous_voice"
        private const val KEY_LIVE_VOICE_MODE = "live_voice_mode"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_VOICE_SENSITIVITY = "voice_sensitivity"
        private const val KEY_PATIENT_LISTENING = "patient_listening_enabled"
        private const val KEY_ASK_ONLINE = "ask_online"
        private const val KEY_ASK_EXTERNAL = "ask_external"
        private const val KEY_VERIFIED_MODEL = "verified_model_id"
        private const val KEY_VERIFIED_LIVE_MODEL = "verified_live_model_id"
        private const val KEY_VERIFIED_IMAGE_MODEL = "verified_image_model_id"
        private const val KEY_VERIFIED_VIDEO_MODEL = "verified_video_model_id"
        private const val KEY_GAMES_GITHUB_REPO = "games_github_repo"
        private const val KEY_HAS_SHOWN_WELCOME = "has_shown_welcome"
    }
}
