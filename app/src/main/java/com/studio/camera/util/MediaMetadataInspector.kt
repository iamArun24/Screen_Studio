package com.studio.camera.util

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

data class InspectedVideoInfo(
    val width: Int,
    val height: Int,
    val fps: Double,
    val durationMs: Long,
    val codecMime: String,
    val bitrateBps: Int,
    val fileSizeBytes: Long
)

object MediaMetadataInspector {

    fun inspect(file: File): InspectedVideoInfo {
        if (!file.exists() || file.length() == 0L) {
            return InspectedVideoInfo(0, 0, 0.0, 0L, "", 0, 0L)
        }

        var width = 0
        var height = 0
        var durationMs = 0L
        var bitrateBps = 0
        var mime = ""
        var reportedFps = 0.0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
        } finally {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val trackMime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (trackMime.startsWith("video/")) {
                    videoTrack = i
                    mime = trackMime
                    if (width == 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (durationMs == 0L && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        reportedFps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                            .getOrElse {
                                runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrDefault(0.0)
                            }
                    }
                    break
                }
            }

            if (videoTrack >= 0) {
                extractor.selectTrack(videoTrack)
                var frameCount = 0
                var firstPtsUs = -1L
                var lastPtsUs = -1L
                while (true) {
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0L) break
                    if (firstPtsUs < 0L) firstPtsUs = sampleTime
                    lastPtsUs = sampleTime
                    frameCount++
                    if (!extractor.advance()) break
                }
                val spanUs = lastPtsUs - firstPtsUs
                if (frameCount > 1 && spanUs > 0L) {
                    val measuredFps = ((frameCount - 1) * 1_000_000.0) / spanUs.toDouble()
                    if (measuredFps > 1.0 && measuredFps < 1000.0) {
                        reportedFps = (measuredFps * 100.0).toLong() / 100.0
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { extractor.release() }
        }

        val size = file.length()
        if (bitrateBps == 0 && durationMs > 0L) {
            bitrateBps = ((size * 8L * 1000L) / durationMs).toInt().coerceAtLeast(0)
        }

        return InspectedVideoInfo(
            width = width,
            height = height,
            fps = reportedFps,
            durationMs = durationMs,
            codecMime = mime,
            bitrateBps = bitrateBps,
            fileSizeBytes = size
        )
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
