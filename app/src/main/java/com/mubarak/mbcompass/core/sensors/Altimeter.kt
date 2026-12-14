// SPDX-License-Identifier: GPL-3.0-or-later

/*
*
* Copyright (c) 2024 Mubarak Basha. All Rights Reserved.
This project is licensed under GPL-3.0. Any derivative work must keep the same license,
retain this copyright notice, and provide proper attribution.
*
* */

package com.mubarak.mbcompass.core.sensors

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.exp
import kotlin.math.pow

private const val TAG = "Altimeter"

/**
 * Live elevation reading.
 *
 * @param altitudeMeters elevation above mean sea level, in metres
 * @param pressureHpa smoothed station pressure, in hPa
 * @param calibrated true when the sea-level reference came from a GPS fix,
 *                   false when the ISA standard atmosphere (1013.25 hPa) is assumed
 */
data class AltitudeState(
    val altitudeMeters: Float,
    val pressureHpa: Float,
    val calibrated: Boolean,
)

/**
 * Barometric altimeter, similar to the elevation readout in the iOS Compass app.
 *
 * The pressure sensor gives very precise *relative* height (sub-metre), but absolute
 * height depends on today's sea-level pressure. We therefore:
 *  1. start from the standard atmosphere (1013.25 hPa), and
 *  2. whenever a fresh GPS fix with a usable mean-sea-level altitude arrives, back-solve
 *     the sea-level pressure so the barometer agrees with GPS, then keep tracking with
 *     the barometer alone. The reference is cached for a few hours across app restarts.
 */
