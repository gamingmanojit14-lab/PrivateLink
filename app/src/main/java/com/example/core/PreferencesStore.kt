package com.example.core

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class AppLanguage(val code: String) {
    ENGLISH("en"),
    BENGALI("bn");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code == code } ?: ENGLISH
    }
}

enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

object SignalingEndpoints {
    const val RENDER_WS_URL = "wss://private-server-bh2t.onrender.com"
    const val RENDER_HEALTH_URL = "https://private-server-bh2t.onrender.com/health"
}

data class UserPreferences(
    val language: AppLanguage = AppLanguage.ENGLISH,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val signalingServerUrl: String = SignalingEndpoints.RENDER_WS_URL
)

private val Context.privateLinkPrefs by preferencesDataStore(name = "privatelink_preferences")

class PreferencesStore(private val context: Context) {
    private object Keys {
        val LANGUAGE = stringPreferencesKey("language_code")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SIGNALING_URL = stringPreferencesKey("signaling_server_url")
    }

    val preferencesFlow: Flow<UserPreferences> = context.privateLinkPrefs.data.map { prefs ->
        UserPreferences(
            language = AppLanguage.fromCode(prefs[Keys.LANGUAGE]),
            themeMode = ThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            signalingServerUrl = prefs[Keys.SIGNALING_URL]?.takeIf { it.isNotBlank() }
                ?: SignalingEndpoints.RENDER_WS_URL
        )
    }

    suspend fun setLanguage(language: AppLanguage) {
        context.privateLinkPrefs.edit { it[Keys.LANGUAGE] = language.code }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.privateLinkPrefs.edit { it[Keys.THEME_MODE] = mode.key }
    }

    suspend fun setSignalingServerUrl(url: String) {
        context.privateLinkPrefs.edit { it[Keys.SIGNALING_URL] = url.trim() }
    }
}
