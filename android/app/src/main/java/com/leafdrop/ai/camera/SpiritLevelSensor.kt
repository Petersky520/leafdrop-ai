package com.leafdrop.ai.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

data class SpiritLevelState(
    val rollDeg: Double = 0.0,
    val pitchDeg: Double = 0.0,
    val tiltFromHorizontalDeg: Double = 0.0,
    val isLevel: Boolean = true,
    val sensorAvailable: Boolean = false,
)

/**
 * Roll is the slope of the display's horizontal axis. Pitch is the elevation of the screen
 * normal, so a phone held upright and facing the subject reads 0°.
 */
fun computeSpiritLevel(gx: Float, gy: Float, gz: Float, displayRotation: Int): SpiritLevelState {
    if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite() ||
        hypot(hypot(gx.toDouble(), gy.toDouble()), gz.toDouble()) < 0.01
    ) return SpiritLevelState()

    val (screenX, screenY) = when (displayRotation) {
        Surface.ROTATION_90 -> gy to -gx
        Surface.ROTATION_180 -> -gx to -gy
        Surface.ROTATION_270 -> -gy to gx
        else -> gx to gy
    }
    val inPlane = hypot(screenX.toDouble(), screenY.toDouble())
    val pitch = Math.toDegrees(atan2(gz.toDouble(), inPlane))
    val roll = if (inPlane < 0.01) 0.0 else Math.toDegrees(atan2(screenX.toDouble(), screenY.toDouble()))
    // Upside-down phones can still be level, so use the slope of the horizontal line.
    val inclination = when {
        roll > 90.0 -> roll - 180.0
        roll < -90.0 -> roll + 180.0
        else -> roll
    }
    return SpiritLevelState(inclination, pitch, abs(pitch), abs(inclination) <= 1.5, true)
}

fun observeSpiritLevel(context: Context): Flow<SpiritLevelState> = callbackFlow {
    val manager = context.getSystemService(SensorManager::class.java)
    val sensors = listOf(Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER).mapNotNull { type ->
        runCatching { manager?.getDefaultSensor(type) }.getOrNull()
    }
    val smoothing = 0.20f
    val gravity = FloatArray(3)
    var initialized = false
    val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < gravity.size || gravity.indices.any { !event.values[it].isFinite() }) return
            for (index in gravity.indices) {
                val reading = event.values[index]
                gravity[index] = if (initialized) {
                    gravity[index] + smoothing * (reading - gravity[index])
                } else {
                    reading
                }
            }
            initialized = true
            trySend(computeSpiritLevel(gravity[0], gravity[1], gravity[2], displayRotation(context)))
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    val handler = Handler(Looper.getMainLooper())
    val registered = manager != null && sensors.any { sensor ->
        runCatching { manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, handler) }
            .getOrDefault(false)
    }
    if (!registered) {
        trySend(SpiritLevelState())
        close()
    }
    awaitClose {
        if (registered) runCatching { manager?.unregisterListener(listener) }
    }
}.buffer(Channel.CONFLATED)

@Suppress("DEPRECATION")
private fun displayRotation(context: Context): Int {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { context.display?.rotation }.getOrNull()?.let { return it }
    }
    return context.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation ?: Surface.ROTATION_0
}
