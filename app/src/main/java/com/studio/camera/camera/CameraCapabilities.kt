package com.studio.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.concurrent.futures.await
import com.studio.camera.transport.Protocol
import com.studio.camera.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlin.coroutines.resume
import kotlin.math.roundToInt

@Serializable
data class VideoSize(val width: Int, val height: Int) {
    val label: String get() = "${width}x${height}"
    val shortLabel: String
        get() = when {
            width >= 3840 || height >= 2160 -> "4K"
            width >= 2560 || height >= 1440 -> "1440p"
            width >= 1920 || height >= 1080 -> "1080p"
            width >= 1280 || height >= 720 -> "720p"
            width >= 854 || height >= 480 -> "480p"
            else -> "${width}x${height}"
        }
    val pixels: Long get() = width.toLong() * height.toLong()
}

@Serializable
data class FpsRange(val min: Int, val max: Int) {
    val label: String get() = if (min == max) "$max fps" else "$min-$max fps"
}

@Serializable
data class IntBounds(val min: Int, val max: Int)

@Serializable
data class LongBounds(val min: Long, val max: Long)

@Serializable
data class ManualControlCapabilities(
    val hasManualSensor: Boolean = false,
    val supportsTapToFocus: Boolean = true,
    val supportsManualFocus: Boolean = false,
    val minFocusDistance: Float = 0f,
    val supportsFocusLock: Boolean = false,
    val isoRange: IntBounds? = null,
    val exposureTimeRangeNs: LongBounds? = null,
    val aeCompensationRange: IntBounds? = null,
    val aeCompensationStep: Float = 0f,
    val supportsAeLock: Boolean = false,
    val awbModes: List<String> = emptyList(),
    val supportsManualWbColorTemp: Boolean = false,
    val minZoomRatio: Float = 1f,
    val maxZoomRatio: Float = 1f,
    val hasFlash: Boolean = false
)

@Serializable
data class CameraLensCapability(
    val cameraId: String,
    val parentLogicalCameraId: String? = null,
    val isLogicalMultiCamera: Boolean = false,
    val physicalCameraIds: List<String> = emptyList(),
    val facing: String,
    val lensLabel: String,
    val zoomEquivalent: Float = 1f,
    val focalLengthMm: Float? = null,
    val canOpen: Boolean = true,
    val openFailureReason: String? = null,
    val hardwareLevel: String,
    val supportedVideoSizes: List<VideoSize>,
    val supportedFpsRanges: List<FpsRange>,
    val cameraXQualities: List<String>,
    val supports60Fps: Boolean,
    val supports4K: Boolean,
    val stabilizationModes: List<String>,
    val maxStreamCombinations: List<String>,
    val supportsDualStream: Boolean,
    val manualControls: ManualControlCapabilities
)

@Serializable
data class EncoderCapability(
    val codecName: String,
    val mimeType: String,
    val codecLabel: String,
    val isHardwareAccelerated: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val minBitrateBps: Int,
    val maxBitrateBps: Int,
    val maxFrameRate: Int
)