class AltimeterViewModel(application: Application) : AndroidViewModel(application),
    SensorEventListener {

    private val sensorManager =
        application.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val pressureSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
    private val prefs = application.getSharedPreferences("altimeter", Context.MODE_PRIVATE)

    val isAvailable: Boolean = pressureSensor != null

    private val _state = MutableStateFlow<AltitudeState?>(null)
    val state: StateFlow<AltitudeState?> = _state.asStateFlow()

    private var filteredPressure = Float.NaN
    private var lastEventNanos = 0L

    private var seaLevelPressure = SensorManager.PRESSURE_STANDARD_ATMOSPHERE
    private var calibrated = false
    private var calibrationAccuracy = Float.MAX_VALUE
    private var calibrationTimeMs = 0L

    private var forceNextCalibration = false
    private var pendingLocation: Location? = null

    init {
        restoreCalibration()
    }

    fun start() {
        pressureSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_PRESSURE) return
        val raw = event.values[0]
        if (raw <= 0f) return

        // Time-constant based low-pass filter (~1.5 s) so the value is steady but still live.
        filteredPressure = if (filteredPressure.isNaN() || lastEventNanos == 0L) {
            raw
        } else {
            val dt = (event.timestamp - lastEventNanos) / 1e9f
            val alpha = 1f - exp(-dt.coerceIn(0f, 5f) / SMOOTHING_TAU_S)
            filteredPressure + alpha * (raw - filteredPressure)
        }
        lastEventNanos = event.timestamp
        publish()
        // A fix that arrived before the first pressure sample is applied now.
        pendingLocation?.let {
            pendingLocation = null
            calibrateFrom(it)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private fun publish() {
        if (filteredPressure.isNaN()) return
        _state.value = AltitudeState(
            altitudeMeters = SensorManager.getAltitude(seaLevelPressure, filteredPressure),
            pressureHpa = filteredPressure,
            calibrated = calibrated,
        )
    }

    /**
     * Offer a location fix for calibration. Ignored unless it is fresh, has a mean-sea-level
     * altitude, and is at least as good as (or much newer than) the current reference.
     */
    fun requestRecalibration() {
        forceNextCalibration = true
    }

    fun calibrateFrom(location: Location?) {
        if (location == null || !isAvailable) return
        val pressureAtFix = filteredPressure
        if (pressureAtFix.isNaN()) {
            pendingLocation = location
            return
        }

        val ageMs = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
        if (ageMs > MAX_FIX_AGE_MS) {
            Log.d(TAG, "Ignoring stale fix (${ageMs / 1000}s old)")
            return
        }

        viewModelScope.launch {
            val msl = mslAltitudeOf(location) ?: return@launch
            val (altitude, accuracy) = msl
            if (accuracy > MAX_VERTICAL_ACCURACY_M) {
                Log.d(TAG, "Ignoring fix, vertical accuracy ${accuracy}m")
                return@launch
            }

            val force = forceNextCalibration
            val now = System.currentTimeMillis()
            val referenceIsOld = now - calibrationTimeMs > RECALIBRATE_AFTER_MS
            if (!force && calibrated && !referenceIsOld && accuracy > calibrationAccuracy) return@launch

            // Inverse of SensorManager.getAltitude():
            // h = 44330 * (1 - (p / p0)^(1/5.255))  =>  p0 = p / (1 - h/44330)^5.255
            val p0 = (pressureAtFix / (1.0 - altitude / 44330.0).pow(5.255)).toFloat()
            if (p0 !in 870f..1090f) {
                Log.w(TAG, "Rejecting implausible sea-level pressure $p0 hPa")
                return@launch
            }

            forceNextCalibration = false
            seaLevelPressure = p0
            calibrated = true
            calibrationAccuracy = accuracy
            calibrationTimeMs = now
            saveCalibration()
            Log.i(TAG, "Calibrated: MSL ${altitude}m ±${accuracy}m, p=$pressureAtFix, p0=$p0")
            publish()
        }
    }

    /** Returns (mean-sea-level altitude, vertical accuracy) or null if unavailable. */
    private suspend fun mslAltitudeOf(location: Location): Pair<Double, Float>? {
        if (!location.hasAltitude()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Pre-Android 14 there is no on-device geoid model; Location.altitude is
            // WGS84 ellipsoid height, which can be tens of metres off MSL. Skip calibration.
            return null
        }

        val loc = Location(location)
        if (!loc.hasMslAltitude()) {
            val ok = withContext(Dispatchers.IO) {
                try {
                    // Blocking disk I/O on first call (loads the geoid model) - keep off main.
                    AltitudeConverter().addMslAltitudeToLocation(getApplication(), loc)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "MSL conversion failed", e)
                    false
                }
            }
            if (!ok || !loc.hasMslAltitude()) return null
        }

        val verticalAccuracy = when {
            loc.hasVerticalAccuracy() && loc.hasMslAltitudeAccuracy() ->
                maxOf(loc.verticalAccuracyMeters, loc.mslAltitudeAccuracyMeters)
            loc.hasVerticalAccuracy() -> loc.verticalAccuracyMeters
            else -> return null
        }
        return loc.mslAltitudeMeters to verticalAccuracy
    }

    private fun saveCalibration() {
        prefs.edit {
            putFloat(KEY_P0, seaLevelPressure)
            putFloat(KEY_ACCURACY, calibrationAccuracy)
            putLong(KEY_TIME, calibrationTimeMs)
        }
    }

    private fun restoreCalibration() {
        val time = prefs.getLong(KEY_TIME, 0L)
        if (time == 0L || System.currentTimeMillis() - time > CALIBRATION_TTL_MS) return
        seaLevelPressure = prefs.getFloat(KEY_P0, SensorManager.PRESSURE_STANDARD_ATMOSPHERE)
        calibrationAccuracy = prefs.getFloat(KEY_ACCURACY, Float.MAX_VALUE)
        calibrationTimeMs = time
        calibrated = true
    }

    private companion object {
        const val SMOOTHING_TAU_S = 1.5f
        const val MAX_FIX_AGE_MS = 2 * 60_000L
        const val MAX_VERTICAL_ACCURACY_M = 25f
        const val RECALIBRATE_AFTER_MS = 30 * 60_000L
        // Weather fronts move sea-level pressure by a few hPa (~tens of metres) over hours.
        const val CALIBRATION_TTL_MS = 6 * 60 * 60_000L

        const val KEY_P0 = "sea_level_pressure"
        const val KEY_ACCURACY = "calibration_accuracy"
        const val KEY_TIME = "calibration_time"
    }
}
