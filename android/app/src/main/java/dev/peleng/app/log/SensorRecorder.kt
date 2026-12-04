// SPDX-License-Identifier: AGPL-3.0-only
package dev.peleng.app.log

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import java.util.Locale

/**
 * Samples the sensors needed for PDR and writes them to sensors.log at about
 * 10 Hz (pressure, steps and step counter at their natural rate). The samples
 * exist so a field walk can be replayed and the step model calibrated; they
 * never leave the device except through the user's log export.
 */
object SensorRecorder : SensorEventListener {
    private var sm: SensorManager? = null
    private var refs = 0
    private val counts = HashMap<Int, Int>()

    @Synchronized
    fun start(ctx: Context) {
        refs++
        if (refs > 1 || sm != null) return
        val m = ctx.getSystemService(SensorManager::class.java) ?: return
        sm = m
        val roster = listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_STEP_DETECTOR,
            Sensor.TYPE_STEP_COUNTER,
        ).joinToString(";") { type ->
            type.toString() + "=" + (m.getDefaultSensor(type)?.name ?: "none")
        }
        PelengLog.log("SENSORS", "ROSTER " + roster)
        m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?.let { m.registerListener(this, it, 100_000, 500_000) }
        m.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?.let { m.registerListener(this, it, 100_000, 500_000) }
        m.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?.let { m.registerListener(this, it, 100_000, 500_000) }
        m.getDefaultSensor(Sensor.TYPE_PRESSURE)
            ?.let { m.registerListener(this, it, 1_000_000, 0) }
        m.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            ?.let { m.registerListener(this, it, 0) }
        m.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            ?.let { m.registerListener(this, it, 1_000_000) }
    }

    @Synchronized
    fun stop() {
        if (refs == 0) return
        refs--
        if (refs > 0) return
        sm?.unregisterListener(this)
        sm = null
        val summary = counts.entries.joinToString(" ") { (type, n) -> nameOf(type) + "=" + n }
        PelengLog.log("SENSORS", "SUMMARY " + summary)
        counts.clear()
    }

    override fun onSensorChanged(event: SensorEvent) {
        counts[event.sensor.type] = (counts[event.sensor.type] ?: 0) + 1
        val t = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> PelengLog.sensor("ACC t=" + t + " " + fmt(event.values))
            Sensor.TYPE_GYROSCOPE -> PelengLog.sensor("GYR t=" + t + " " + fmt(event.values))
            Sensor.TYPE_ROTATION_VECTOR -> PelengLog.sensor("ROT t=" + t + " " + fmt(event.values))
            Sensor.TYPE_PRESSURE -> PelengLog.sensor("PRS t=" + t + " " + fmt(event.values))
            Sensor.TYPE_STEP_DETECTOR -> PelengLog.sensor("STEP t=" + t)
            Sensor.TYPE_STEP_COUNTER ->
                PelengLog.sensor("STEPS t=" + t + " n=" + event.values.firstOrNull())
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun nameOf(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "ACC"
        Sensor.TYPE_GYROSCOPE -> "GYR"
        Sensor.TYPE_ROTATION_VECTOR -> "ROT"
        Sensor.TYPE_PRESSURE -> "PRS"
        Sensor.TYPE_STEP_DETECTOR -> "STEP"
        Sensor.TYPE_STEP_COUNTER -> "STEPS"
        else -> type.toString()
    }

    private fun fmt(values: FloatArray): String =
        values.joinToString(",") { String.format(Locale.US, "%.4f", it) }
}
