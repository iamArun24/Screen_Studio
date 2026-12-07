package com.studio.camera.recording

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.os.StatFs
import com.studio.camera.storage.CleanupSuggestion
import com.studio.camera.storage.RecordingItem
import com.studio.camera.storage.SessionMetadata
import com.studio.camera.storage.StorageLocation
import com.studio.camera.transport.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StorageStats(
    val rootPath: String,
    val freeBytes: Long,
    val totalBytes: Long,
    val recordingsUsedBytes: Long
) {
    val isLowStorage: Boolean get() = freeBytes < 500L * 1024L * 1024L
    val isCriticalStorage: Boolean get() = freeBytes < 150L * 1024L * 1024L
}

class RecordingStorage(private val context: Context) {

    fun getStudioRootDir(location: StorageLocation): File {
        val base = when (location) {
            StorageLocation.APP_PRIVATE -> context.getExternalFilesDir(null) ?: context.filesDir
            StorageLocation.APP_MOVIES -> context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        }
        return File(base, "Studio").apply {
            if (!exists()) mkdirs()
        }
    }

    fun getAllPossibleRoots(): List<File> {
        return listOf(
            StorageLocation.APP_PRIVATE,
            StorageLocation.APP_MOVIES
        ).map { getStudioRootDir(it) }.distinctBy { it.absolutePath }
    }

    fun allocateSessionFolder(location: StorageLocation): Pair<String, File> {
        val root = getStudioRootDir(location)
        val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val prefix = "SESSION_${dateStamp}_"
        var seq = 1
        while (true) {
            val id = "$prefix%03d".format(seq)
            val candidate = File(root, id)
            if (!candidate.exists()) {
                candidate.mkdirs()
                return id to candidate
            }
            seq++
        }
    }

    fun writeSessionMetadata(sessionDir: File, metadata: SessionMetadata) {
        val metaFile = File(sessionDir, "session.json")
        metaFile.writeText(Protocol.prettyJson.encodeToString(metadata))
    }

    fun findSessionById(sessionId: String): RecordingItem? {
        return listRecordingsSync().firstOrNull { it.metadata.sessionId == sessionId }
    }

    suspend fun listRecordings(): List<RecordingItem> = withContext(Dispatchers.IO) {
        listRecordingsSync()
    }

    fun listRecordingsSync(): List<RecordingItem> {
        val items = mutableListOf<RecordingItem>()
        for (root in getAllPossibleRoots()) {
            val dirs = root.listFiles()?.filter { it.isDirectory && it.name.startsWith("SESSION_") } ?: continue
            for (dir in dirs) {
                val videoFile = File(dir, "phone-camera-original.mp4")
                val metaFile = File(dir, "session.json")
                val metadata = if (metaFile.exists()) {
                    runCatching {
                        Protocol.json.decodeFromString<SessionMetadata>(metaFile.readText())
                    }.getOrNull()
                } else {
                    null
                }
                if (metadata != null) {
                    val size = if (videoFile.exists()) videoFile.length() else metadata.fileSizeBytes
                    items += RecordingItem(
                        metadata = metadata,
                        sessionDirPath = dir.absolutePath,
                        videoFilePath = videoFile.absolutePath,
                        exists = videoFile.exists() && size > 0L,
                        sizeBytes = size
                    )
                }
            }
        }
        return items.sortedByDescending { it.metadata.wallClockStartMs }
    }

    suspend fun deleteSession(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        val item = findSessionById(sessionId) ?: return@withContext false
        File(item.sessionDirPath).deleteRecursively()
    }

    suspend fun markTransferred(sessionId: String) = withContext(Dispatchers.IO) {
        val item = findSessionById(sessionId) ?: return@withContext
        val updated = item.metadata.copy(transferredToPc = true)
        writeSessionMetadata(File(item.sessionDirPath), updated)
    }

    fun getStorageStats(location: StorageLocation): StorageStats {
        val root = getStudioRootDir(location)
        val stat = StatFs(root.absolutePath)
        val free = stat.availableBytes
        val total = stat.totalBytes
        val used = listRecordingsSync().sumOf { it.sizeBytes }
        return StorageStats(
            rootPath = root.absolutePath,
            freeBytes = free,
            totalBytes = total,
            recordingsUsedBytes = used
        )
    }

    fun buildCleanupSuggestions(items: List<RecordingItem>, stats: StorageStats): List<CleanupSuggestion> {
        val suggestions = mutableListOf<CleanupSuggestion>()
        val transferred = items.filter { it.metadata.transferredToPc && it.exists }
        if (transferred.isNotEmpty()) {
            val bytes = transferred.sumOf { it.sizeBytes }
            suggestions += CleanupSuggestion(
                title = "Remove ${transferred.size} transferred session(s)",
                description = "These recordings have already been sent to Studio Recorder on your PC.",
                reclaimableBytes = bytes,
                targetSessionIds = transferred.map { it.metadata.sessionId }
            )
        }
        val sevenDaysMs = 7L * 24L * 3600L * 1000L
        val now = System.currentTimeMillis()
        val oldItems = items.filter { (now - it.metadata.wallClockStartMs) > sevenDaysMs && it.exists }
        if (oldItems.isNotEmpty()) {
            suggestions += CleanupSuggestion(
                title = "Clear ${oldItems.size} recording(s) older than 7 days",
                description = "Frees space from older local camera originals.",
                reclaimableBytes = oldItems.sumOf { it.sizeBytes },
                targetSessionIds = oldItems.map { it.metadata.sessionId }
            )
        }
        if (stats.isLowStorage && items.size > 1) {
            val oldestHalf = items.sortedBy { it.metadata.wallClockStartMs }.take(items.size / 2)
            suggestions += CleanupSuggestion(
                title = "Low storage: remove ${oldestHalf.size} oldest recording(s)",
                description = "Free storage is below 500 MB. Cleaning oldest clips keeps new captures safe.",
                reclaimableBytes = oldestHalf.sumOf { it.sizeBytes },
                targetSessionIds = oldestHalf.map { it.metadata.sessionId }
            )
        }
        return suggestions
    }

    suspend fun extractThumbnail(videoPath: String): Bitmap? = withContext(Dispatchers.IO) {
        val file = File(videoPath)
        if (!file.exists() || file.length() == 0L) return@withContext null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)
            retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
