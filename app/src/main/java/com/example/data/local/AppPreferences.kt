package com.example.data.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val darkHudTheme: Boolean = true,
    val autoSpeakReplies: Boolean = true,
    val speechRate: Float = 1.0f,
    val askBeforeOnlineSearch: Boolean = true,
    val askBeforeExternalApp: Boolean = true
)

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_ai_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings = UserSettings(
        darkHudTheme = prefs.getBoolean(KEY_DARK_HUD, true),
        autoSpeakReplies = prefs.getBoolean(KEY_AUTO_SPEAK, true),
        speechRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f),
        askBeforeOnlineSearch = prefs.getBoolean(KEY_ASK_ONLINE, true),
        askBeforeExternalApp = prefs.getBoolean(KEY_ASK_EXTERNAL, true)
    )

    fun setDarkHudTheme(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_HUD, enabled).apply()
        _settings.value = _settings.value.copy(darkHudTheme = enabled)
    }

    fun setAutoSpeakReplies(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SPEAK, enabled).apply()
        _settings.value = _settings.value.copy(autoSpeakReplies = enabled)
    }

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 1.6f)
        prefs.edit().putFloat(KEY_SPEECH_RATE, clamped).apply()
        _settings.value = _settings.value.copy(speechRate = clamped)
    }

    fun setAskBeforeOnlineSearch(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ASK_ONLINE, enabled).apply()
        _settings.value = _settings.value.copy(askBeforeOnlineSearch = enabled)
    }

    fun setAskBeforeExternalApp(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ASK_EXTERNAL, enabled).apply()
        _settings.value = _settings.value.copy(askBeforeExternalApp = enabled)
    }

    companion object {
        private const val KEY_DARK_HUD = "dark_hud"
        private const val KEY_AUTO_SPEAK = "auto_speak"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_ASK_ONLINE = "ask_online"
        private const val KEY_ASK_EXTERNAL = "ask_external"
    }
}
