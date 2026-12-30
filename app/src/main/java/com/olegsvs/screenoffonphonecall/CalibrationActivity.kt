package com.olegsvs.screenoffonphonecall

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.olegsvs.screenoffonphonecall.databinding.ActivityCalibrationBinding
import com.olegsvs.screenoffonphonecall.motion.AtEarDetector
import com.olegsvs.screenoffonphonecall.service.CallStateService

/**
 * Live view of what the motion detector sees, with the two thresholds the user can tune while
 * holding the phone to his ear: the angle from vertical and the light level.
 */
class CalibrationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCalibrationBinding
    private val prefs by lazy { getSharedPreferences(CallStateService.PREFS_NAME, MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var detector: AtEarDetector? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCalibrationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        detector = AtEarDetector(this).apply {
            angleThresholdDeg = prefs.getFloat(
                CallStateService.KEY_ANGLE_DEG, AtEarDetector.DEFAULT_ANGLE_DEG)
            lightThresholdLux = prefs.getFloat(
                CallStateService.KEY_LIGHT_LUX, AtEarDetector.DEFAULT_LIGHT_LUX)
        }

        binding.seekAngle.max = (MAX_ANGLE - MIN_ANGLE)
        binding.seekAngle.progress = (detector!!.angleThresholdDeg.toInt() - MIN_ANGLE)
        binding.seekLight.max = (MAX_LIGHT - MIN_LIGHT)
        binding.seekLight.progress = (detector!!.lightThresholdLux.toInt() - MIN_LIGHT)

        binding.seekAngle.setOnSeekBarChangeListener(object : SimpleSeekListener() {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val angle = (MIN_ANGLE + progress).toFloat()
                detector?.angleThresholdDeg = angle
                binding.labelAngle.text = getString(R.string.calib_angle_value, angle.toInt())
                if (fromUser) prefs.edit().putFloat(CallStateService.KEY_ANGLE_DEG, angle).apply()
            }
        })

        binding.seekLight.setOnSeekBarChangeListener(object : SimpleSeekListener() {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val light = (MIN_LIGHT + progress).toFloat()
                detector?.lightThresholdLux = light
                binding.labelLight.text = getString(R.string.calib_light_value, light.toInt())
                if (fromUser) prefs.edit().putFloat(CallStateService.KEY_LIGHT_LUX, light).apply()
            }
        })

        binding.btnReset.setOnClickListener {
            detector?.angleThresholdDeg = AtEarDetector.DEFAULT_ANGLE_DEG
            detector?.lightThresholdLux = AtEarDetector.DEFAULT_LIGHT_LUX
            prefs.edit()
                .putFloat(CallStateService.KEY_ANGLE_DEG, AtEarDetector.DEFAULT_ANGLE_DEG)
                .putFloat(CallStateService.KEY_LIGHT_LUX, AtEarDetector.DEFAULT_LIGHT_LUX)
                .apply()
            binding.seekAngle.progress = AtEarDetector.DEFAULT_ANGLE_DEG.toInt() - MIN_ANGLE
            binding.seekLight.progress = AtEarDetector.DEFAULT_LIGHT_LUX.toInt() - MIN_LIGHT
        }

        binding.labelAngle.text =
            getString(R.string.calib_angle_value, detector!!.angleThresholdDeg.toInt())
        binding.labelLight.text =
            getString(R.string.calib_light_value, detector!!.lightThresholdLux.toInt())
    }

    override fun onResume() {
        super.onResume()
        detector?.start()
        handler.post(updateRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(updateRunnable)
        detector?.stop()
    }

    private val updateRunnable = object : Runnable {
        override fun run() {
            val d = detector
            if (d != null) {
                binding.valueAngle.text = getString(R.string.calib_angle_live, d.tiltDeg)
                binding.valueVariance.text = getString(R.string.calib_variance_live, d.variance)
                binding.valueLight.text = getString(R.string.calib_light_live, d.lux)
                binding.valueAmbient.text = getString(R.string.calib_ambient_live, d.ambientLux)
                binding.valueLatency.text = getString(
                    R.string.calib_latency_live, d.sampleIntervalMs, d.lastDecisionMs)
                binding.valueState.text = if (d.isAtEar) {
                    getString(R.string.calib_state_at_ear)
                } else {
                    getString(R.string.calib_state_not_at_ear)
                }
                binding.valueState.setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        this@CalibrationActivity,
                        if (d.isAtEar) R.color.status_ok else R.color.status_warning
                    )
                )
            }
            handler.postDelayed(this, 250)
        }
    }

    private companion object {
        const val MIN_ANGLE = 10
        const val MAX_ANGLE = 80
        const val MIN_LIGHT = 1
        const val MAX_LIGHT = 300
    }
}

private abstract class SimpleSeekListener : SeekBar.OnSeekBarChangeListener {
    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
}
