package com.studio.camera.camera

import com.studio.camera.storage.CodecPreference
import com.studio.camera.util.ThermalSeverity

enum class VideoCodec(val mimeType: String, val label: String) {
    H264("video/avc", "H.264"),
    HEVC("video/hevc", "HEVC")
}

enum class BitrateMode { AUTO, MANUAL }

enum class OrientationMode(val label: String) {
    AUTO("Auto"),
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape")
}

enum class GridMode(val label: String) {
    OFF("Off"),
    THIRDS("3x3"),
    GOLDEN("Golden"),
    CROSSHAIR("Crosshair")
}

enum class StreamMode(val label: String) {
    DUAL_STREAM("Dual Stream (Original + Live)"),
    SINGLE_STREAM_SHARED_MUXER("Single Stream (Shared Encoder)"),
    SINGLE_STREAM_RECORD_ONLY("Single Stream (Record Only)"),
    SINGLE_STREAM_STREAM_ONLY("Single Stream (Stream Only)")
}

data class CameraSettingsState(
    val autoBest: Boolean = true,
    val selectedCameraId: String? = null,
    val facing: String = "BACK",
    val resolution: VideoSize = VideoSize(1920, 1080),
    val fps: Int = 30,
    val codec: VideoCodec = VideoCodec.H264,
    val bitrateMode: BitrateMode = BitrateMode.AUTO,
    val manualBitrateBps: Int = 14_000_000,
    val previewResolution: VideoSize = VideoSize(1280, 720),
    val previewFps: Int = 30,
    val previewBitrateBps: Int = 3_000_000,
    val orientationMode: OrientationMode = OrientationMode.AUTO,
    val stabilizationEnabled: Boolean = true,
    val gridMode: GridMode = GridMode.OFF
) {
    val effectiveRecordBitrateBps: Int
        get() = if (bitrateMode == BitrateMode.MANUAL) {
            manualBitrateBps
        } else {
            AutoBestResolver.recommendedBitrate(resolution, fps, codec)
        }
}

object AutoBestResolver {

    fun resolveAutoBest(
        lens: CameraLensCapability,
        encoders: List<EncoderCapability>,
        codecPreference: CodecPreference,
        thermalSeverity: ThermalSeverity,
        previewResolutionPref: String,
        previewFpsPref: Int,
        existingGrid: GridMode = GridMode.OFF,
        existingOrientation: OrientationMode = OrientationMode.AUTO
    ): CameraSettingsState {
        val sizes = lens.supportedVideoSizes
        val prefer4K = thermalSeverity.level < ThermalSeverity.SEVERE.level
        val bestRes = when {
            prefer4K -> sizes.firstOrNull { it.width == 3840 && it.height == 2160 }
                ?: sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: sizes.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes.firstOrNull()
            else -> sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: sizes.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes.lastOrNull()
        } ?: VideoSize(1280, 720)

        val supportedMaxFps = lens.supportedFpsRanges.maxOfOrNull { it.max } ?: 30
        val bestFps = when {
            thermalSeverity.level >= ThermalSeverity.SEVERE.level -> 30.coerceAtMost(supportedMaxFps)
            lens.supports60Fps && bestRes.width <= 1920 && lens.hardwareLevel == "LEVEL_3" -> 60
            supportedMaxFps >= 30 -> 30
            else -> supportedMaxFps.coerceAtLeast(15)
        }

        val hasHevcHw = encoders.any { it.mimeType == "video/hevc" && it.isHardwareAccelerated }
        val codec = if (codecPreference == CodecPreference.AUTO_HEVC_IF_SUPPORTED && hasHevcHw) {
            VideoCodec.HEVC
        } else {
            VideoCodec.H264
        }

        val targetPreviewRes = when (previewResolutionPref) {
            "1080p" -> sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: sizes.firstOrNull { it.width == 1280 && it.height == 720 }
            "480p" -> sizes.firstOrNull { it.width in 640..854 && it.height == 480 }
                ?: sizes.firstOrNull { it.width == 1280 && it.height == 720 }
            else -> sizes.firstOrNull { it.width == 1280 && it.height == 720 }
        } ?: sizes.lastOrNull { it.width <= 1920 } ?: VideoSize(1280, 720)

        val previewFps = previewFpsPref.coerceAtMost(supportedMaxFps).coerceAtLeast(15)
        val stabSupported = lens.stabilizationModes.any { it != "OFF" }

        return CameraSettingsState(
            autoBest = true,
            selectedCameraId = lens.cameraId,
            facing = lens.facing,
            resolution = bestRes,
            fps = bestFps,
            codec = codec,
            bitrateMode = BitrateMode.AUTO,
            manualBitrateBps = recommendedBitrate(bestRes, bestFps, codec),
            previewResolution = targetPreviewRes,
            previewFps = previewFps,
            previewBitrateBps = recommendedPreviewBitrate(targetPreviewRes, previewFps),
            orientationMode = existingOrientation,
            stabilizationEnabled = stabSupported,
            gridMode = existingGrid
        )
    }

    fun stepDownForThermal(
        current: CameraSettingsState,
        lens: CameraLensCapability
    ): CameraSettingsState {
        val sizes = lens.supportedVideoSizes
        val nextRes = when {
            current.resolution.width >= 3840 ->
                sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
                    ?: sizes.firstOrNull { it.width < current.resolution.width }
                    ?: current.resolution
            current.resolution.width >= 1920 ->
                sizes.firstOrNull { it.width == 1280 && it.height == 720 }
                    ?: sizes.firstOrNull { it.width < current.resolution.width }
                    ?: current.resolution
            else -> current.resolution
        }
        val nextFps = if (current.fps > 30) 30 else current.fps
        val nextPreviewRes = if (current.previewResolution.width > 1280) {
            VideoSize(1280, 720)
        } else {
            current.previewResolution
        }
        return current.copy(
            autoBest = false,
            resolution = nextRes,
            fps = nextFps,
            previewResolution = nextPreviewRes,
            previewBitrateBps = (current.previewBitrateBps * 0.75f).toInt().coerceAtLeast(1_200_000)
        )
    }

    fun recommendedBitrate(size: VideoSize, fps: Int, codec: VideoCodec): Int {
        val base = when {
            size.width >= 3840 -> 38_000_000
            size.width >= 2560 -> 24_000_000
            size.width >= 1920 -> 14_000_000
            size.width >= 1280 -> 7_500_000
            else -> 4_000_000
        }
        val fpsScale = if (fps >= 50) 1.45f else 1.0f
        val codecScale = if (codec == VideoCodec.HEVC) 0.72f else 1.0f
        return (base * fpsScale * codecScale).toInt()
    }

    fun recommendedPreviewBitrate(size: VideoSize, fps: Int): Int {
        val base = when {
            size.width >= 1920 -> 5_000_000
            size.width >= 1280 -> 2_800_000
            else -> 1_400_000
        }
        val fpsScale = if (fps >= 50) 1.35f else 1.0f
        return (base * fpsScale).toInt()
    }
}
