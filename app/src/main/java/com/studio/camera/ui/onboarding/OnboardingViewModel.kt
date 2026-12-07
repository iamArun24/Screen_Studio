package com.studio.camera.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studio.camera.AppContainer
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.util.OemHelper
import com.studio.camera.util.PermissionHelper
import com.studio.camera.util.PermissionSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class OnboardingUiState(
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val oemGuideShown: Boolean = false
)

class OnboardingViewModel(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        refreshStatus()
    }

    fun refreshStatus() {
        viewModelScope.launch {
            val prefs = settingsRepository.settingsFlow.first()
            _uiState.value = OnboardingUiState(
                permissions = PermissionHelper.snapshot(appContext),
                oemGuideShown = prefs.oemGuideShown
            )
        }
    }

    fun requestBatteryExemption() {
        OemHelper.openBatteryOptimizationSettings(appContext)
    }

    fun openAppDetails() {
        OemHelper.openAppDetailsSettings(appContext)
    }

    fun markOemGuideShown() {
        viewModelScope.launch {
            settingsRepository.setOemGuideShown(true)
            refreshStatus()
        }
    }

    fun completeOnboarding(onDone: () -> Unit) {
        viewModelScope.launch {
            settingsRepository.setOnboardingCompleted(true)
            settingsRepository.setOemGuideShown(true)
            onDone()
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return OnboardingViewModel(container.appContext, container.settingsRepository) as T
        }
    }
}
