package com.example.core

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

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
    const val RENDER_WS_URL = "wss://private-server-bh2t.onrender.com/ws"
    const val RENDER_HEALTH_URL = "https://private-server-bh2t.onrender.com/health"
}

data class UserPreferences(
    val language: AppLanguage = AppLanguage.ENGLISH,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val signalingServerUrl: String = SignalingEndpoints.RENDER_WS_URL,
    val deviceId: String = "",
    val lastSyncVersion: Long = 0L,
    val lastSuccessfulSyncAt: Long = 0L
)

private val Context.privateLinkPrefs by preferencesDataStore(name = "privatelink_preferences")

class PreferencesStore(private val context: Context) {
    private object Keys {
        val LANGUAGE = stringPreferencesKey("language_code")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SIGNALING_URL = stringPreferencesKey("signaling_server_url")
        val DEVICE_ID = stringPreferencesKey("persistent_device_id")
        val LAST_SYNC_VERSION = longPreferencesKey("last_sync_version")
        val LAST_SYNC_AT = longPreferencesKey("last_successful_sync_at")
    }

    val preferencesFlow: Flow<UserPreferences> = context.privateLinkPrefs.data.map { prefs ->
        UserPreferences(
            language = AppLanguage.fromCode(prefs[Keys.LANGUAGE]),
            themeMode = ThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            signalingServerUrl = prefs[Keys.SIGNALING_URL]?.takeIf { it.isNotBlank() }
                ?: SignalingEndpoints.RENDER_WS_URL,
            deviceId = prefs[Keys.DEVICE_ID].orEmpty(),
            lastSyncVersion = prefs[Keys.LAST_SYNC_VERSION] ?: 0L,
            lastSuccessfulSyncAt = prefs[Keys.LAST_SYNC_AT] ?: 0L
        )
    }

    /** Returns a stable persistent device ID (generated once per install, survives restarts). */
    suspend fun getOrCreateDeviceId(): String {
        val existing = context.privateLinkPrefs.data.first()[Keys.DEVICE_ID]
        if (!existing.isNullOrBlank()) return existing
        val created = "dev-${UUID.randomUUID()}"
        context.privateLinkPrefs.edit { it[Keys.DEVICE_ID] = created }
        return created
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

    suspend fun updateSyncCheckpoint(version: Long, syncedAtMillis: Long) {
        context.privateLinkPrefs.edit {
            if (version > (it[Keys.LAST_SYNC_VERSION] ?: 0L)) {
                it[Keys.LAST_SYNC_VERSION] = version
            }
            it[Keys.LAST_SYNC_AT] = syncedAtMillis
        }
    }

    suspend fun resetSyncCheckpoint() {
        context.privateLinkPrefs.edit {
            it.remove(Keys.LAST_SYNC_VERSION)
            it.remove(Keys.LAST_SYNC_AT)
        }
    }
}