@Serializable
data class DeviceCapabilities(
    val manufacturer: String,
    val model: String,
    val device: String,
    val androidVersion: String,
    val sdkInt: Int,
    val scannedAtWallMs: Long,
    val cameras: List<CameraLensCapability>,
    val encoders: List<EncoderCapability>
) {
    val openableCameras: List<CameraLensCapability>
        get() = cameras.filter { it.canOpen && it.supportedVideoSizes.isNotEmpty() }

    val supportsHevcHardwareOrAny: Boolean
        get() = encoders.any { it.mimeType.equals("video/hevc", ignoreCase = true) }

    val supportsHevcHardware: Boolean
        get() = encoders.any { it.mimeType.equals("video/hevc", ignoreCase = true) && it.isHardwareAccelerated }

    fun findLens(cameraId: String?): CameraLensCapability? {
        if (cameraId != null) {
            openableCameras.firstOrNull { it.cameraId == cameraId }?.let { return it }
        }
        return openableCameras.firstOrNull { it.facing == "BACK" } ?: openableCameras.firstOrNull()
    }

    fun toJsonReport(): String = Protocol.prettyJson.encodeToString(this)

    fun toReadableReport(): String = buildString {
        appendLine("Studio Camera - Device Capability Report")
        appendLine("========================================")
        appendLine("Device: $manufacturer $model ($device)")
        appendLine("Android: $androidVersion (API $sdkInt)")
        appendLine()
        appendLine("Cameras (${cameras.size} detected, ${openableCameras.size} usable):")
        cameras.forEach { cam ->
            appendLine("----------------------------------------")
            appendLine("Camera ID: ${cam.cameraId} | ${cam.lensLabel} [${cam.facing}]")
            appendLine("  Openable: ${cam.canOpen}${cam.openFailureReason?.let { " ($it)" } ?: ""}")
            appendLine("  Hardware Level: ${cam.hardwareLevel} | Dual Stream: ${cam.supportsDualStream}")
            if (cam.isLogicalMultiCamera) {
                appendLine("  Logical Multi-Camera -> physical IDs: ${cam.physicalCameraIds.joinToString()}")
            }
            if (cam.parentLogicalCameraId != null) {
                appendLine("  Physical Sub-Camera of logical ID: ${cam.parentLogicalCameraId}")
            }
            appendLine("  CameraX Qualities: ${cam.cameraXQualities.joinToString().ifEmpty { "None" }}")
            appendLine("  Video Sizes: ${cam.supportedVideoSizes.take(10).joinToString { it.label }}")
            appendLine("  FPS Ranges: ${cam.supportedFpsRanges.joinToString { it.label }}")
            appendLine("  Stabilization: ${cam.stabilizationModes.joinToString().ifEmpty { "None" }}")
            appendLine("  Max Stream Combos: ${cam.maxStreamCombinations.joinToString(" | ")}")
            val mc = cam.manualControls
            appendLine(
                "  Manual Controls: sensor=${mc.hasManualSensor}, " +
                    "ISO=${mc.isoRange?.let { "${it.min}..${it.max}" } ?: "Auto-only"}, " +
                    "Shutter=${mc.exposureTimeRangeNs?.let { "${it.min}..${it.max}ns" } ?: "Auto-only"}, " +
                    "EV=${mc.aeCompensationRange?.let { "${it.min}..${it.max} (step ${mc.aeCompensationStep})" } ?: "N/A"}, " +
                    "ManualFocus=${mc.supportsManualFocus} (minDist=${mc.minFocusDistance}), " +
                    "Zoom=${"%.1f".format(mc.minZoomRatio)}x..${"%.1f".format(mc.maxZoomRatio)}x"
            )
        }
        appendLine()
        appendLine("Video Encoders (${encoders.size}):")
        encoders.forEach { enc ->
            appendLine(
                "  - ${enc.codecLabel} (${enc.codecName}) | " +
                    (if (enc.isHardwareAccelerated) "HW" else "SW") +
                    " | max ${enc.maxWidth}x${enc.maxHeight} @ ${enc.maxFrameRate}fps" +
                    " | ${enc.minBitrateBps / 1000}kbps..${enc.maxBitrateBps / 1_000_000}Mbps"
            )
        }
    }
}

class CapabilityInspector(private val context: Context) {

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun inspectDevice(probeCameraOpen: Boolean = true): DeviceCapabilities = withContext(Dispatchers.IO) {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val hasCameraPerm = PermissionHelper.hasCameraPermission(context)

        val cameraXInfoById = mutableMapOf<String, CameraInfo>()
        runCatching {
            val provider = ProcessCameraProvider.getInstance(context).await()
            provider.availableCameraInfos.forEach { info ->
                val c2Id = Camera2CameraInfo.from(info).cameraId
                cameraXInfoById[c2Id] = info
            }
        }

        val rawIds = runCatching { cameraManager.cameraIdList.toList() }.getOrDefault(emptyList())

        // Compute primary focal length for rear & front to label 0.6x / 1x / 3x dynamically without hardcoding models.
        val focalByFacing = mutableMapOf<Int, MutableList<Pair<String, Float>>>()
        for (id in rawIds) {
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val primaryFocal = focals?.firstOrNull()
                if (primaryFocal != null && primaryFocal > 0f) {
                    focalByFacing.getOrPut(facing) { mutableListOf() }.add(id to primaryFocal)
                }
            }
        }

        val cameras = mutableListOf<CameraLensCapability>()
        for (id in rawIds) {
            val capability = inspectSingleCamera(
                cameraManager = cameraManager,
                cameraId = id,
                parentLogicalId = null,
                cameraXInfo = cameraXInfoById[id],
                allFocalsByFacing = focalByFacing,
                shouldProbeOpen = probeCameraOpen && hasCameraPerm
            )
            if (capability != null) {
                cameras += capability
            }
        }

        val encoders = inspectEncoders()

