package com.studio.camera.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studio.camera.AppContainer
import com.studio.camera.storage.AppSettings
import com.studio.camera.storage.CodecPreference
import com.studio.camera.storage.PreferredConnection
import com.studio.camera.storage.QualityMode
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.storage.StorageLocation
import com.studio.camera.storage.ThemeMode
import com.studio.camera.util.OemHelper
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), AppSettings())

    fun setQualityMode(mode: QualityMode) {
        viewModelScope.launch { settingsRepository.setDefaultQualityMode(mode) }
    }

    fun setDefaultConnection(conn: PreferredConnection) {
        viewModelScope.launch { settingsRepository.setDefaultConnection(conn) }
    }

    fun setPreviewResolution(res: String) {
        viewModelScope.launch { settingsRepository.setPreviewResolution(res) }
    }

    fun setPreviewFps(fps: Int) {
        viewModelScope.launch { settingsRepository.setPreviewFps(fps) }
    }

    fun setCodecPreference(pref: CodecPreference) {
        viewModelScope.launch { settingsRepository.setCodecPreference(pref) }
    }

    fun setStorageLocation(loc: StorageLocation) {
        viewModelScope.launch { settingsRepository.setStorageLocation(loc) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setKeepScreenOn(enabled) }
    }

    fun setAutoDeleteAfterTransfer(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoDeleteAfterTransfer(enabled) }
    }

    fun setMicSyncTrack(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setMicSyncTrackEnabled(enabled) }
    }

    fun setAutoThermalProtection(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoThermalProtection(enabled) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun openBatterySettings() {
        OemHelper.openBatteryOptimizationSettings(appContext)
    }

    fun openAppDetails() {
        OemHelper.openAppDetailsSettings(appContext)
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(container.appContext, container.settingsRepository) as T
        }
    }
}
