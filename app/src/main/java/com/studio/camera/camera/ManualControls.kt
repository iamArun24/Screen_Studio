package com.studio.camera.camera

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import kotlin.math.ln
import kotlin.math.pow

enum class WhiteBalancePreset(val label: String, val camera2Mode: Int?) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Daylight", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloudy", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    INCANDESCENT("Tungsten", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Fluorescent", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    MANUAL_TEMP("Kelvin", CaptureRequest.CONTROL_AWB_MODE_OFF);

    companion object {
        fun fromName(name: String?): WhiteBalancePreset? {
            if (name == null) return null
            return entries.firstOrNull {
                it.name.equals(name, ignoreCase = true) || it.label.equals(name, ignoreCase = true)
            }
        }
    }
}

data class ManualControlsState(
    val zoomRatio: Float = 1.0f,
    val exposureCompensationIndex: Int = 0,
    val aeLock: Boolean = false,
    val afLock: Boolean = false,
    val manualFocusNormalized: Float? = null,
    val iso: Int? = null,
    val shutterSpeedNs: Long? = null,
    val whiteBalancePreset: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val whiteBalanceKelvin: Int = 5500,
    val torchEnabled: Boolean = false
)

object ManualControlsApplier {

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyToCamera(
        camera: Camera,
        caps: ManualControlCapabilities,
        state: ManualControlsState,
        stabilizationEnabled: Boolean
    ) {
        val zoomClamped = state.zoomRatio.coerceIn(caps.minZoomRatio, caps.maxZoomRatio)
        runCatching { camera.cameraControl.setZoomRatio(zoomClamped) }

        if (caps.hasFlash) {
            runCatching { camera.cameraControl.enableTorch(state.torchEnabled) }
        }

        val aeRange = caps.aeCompensationRange
        if (aeRange != null && state.iso == null && state.shutterSpeedNs == null) {
            val ev = state.exposureCompensationIndex.coerceIn(aeRange.min, aeRange.max)
            runCatching { camera.cameraControl.setExposureCompensationIndex(ev) }
        }

        val builder = CaptureRequestOptions.Builder()

        // Stabilization
        builder.setCaptureRequestOption(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (stabilizationEnabled) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
        )

        // Exposure: Manual ISO / Shutter vs Auto AE
        val wantManualExposure = caps.hasManualSensor && (state.iso != null || state.shutterSpeedNs != null)
        if (wantManualExposure) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_OFF
            )
            val iso = (state.iso ?: ((caps.isoRange?.min ?: 100) * 2))
                .coerceIn(caps.isoRange?.min ?: 50, caps.isoRange?.max ?: 3200)
            val shutter = (state.shutterSpeedNs ?: 16_666_666L)
                .coerceIn(caps.exposureTimeRangeNs?.min ?: 100_000L, caps.exposureTimeRangeNs?.max ?: 1_000_000_000L)
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
        } else {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )
            if (caps.supportsAeLock) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, state.aeLock)
            }
        }

        // Focus: Manual Distance / Focus Lock vs Continuous Video AF
        if (caps.supportsManualFocus && state.manualFocusNormalized != null) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
            val diopters = (state.manualFocusNormalized.coerceIn(0f, 1f)) * caps.minFocusDistance
            builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        } else if (caps.supportsFocusLock && state.afLock) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
        } else {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }

        // White Balance
        if (state.whiteBalancePreset == WhiteBalancePreset.MANUAL_TEMP && caps.supportsManualWbColorTemp) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_AWB_MODE,
                CaptureRequest.CONTROL_AWB_MODE_OFF
            )
            builder.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            )
            builder.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                kelvinToRggbGains(state.whiteBalanceKelvin)
            )
        } else {
            val awbMode = state.whiteBalancePreset.camera2Mode ?: CaptureRequest.CONTROL_AWB_MODE_AUTO
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbMode)
        }

        runCatching {
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(builder.build())
        }
    }

    /**
     * Converts correlated color temperature in Kelvin (2000K..10000K) into normalized RGGB gains.
     */
    fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val temp = kelvin.coerceIn(2000, 10000) / 100.0
        val red = if (temp <= 66.0) {
            255.0
        } else {
            (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(0.0, 255.0)
        }
        val green = if (temp <= 66.0) {
            (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0)
        } else {
            (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(0.0, 255.0)
        }
        val blue = when {
            temp >= 66.0 -> 255.0
            temp <= 19.0 -> 0.0
            else -> (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
        }
        val gNorm = green.coerceAtLeast(1.0)
        // Camera sensor gains compensate inverse of illuminant color
        val rGain = (gNorm / red.coerceAtLeast(1.0)).toFloat().coerceIn(0.5f, 4.0f)
        val bGain = (gNorm / blue.coerceAtLeast(1.0)).toFloat().coerceIn(0.5f, 4.0f)
        return RggbChannelVector(rGain, 1.0f, 1.0f, bGain)
    }

    fun formatShutterSpeed(ns: Long): String {
        if (ns <= 0L) return "Auto"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.5) {
            "%.1fs".format(sec)
        } else {
            val denom = (1_000_000_000.0 / ns).toInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }
}
