package com.studio.camera.ui.recordings

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studio.camera.AppContainer
import com.studio.camera.recording.RecordingStorage
import com.studio.camera.recording.StorageStats
import com.studio.camera.storage.CleanupSuggestion
import com.studio.camera.storage.RecordingItem
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.storage.TransferProgressState
import com.studio.camera.transport.ConnectionStatus
import com.studio.camera.transport.StreamController
import com.studio.camera.transport.TransportManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class RecordingsUiState(
    val items: List<RecordingItem> = emptyList(),
    val thumbnails: Map<String, Bitmap?> = emptyMap(),
    val storageStats: StorageStats = StorageStats("", 0L, 0L, 0L),
    val suggestions: List<CleanupSuggestion> = emptyList(),
    val transfer: TransferProgressState? = null,
    val isConnectedToPc: Boolean = false,
    val isLoading: Boolean = false
)

class RecordingsViewModel(
    private val appContext: Context,
    private val recordingStorage: RecordingStorage,
    private val settingsRepository: SettingsRepository,
    private val streamController: StreamController,
    private val transportManager: TransportManager
) : ViewModel() {

    private val itemsFlow = MutableStateFlow<List<RecordingItem>>(emptyList())
    private val thumbsFlow = MutableStateFlow<Map<String, Bitmap?>>(emptyMap())
    private val statsFlow = MutableStateFlow(StorageStats("", 0L, 0L, 0L))
    private val suggestionsFlow = MutableStateFlow<List<CleanupSuggestion>>(emptyList())
    private val loadingFlow = MutableStateFlow(false)

    val uiState: StateFlow<RecordingsUiState> = combine(
        itemsFlow,
        thumbsFlow,
        statsFlow,
        suggestionsFlow,
        streamController.transferState,
        transportManager.state,
        loadingFlow
    ) { arr ->
        val items = arr[0] as List<RecordingItem>
        val thumbs = arr[1] as Map<String, Bitmap?>
        val stats = arr[2] as StorageStats
        val suggestions = arr[3] as List<CleanupSuggestion>
        val transfer = arr[4] as TransferProgressState?
        val conn = arr[5] as com.studio.camera.transport.TransportConnectionState
        val loading = arr[6] as Boolean

        RecordingsUiState(
            items = items,
            thumbnails = thumbs,
            storageStats = stats,
            suggestions = suggestions,
            transfer = transfer,
            isConnectedToPc = conn.status == ConnectionStatus.CONNECTED,
            isLoading = loading
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), RecordingsUiState())

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            loadingFlow.value = true
            try {
                val prefs = settingsRepository.settingsFlow.first()
                val items = recordingStorage.listRecordings()
                val stats = recordingStorage.getStorageStats(prefs.storageLocation)
                val suggestions = recordingStorage.buildCleanupSuggestions(items, stats)
                itemsFlow.value = items
                statsFlow.value = stats
                suggestionsFlow.value = suggestions

                val currentThumbs = thumbsFlow.value.toMutableMap()
                items.forEach { item ->
                    if (item.exists && !currentThumbs.containsKey(item.metadata.sessionId)) {
                        val bmp = recordingStorage.extractThumbnail(item.videoFilePath)
                        currentThumbs[item.metadata.sessionId] = bmp
                        thumbsFlow.value = currentThumbs.toMap()
                    }
                }
            } finally {
                loadingFlow.value = false
            }
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            recordingStorage.deleteSession(sessionId)
            refresh()
        }
    }

    fun applyCleanupSuggestion(suggestion: CleanupSuggestion) {
        viewModelScope.launch {
            suggestion.targetSessionIds.forEach { id ->
                recordingStorage.deleteSession(id)
            }
            refresh()
        }
    }

    fun sendToPc(sessionId: String) {
        streamController.sendFileToPc(sessionId)
    }

    fun shareRecording(item: RecordingItem) {
        val file = File(item.videoFilePath)
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Studio Camera Recording ${item.metadata.sessionId}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "Share Recording").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(chooser)
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return RecordingsViewModel(
                appContext = container.appContext,
                recordingStorage = container.recordingStorage,
                settingsRepository = container.settingsRepository,
                streamController = container.streamController,
                transportManager = container.transportManager
            ) as T
        }
    }
}
