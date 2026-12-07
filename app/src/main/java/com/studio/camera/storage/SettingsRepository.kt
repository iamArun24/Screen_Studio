package com.studio.camera.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.studioDataStore: DataStore<Preferences> by preferencesDataStore(name = "studio_camera_prefs")

enum class ThemeMode { SYSTEM, DARK, LIGHT }
enum class PreferredConnection { USB, WIFI }
enum class QualityMode { AUTO_BEST, MANUAL }
enum class StorageLocation { APP_PRIVATE, APP_MOVIES }
enum class CodecPreference { AUTO_HEVC_IF_SUPPORTED, H264_ONLY }

data class AppSettings(
    val onboardingCompleted: Boolean = false,
    val oemGuideShown: Boolean = false,
    val defaultQualityMode: QualityMode = QualityMode.AUTO_BEST,
    val defaultConnection: PreferredConnection = PreferredConnection.USB,
    val previewResolution: String = "720p",
    val previewFps: Int = 30,
    val codecPreference: CodecPreference = CodecPreference.AUTO_HEVC_IF_SUPPORTED,
    val storageLocation: StorageLocation = StorageLocation.APP_PRIVATE,
    val keepScreenOn: Boolean = true,
    val autoDeleteAfterTransfer: Boolean = false,
    val micSyncTrackEnabled: Boolean = false,
    val autoThermalProtection: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.DARK,
    val lastWifiHost: String = "",
    val lastWifiPort: Int = 8765,
    val lastPairingToken: String = "",
    val lastSessionId: String = ""
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val OEM_GUIDE_SHOWN = booleanPreferencesKey("oem_guide_shown")
        val QUALITY_MODE = stringPreferencesKey("quality_mode")
        val DEFAULT_CONNECTION = stringPreferencesKey("default_connection")
        val PREVIEW_RESOLUTION = stringPreferencesKey("preview_resolution")
        val PREVIEW_FPS = intPreferencesKey("preview_fps")
        val CODEC_PREFERENCE = stringPreferencesKey("codec_preference")
        val STORAGE_LOCATION = stringPreferencesKey("storage_location")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val AUTO_DELETE_AFTER_TRANSFER = booleanPreferencesKey("auto_delete_after_transfer")
        val MIC_SYNC_TRACK = booleanPreferencesKey("mic_sync_track")
        val AUTO_THERMAL_PROTECTION = booleanPreferencesKey("auto_thermal_protection")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val LAST_WIFI_HOST = stringPreferencesKey("last_wifi_host")
        val LAST_WIFI_PORT = intPreferencesKey("last_wifi_port")
        val LAST_PAIRING_TOKEN = stringPreferencesKey("last_pairing_token")
        val LAST_SESSION_ID = stringPreferencesKey("last_session_id")
    }

    val settingsFlow: Flow<AppSettings> = context.studioDataStore.data.map { prefs ->
        AppSettings(
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            oemGuideShown = prefs[Keys.OEM_GUIDE_SHOWN] ?: false,
            defaultQualityMode = enumValueOrDefault(prefs[Keys.QUALITY_MODE], QualityMode.AUTO_BEST),
            defaultConnection = enumValueOrDefault(prefs[Keys.DEFAULT_CONNECTION], PreferredConnection.USB),
            previewResolution = prefs[Keys.PREVIEW_RESOLUTION] ?: "720p",
            previewFps = prefs[Keys.PREVIEW_FPS] ?: 30,
            codecPreference = enumValueOrDefault(prefs[Keys.CODEC_PREFERENCE], CodecPreference.AUTO_HEVC_IF_SUPPORTED),
            storageLocation = enumValueOrDefault(prefs[Keys.STORAGE_LOCATION], StorageLocation.APP_PRIVATE),
            keepScreenOn = prefs[Keys.KEEP_SCREEN_ON] ?: true,
            autoDeleteAfterTransfer = prefs[Keys.AUTO_DELETE_AFTER_TRANSFER] ?: false,
            micSyncTrackEnabled = prefs[Keys.MIC_SYNC_TRACK] ?: false,
            autoThermalProtection = prefs[Keys.AUTO_THERMAL_PROTECTION] ?: true,
            themeMode = enumValueOrDefault(prefs[Keys.THEME_MODE], ThemeMode.DARK),
            lastWifiHost = prefs[Keys.LAST_WIFI_HOST] ?: "",
            lastWifiPort = prefs[Keys.LAST_WIFI_PORT] ?: 8765,
            lastPairingToken = prefs[Keys.LAST_PAIRING_TOKEN] ?: "",
            lastSessionId = prefs[Keys.LAST_SESSION_ID] ?: ""
        )
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        context.studioDataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setOemGuideShown(shown: Boolean) {
        context.studioDataStore.edit { it[Keys.OEM_GUIDE_SHOWN] = shown }
    }

    suspend fun setDefaultQualityMode(mode: QualityMode) {
        context.studioDataStore.edit { it[Keys.QUALITY_MODE] = mode.name }
    }

    suspend fun setDefaultConnection(connection: PreferredConnection) {
        context.studioDataStore.edit { it[Keys.DEFAULT_CONNECTION] = connection.name }
    }

    suspend fun setPreviewResolution(res: String) {
        context.studioDataStore.edit { it[Keys.PREVIEW_RESOLUTION] = res }
    }

    suspend fun setPreviewFps(fps: Int) {
        context.studioDataStore.edit { it[Keys.PREVIEW_FPS] = fps }
    }

    suspend fun setCodecPreference(pref: CodecPreference) {
        context.studioDataStore.edit { it[Keys.CODEC_PREFERENCE] = pref.name }
    }

    suspend fun setStorageLocation(location: StorageLocation) {
        context.studioDataStore.edit { it[Keys.STORAGE_LOCATION] = location.name }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setAutoDeleteAfterTransfer(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.AUTO_DELETE_AFTER_TRANSFER] = enabled }
    }

    suspend fun setMicSyncTrackEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.MIC_SYNC_TRACK] = enabled }
    }

    suspend fun setAutoThermalProtection(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.AUTO_THERMAL_PROTECTION] = enabled }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.studioDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun saveLastWifiPairing(host: String, port: Int, token: String, sessionId: String) {
        context.studioDataStore.edit {
            it[Keys.LAST_WIFI_HOST] = host
            it[Keys.LAST_WIFI_PORT] = port
            it[Keys.LAST_PAIRING_TOKEN] = token
            it[Keys.LAST_SESSION_ID] = sessionId
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrDefault(raw: String?, default: T): T {
        if (raw == null) return default
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(default)
    }
}
