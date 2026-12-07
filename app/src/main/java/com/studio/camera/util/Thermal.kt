package com.studio.camera.util

import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThermalSeverity(val level: Int, val label: String) {
    NONE(0, "Nominal"),
    LIGHT(1, "Warm"),
    MODERATE(2, "Moderate"),
    SEVERE(3, "Severe"),
    CRITICAL(4, "Critical"),
    EMERGENCY(5, "Emergency"),
    SHUTDOWN(6, "Shutdown")
}

data class ThermalState(
    val severity: ThermalSeverity = ThermalSeverity.NONE,
    val source: String = "System"
) {
    val shouldWarn: Boolean get() = severity.level >= ThermalSeverity.MODERATE.level
    val shouldThrottleQuality: Boolean get() = severity.level >= ThermalSeverity.SEVERE.level
}

class ThermalMonitor(private val context: Context) {

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val _thermalState = MutableStateFlow(ThermalState())
    val thermalState: StateFlow<ThermalState> = _thermalState.asStateFlow()

    private var listenerRegistered = false

    private val api29Listener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PowerManager.OnThermalStatusChangedListener { status ->
            _thermalState.value = ThermalState(
                severity = mapPowerThermalStatus(status),
                source = "PowerManager"
            )
        }
    } else {
        null
    }

    fun start() {
        val pm = powerManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !listenerRegistered) {
            runCatching {
                _thermalState.value = ThermalState(
                    severity = mapPowerThermalStatus(pm.currentThermalStatus),
                    source = "PowerManager"
                )
                val listener = api29Listener as PowerManager.OnThermalStatusChangedListener
                pm.addThermalStatusListener(context.mainExecutor, listener)
                listenerRegistered = true
            }
        }
    }

    fun stop() {
        val pm = powerManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && listenerRegistered) {
            runCatching {
                val listener = api29Listener as PowerManager.OnThermalStatusChangedListener
                pm.removeThermalStatusListener(listener)
            }
            listenerRegistered = false
        }
    }

    /**
     * Supplements API < 29 devices (or devices with unimplemented thermal HAL) using battery temperature.
     */
    fun updateFromBatteryTemperature(batteryTempC: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && _thermalState.value.severity != ThermalSeverity.NONE) {
            return
        }
        val inferred = when {
            batteryTempC >= 48.0f -> ThermalSeverity.CRITICAL
            batteryTempC >= 44.5f -> ThermalSeverity.SEVERE
            batteryTempC >= 40.5f -> ThermalSeverity.MODERATE
            batteryTempC >= 36.5f -> ThermalSeverity.LIGHT
            else -> ThermalSeverity.NONE
        }
        val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "BatteryTempFallback" else "BatteryTemp"
        _thermalState.value = ThermalState(severity = inferred, source = source)
    }

    private fun mapPowerThermalStatus(status: Int): ThermalSeverity {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalSeverity.NONE
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalSeverity.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalSeverity.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalSeverity.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalSeverity.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL -> ThermalSeverity.CRITICAL
            PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalSeverity.EMERGENCY
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalSeverity.SHUTDOWN
            else -> ThermalSeverity.NONE
        }
    }
}