        DeviceCapabilities(
            manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Unknown" },
            model = Build.MODEL.orEmpty().ifBlank { "Unknown" },
            device = Build.DEVICE.orEmpty().ifBlank { "Unknown" },
            androidVersion = Build.VERSION.RELEASE.orEmpty().ifBlank { "Unknown" },
            sdkInt = Build.VERSION.SDK_INT,
            scannedAtWallMs = System.currentTimeMillis(),
            cameras = cameras,
            encoders = encoders
        )
    }

    private suspend fun inspectSingleCamera(
        cameraManager: CameraManager,
        cameraId: String,
        parentLogicalId: String?,
        cameraXInfo: CameraInfo?,
        allFocalsByFacing: Map<Int, List<Pair<String, Float>>>,
        shouldProbeOpen: Boolean
    ): CameraLensCapability? {
        val chars = runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return null

        val requestCaps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        val isDepthOnly = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in requestCaps &&
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in requestCaps
        if (isDepthOnly) {
            return null
        }

        val facingInt = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val facingStr = when (facingInt) {
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "BACK"
        }

        val hwLevelInt = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val hwLevelStr = when (hwLevelInt) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "LEGACY"
        }

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawVideoSizes = mutableSetOf<VideoSize>()
        if (streamMap != null) {
            streamMap.getOutputSizes(MediaRecorder::class.java)?.forEach { s ->
                addStandardVideoSizeIfValid(rawVideoSizes, s)
            }
            streamMap.getOutputSizes(SurfaceTexture::class.java)?.forEach { s ->
                addStandardVideoSizeIfValid(rawVideoSizes, s)
            }
            streamMap.getOutputSizes(ImageFormat.YUV_420_888)?.forEach { s ->
                addStandardVideoSizeIfValid(rawVideoSizes, s)
            }
        }
        val sortedSizes = rawVideoSizes
            .sortedWith(compareByDescending<VideoSize> { it.pixels }.thenByDescending { it.width })

        val fpsRanges = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
            .map { FpsRange(it.lower, it.upper) }
            .distinct()
            .sortedWith(compareByDescending<FpsRange> { it.max }.thenByDescending { it.min })

        val highSpeedFps = runCatching {
            streamMap?.highSpeedVideoFpsRanges?.any { it.upper >= 60 } ?: false
        }.getOrDefault(false)
        val supports60Fps = fpsRanges.any { it.max >= 60 } || highSpeedFps
        val supports4K = sortedSizes.any { it.width >= 3840 && it.height >= 2160 }

        val cameraXQualities = if (cameraXInfo != null) {
            QualitySelector.getSupportedQualities(cameraXInfo).map { q ->
                when (q) {
                    Quality.UHD -> "UHD"
                    Quality.FHD -> "FHD"
                    Quality.HD -> "HD"
                    Quality.SD -> "SD"
                    else -> q.toString()
                }
            }
        } else {
            emptyList()
        }

        val stabModes = mutableListOf<String>()
        val videoStab = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        if (CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in videoStab) stabModes += "STANDARD"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in videoStab
        ) {
            stabModes += "PREVIEW"
        }
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        if (CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes) stabModes += "OPTICAL"
        if (stabModes.isEmpty()) stabModes += "OFF"

        val isLogical = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in requestCaps
        val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isLogical) {
            chars.physicalCameraIds.toList().sorted()
        } else {
            emptyList()
        }

        val focalMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val facingFocals = allFocalsByFacing[facingInt].orEmpty()
        // Baseline 1x lens is typically the first rear/front camera in cameraIdList (or median wide focal).
        val baseFocal = facingFocals.firstOrNull()?.second ?: focalMm ?: 4.0f
        val zoomEq = if (focalMm != null && baseFocal > 0f) {
            ((focalMm / baseFocal) * 10f).roundToInt() / 10f
        } else {
            1f
        }
        val lensLabel = buildDynamicLensLabel(facingStr, zoomEq, isLogical, cameraId, facingFocals.indexOfFirst { it.first == cameraId })

        val manualControls = extractManualControls(chars, requestCaps, cameraXInfo)

        val combos = buildStreamCombinationSummary(hwLevelStr)
        val supportsDualStream = hwLevelStr == "FULL" || hwLevelStr == "LEVEL_3" ||
            (hwLevelStr == "LIMITED" && sortedSizes.any { it.width >= 1280 })

        var canOpen = sortedSizes.isNotEmpty()
        var failureReason: String? = if (!canOpen) "No usable video output sizes" else null
        if (canOpen && shouldProbeOpen) {
            val probeResult = probeCameraOpenability(cameraManager, cameraId)
            canOpen = probeResult.first
            failureReason = probeResult.second
        }

        return CameraLensCapability(
            cameraId = cameraId,
            parentLogicalCameraId = parentLogicalId,
            isLogicalMultiCamera = isLogical,
            physicalCameraIds = physicalIds,
            facing = facingStr,
            lensLabel = lensLabel,
            zoomEquivalent = zoomEq,
            focalLengthMm = focalMm,
            canOpen = canOpen,
            openFailureReason = failureReason,
            hardwareLevel = hwLevelStr,
            supportedVideoSizes = sortedSizes,
            supportedFpsRanges = fpsRanges,
            cameraXQualities = cameraXQualities,
            supports60Fps = supports60Fps,
            supports4K = supports4K,
            stabilizationModes = stabModes,
            maxStreamCombinations = combos,
            supportsDualStream = supportsDualStream,
            manualControls = manualControls
        )
    }

    private fun extractManualControls(
        chars: CameraCharacteristics,
        requestCaps: Set<Int>,
        cameraXInfo: CameraInfo?
    ): ManualControlCapabilities {
        val hasManualSensor = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in requestCaps
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
        val supportsTapToFocus = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 ||
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes
        val supportsManualFocus = minFocus > 0f && CameraMetadata.CONTROL_AF_MODE_OFF in afModes
        val supportsFocusLock = CameraMetadata.CONTROL_AF_MODE_OFF in afModes

        val isoRangeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val isoRange = if (hasManualSensor && isoRangeRaw != null) {
            IntBounds(isoRangeRaw.lower, isoRangeRaw.upper)
        } else null

        val expTimeRaw = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val expRange = if (hasManualSensor && expTimeRaw != null) {
            LongBounds(expTimeRaw.lower, expTimeRaw.upper)
        } else null

        val aeCompRaw = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val aeRange = if (aeCompRaw != null && (aeCompRaw.lower != 0 || aeCompRaw.upper != 0)) {
            IntBounds(aeCompRaw.lower, aeCompRaw.upper)
        } else null

        val supportsAeLock = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false

        val awbInts = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        val awbModes = awbInts.toList().mapNotNull { mode ->
            when (mode) {
                CameraMetadata.CONTROL_AWB_MODE_AUTO -> "AUTO"
                CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "DAYLIGHT"
                CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "CLOUDY"
                CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "INCANDESCENT"
                CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "FLUORESCENT"
                CameraMetadata.CONTROL_AWB_MODE_SHADE -> "SHADE"
                CameraMetadata.CONTROL_AWB_MODE_OFF -> "MANUAL"
                else -> null
            }
        }
        val supportsManualWb = CameraMetadata.CONTROL_AWB_MODE_OFF in awbInts

        val zoomState = cameraXInfo?.zoomState?.value
        var minZoom = zoomState?.minZoomRatio ?: 1f
        var maxZoom = zoomState?.maxZoomRatio ?: 1f
        if (maxZoom <= 1f) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range: Range<Float>? = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    minZoom = range.lower
                    maxZoom = range.upper
                }
            } else {
                maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            }
        }

        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false

        return ManualControlCapabilities(
            hasManualSensor = hasManualSensor,
            supportsTapToFocus = supportsTapToFocus,
            supportsManualFocus = supportsManualFocus,
            minFocusDistance = minFocus,
            supportsFocusLock = supportsFocusLock,
            isoRange = isoRange,
            exposureTimeRangeNs = expRange,
            aeCompensationRange = aeRange,
            aeCompensationStep = aeStep,
            supportsAeLock = supportsAeLock,
            awbModes = awbModes,
            supportsManualWbColorTemp = supportsManualWb,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            hasFlash = hasFlash
        )
    }

    private fun buildDynamicLensLabel(
        facing: String,
        zoomEq: Float,
        isLogical: Boolean,
        cameraId: String,
        facingIndex: Int
    ): String {
        val prefix = when (facing) {
            "FRONT" -> "Front"
            "EXTERNAL" -> "External"
            else -> "Rear"
        }
        if (facing == "FRONT") {
            return if (facingIndex <= 0) "Front ($cameraId)" else "Front ${zoomEq}x ($cameraId)"
        }
        val role = when {
            zoomEq < 0.85f -> "Ultra-Wide ${zoomEq}x"
            zoomEq > 1.45f -> "Telephoto ${zoomEq}x"
            isLogical -> "Main Logical ${zoomEq}x"
            else -> "Wide ${zoomEq}x"
        }
        return "$prefix $role (ID $cameraId)"
    }

    private fun addStandardVideoSizeIfValid(target: MutableSet<VideoSize>, size: Size) {
        val w = size.width
        val h = size.height
        if (w < 480 || h < 360) return
        if (w > 4096 || h > 4096) return
        // Keep landscape-normalized standard video aspect ratios (16:9 or 4:3)
        val ratio = w.toFloat() / h.toFloat()
        if (ratio in 1.25f..1.85f) {
            target += VideoSize(w, h)
        }
    }

    private fun buildStreamCombinationSummary(hwLevel: String): List<String> = when (hwLevel) {
        "LEVEL_3" -> listOf(
            "Preview + Record (4K/1080p) + Live Stream (YUV) + RAW/Still",
            "Guaranteed 3+ simultaneous streams"
        )
        "FULL" -> listOf(
            "Preview (PRIV) + Record (PRIV) + Live Stream (YUV)",
            "Guaranteed 3 simultaneous streams"
        )
        "LIMITED" -> listOf(
            "Preview (PRIV) + YUV Stream + JPEG",
            "Preview (PRIV) + Record (PRIV) [2-stream fallback if 3-stream rejected]"
        )
        else -> listOf(
            "Preview + Record OR Preview + Stream (single-stream fallback recommended)"
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun probeCameraOpenability(
        cameraManager: CameraManager,
        cameraId: String
    ): Pair<Boolean, String?> {
        val thread = HandlerThread("CamProbe-$cameraId").apply { start() }
        val handler = Handler(thread.looper)
        return try {
            val result = withTimeoutOrNull(1800L) {
                suspendCancellableCoroutine<Pair<Boolean, String?>> { cont ->
                    try {
                        cameraManager.openCamera(
                            cameraId,
                            object : CameraDevice.StateCallback() {
                                override fun onOpened(camera: CameraDevice) {
                                    runCatching { camera.close() }
                                    if (cont.isActive) cont.resume(true to null)
                                }

                                override fun onDisconnected(camera: CameraDevice) {
                                    runCatching { camera.close() }
                                    if (cont.isActive) cont.resume(false to "Camera disconnected during probe")
                                }

                                override fun onError(camera: CameraDevice, error: Int) {
                                    runCatching { camera.close() }
                                    val msg = when (error) {
                                        ERROR_CAMERA_IN_USE -> "In use by another app"
                                        ERROR_MAX_CAMERAS_IN_USE -> "Max cameras in use"
                                        ERROR_CAMERA_DISABLED -> "Disabled by policy"
                                        ERROR_CAMERA_DEVICE -> "Device error"
                                        ERROR_CAMERA_SERVICE -> "Service error"
                                        else -> "Error code $error"
                                    }
                                    // ERROR_CAMERA_IN_USE means the lens itself is valid for third-party access,
                                    // just momentarily busy. Policy/device errors mean non-openable.
                                    val openable = error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                                    if (cont.isActive) cont.resume(openable to if (openable) null else msg)
                                }
                            },
                            handler
                        )
                    } catch (e: SecurityException) {
                        if (cont.isActive) cont.resume(false to "Permission or OEM restriction: ${e.message}")
                    } catch (e: CameraAccessException) {
                        if (cont.isActive) cont.resume(false to "CameraAccessException (${e.reason}): ${e.message}")
                    } catch (e: IllegalArgumentException) {
                        if (cont.isActive) cont.resume(false to "Restricted camera ID: ${e.message}")
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resume(false to (t.message ?: "Unknown probe error"))
                    }
                }
            }
            result ?: (false to "Camera open probe timed out")
        } finally {
            runCatching { thread.quitSafely() }
        }
    }

    private fun inspectEncoders(): List<EncoderCapability> {
        val targetMimes = setOf("video/avc", "video/hevc")
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val results = mutableListOf<EncoderCapability>()
        for (info in list) {
            if (!info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (!targetMimes.contains(mime.lowercase())) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val videoCaps: MediaCodecInfo.VideoCapabilities = caps.videoCapabilities ?: continue
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
                }
                val widths = videoCaps.supportedWidths
                val heights = videoCaps.supportedHeights
                val bitrates = videoCaps.bitrateRange
                val framerates = videoCaps.supportedFrameRates
                results += EncoderCapability(
                    codecName = info.name,
                    mimeType = mime.lowercase(),
                    codecLabel = if (mime.equals("video/hevc", ignoreCase = true)) "HEVC" else "H.264",
                    isHardwareAccelerated = isHw,
                    maxWidth = widths.upper,
                    maxHeight = heights.upper,
                    minBitrateBps = bitrates.lower,
                    maxBitrateBps = bitrates.upper,
                    maxFrameRate = framerates.upper
                )
            }
        }
        return results.sortedWith(
            compareByDescending<EncoderCapability> { it.isHardwareAccelerated }
                .thenBy { it.codecLabel }
                .thenByDescending { it.maxWidth }
        )
    }
}
