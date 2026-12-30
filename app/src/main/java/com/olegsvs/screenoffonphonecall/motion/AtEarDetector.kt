package com.olegsvs.screenoffonphonecall.motion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * Decides whether the phone is at the user's ear.
 *
 * "At ear" = the screen is roughly vertical (the device's Z axis, the one sticking out of the
 * screen, carries little gravity), the phone is still (small variance of the acceleration
 * magnitude over about a second), and the light reading has dropped below both the calibrated
 * threshold and a fraction of the ambient baseline seen before the phone came up.
 *
 * Shared by the monitoring service (to gate the screen during a call) and by the calibration
 * screen (to show the live values and let the user pick the thresholds).
 */
class AtEarDetector(context: Context) : SensorEventListener {

    companion object {
        private const val TAG = "AtEarDetector"

        const val DEFAULT_ANGLE_DEG = 35f
        const val DEFAULT_LIGHT_LUX = 40f

        // Movement variance (m/s^2, squared deviation of the acceleration magnitude) below
        // which the phone counts as still. Not user-tunable: a phone at the ear is still.
        private const val VAR_THRESHOLD = 0.6

        // The light must also fall below this fraction of the ambient baseline
        private const val BASELINE_RATIO = 0.6

        // Window for the movement variance: short enough to feel instant. At the game sample
        // rate this is still 15+ samples, and two samples are enough to see movement.
        private const val WINDOW_MS = 350L

        // Samples needed before the movement variance is trusted
        private const val MIN_SAMPLES = 2

        // How fast the ambient baseline follows a darker room
        private const val AMBIENT_DECAY = 0.97
    }

    interface Listener {
        fun onAtEarChanged(atEar: Boolean)
    }

    var listener: Listener? = null

    var angleThresholdDeg: Float = DEFAULT_ANGLE_DEG
    var lightThresholdLux: Float = DEFAULT_LIGHT_LUX

    @Volatile
    var tiltDeg: Double = 0.0
        private set

    @Volatile
    var variance: Double = 0.0
        private set

    @Volatile
    var lux: Float = -1f
        private set

    @Volatile
    var ambientLux: Float = -1f
        private set

    @Volatile
    var isAtEar: Boolean = false
        private set

    /** Gap between the last two accelerometer samples, in milliseconds. */
    @Volatile
    var sampleIntervalMs: Long = -1
        private set

    /** How long the last verdict took, from the sample that decided it to the flip. */
    @Volatile
    var lastDecisionMs: Long = -1
        private set

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    private val window = ArrayDeque<Pair<Long, Double>>()
    private var running = false
    private var lastAccelAt = 0L

    val hasSensors: Boolean
        get() = accelerometer != null && lightSensor != null

    fun start() {
        if (running) return
        running = true
        window.clear()
        val manager = sensorManager ?: return
        // Game rate (~50 Hz): the verdict is decided on the sensor callback, so the sensor rate
        // is what sets the reaction time, not the service poll.
        accelerometer?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        lightSensor?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        Log.i(TAG, "Started (accel=$accelerometer, light=$lightSensor)")
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(this)
        window.clear()
        isAtEar = false
        Log.i(TAG, "Stopped")
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event)
            Sensor.TYPE_LIGHT -> onLight(event.values[0])
        }
    }

    private fun onAccelerometer(event: SensorEvent) {
        val x = event.values[0].toDouble()
        val y = event.values[1].toDouble()
        val z = event.values[2].toDouble()
        val magnitude = sqrt(x * x + y * y + z * z)

        // Angle between the screen's normal (device Z axis) and the horizon. 0 = the screen is
        // vertical (phone held to the ear), 90 = the phone lies flat.
        tiltDeg = if (magnitude > 0.1) {
            Math.toDegrees(asin((abs(z) / magnitude).coerceIn(0.0, 1.0)))
        } else {
            90.0
        }

        val now = SystemClock.elapsedRealtime()
        if (lastAccelAt > 0L) sampleIntervalMs = now - lastAccelAt
        lastAccelAt = now
        window.addLast(now to magnitude)
        while (window.isNotEmpty() && now - window.first().first > WINDOW_MS) {
            window.removeFirst()
        }
        if (window.size >= MIN_SAMPLES) {
            val mean = window.map { it.second }.average()
            variance = window.map { (it.second - mean) * (it.second - mean) }.average()
        } else {
            variance = 0.0
        }

        evaluate()
    }

    private fun onLight(value: Float) {
        lux = value
        if (!isAtEar) {
            ambientLux = if (ambientLux < 0f) value else maxOf(value, ambientLux * AMBIENT_DECAY.toFloat())
        } else if (ambientLux < 0f) {
            ambientLux = value
        }
        evaluate()
    }

    private fun evaluate() {
        if (!running) return
        val startedAt = SystemClock.elapsedRealtime()
        val lightOk = lux >= 0f && lux <= lightThresholdLux &&
            (ambientLux < 0f || lux <= ambientLux * BASELINE_RATIO)
        val next = tiltDeg <= angleThresholdDeg && variance <= VAR_THRESHOLD && lightOk
        if (next != isAtEar) {
            // First confident sample wins: no debounce in either direction.
            isAtEar = next
            lastDecisionMs = SystemClock.elapsedRealtime() - startedAt
            Log.i(
                TAG,
                "at ear=$next (tilt=${"%.1f".format(tiltDeg)}°, var=${"%.2f".format(variance)}, " +
                    "lux=${"%.1f".format(lux)}, ambient=${"%.1f".format(ambientLux)})"
            )
            listener?.onAtEarChanged(next)
        }
    }
}
