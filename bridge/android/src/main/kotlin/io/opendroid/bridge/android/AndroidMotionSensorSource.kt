package io.opendroid.bridge.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import io.opendroid.bridge.sensors.HostMotionSensorSource
import io.opendroid.engine.api.MotionSample
import io.opendroid.engine.api.MotionSensorKind

/**
 * R06 Host SensorManager driver: delivers real hardware sensor events preserving device axes
 * and raw SensorEvent.timestamp nanoseconds, while gating STEP_COUNTER on ACTIVITY_RECOGNITION.
 */
class AndroidMotionSensorSource(private val context: Context) : HostMotionSensorSource {
    private val sensorManager: SensorManager?
        get() = context.getSystemService(SensorManager::class.java)

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var listener: SensorEventListener? = null

    override fun hasGyroscope(): Boolean =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

    override fun hasAccelerometer(): Boolean =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

    override fun start(rateHz: Int, onSample: (MotionSample) -> Unit): Boolean {
        val sm = sensorManager ?: return false
        synchronized(lock) {
            stopLocked()
            val ht = HandlerThread("opendroid-sensors").apply { start() }
            val handler = Handler(ht.looper)
            val periodUs = (1_000_000 / rateHz.coerceIn(1, 50)).coerceAtLeast(20_000)
            val sensorListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val kind = when (event.sensor.type) {
                        Sensor.TYPE_ACCELEROMETER -> MotionSensorKind.ACCELEROMETER
                        Sensor.TYPE_MAGNETIC_FIELD -> MotionSensorKind.MAGNETOMETER
                        Sensor.TYPE_GYROSCOPE -> MotionSensorKind.GYROSCOPE
                        Sensor.TYPE_LIGHT -> MotionSensorKind.LIGHT
                        Sensor.TYPE_PRESSURE -> MotionSensorKind.PRESSURE
                        Sensor.TYPE_PROXIMITY -> MotionSensorKind.PROXIMITY
                        Sensor.TYPE_GRAVITY -> MotionSensorKind.GRAVITY
                        Sensor.TYPE_LINEAR_ACCELERATION -> MotionSensorKind.LINEAR_ACCELERATION
                        Sensor.TYPE_ROTATION_VECTOR -> MotionSensorKind.ROTATION_VECTOR
                        Sensor.TYPE_GAME_ROTATION_VECTOR -> MotionSensorKind.GAME_ROTATION_VECTOR
                        Sensor.TYPE_STEP_COUNTER -> MotionSensorKind.STEP_COUNTER
                        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> MotionSensorKind.GEOMAGNETIC_ROTATION_VECTOR
                        else -> return
                    }
                    if (event.values.isEmpty()) return
                    onSample(
                        MotionSample(
                            sensor = kind,
                            x = event.values[0],
                            y = if (event.values.size > 1) event.values[1] else 0f,
                            z = if (event.values.size > 2) event.values[2] else 0f,
                            accuracy = event.accuracy,
                            timestampNs = event.timestamp,
                            sensorType = event.sensor.type,
                            w = if (event.values.size > 3) event.values[3] else 0f,
                            v5 = if (event.values.size > 4) event.values[4] else 0f,
                        ),
                    )
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            val hasActivityRecognition = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACTIVITY_RECOGNITION,
            ) == PackageManager.PERMISSION_GRANTED
            var registered = false
            val allTypes = intArrayOf(
                Sensor.TYPE_ACCELEROMETER,
                Sensor.TYPE_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD,
                Sensor.TYPE_LIGHT,
                Sensor.TYPE_PRESSURE,
                Sensor.TYPE_PROXIMITY,
                Sensor.TYPE_GRAVITY,
                Sensor.TYPE_LINEAR_ACCELERATION,
                Sensor.TYPE_ROTATION_VECTOR,
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                Sensor.TYPE_STEP_COUNTER,
                Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR,
            )
            for (sensorType in allTypes) {
                if (sensorType == Sensor.TYPE_STEP_COUNTER && !hasActivityRecognition) continue
                sm.getDefaultSensor(sensorType)?.let { s ->
                    if (sm.registerListener(sensorListener, s, periodUs, handler)) registered = true
                }
            }
            if (!registered) {
                ht.quitSafely()
                return false
            }
            thread = ht
            listener = sensorListener
            return true
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val sm = sensorManager
        listener?.let { runCatching { sm?.unregisterListener(it) } }
        listener = null
        thread?.quitSafely()
        thread = null
    }
}
