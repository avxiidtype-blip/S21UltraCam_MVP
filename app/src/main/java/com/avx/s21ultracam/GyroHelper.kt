package com.avx.s21ultracam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

enum class StabilityLevel(val label: String, val colorHex: Int) {
    STABLE("STABLE", 0xFF67E89A.toInt()),
    HAND("HAND", 0xFFF5C542.toInt()),
    SHAKE("SHAKE", 0xFFFF6B6B.toInt())
}

class GyroHelper(context: Context, private val onUpdate: (StabilityLevel, Float) -> Unit) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var smoothMag = 0f
    private var lastNotifyMs = 0L

    var currentLevel: StabilityLevel = StabilityLevel.STABLE
        private set

    fun start() {
        gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        sm.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val mag = sqrt(x * x + y * y + z * z)
        smoothMag = smoothMag * 0.8f + mag * 0.2f

        val now = System.currentTimeMillis()
        if (now - lastNotifyMs < 180) return
        lastNotifyMs = now

        val level = when {
            smoothMag < 0.08f -> StabilityLevel.STABLE
            smoothMag < 0.28f -> StabilityLevel.HAND
            else -> StabilityLevel.SHAKE
        }
        currentLevel = level
        onUpdate(level, smoothMag)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
