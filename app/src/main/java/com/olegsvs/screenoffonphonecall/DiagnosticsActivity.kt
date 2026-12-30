package com.olegsvs.screenoffonphonecall

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.olegsvs.screenoffonphonecall.databinding.ActivityDiagnosticsBinding
import com.olegsvs.screenoffonphonecall.diag.DiagLog

/**
 * Shows the last 20 decisions the service made, with the values behind them, and copies the
 * whole log with one tap.
 */
class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiagnosticsBinding
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.btnCopy.setOnClickListener {
            val text = DiagLog.asText()
            DiagLog.copyToClipboard(this, text)
            Toast.makeText(this, R.string.diag_copied, Toast.LENGTH_SHORT).show()
        }

        binding.btnClear.setOnClickListener {
            DiagLog.clear()
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    private fun render() {
        binding.textLog.text = DiagLog.asText()
    }
}
