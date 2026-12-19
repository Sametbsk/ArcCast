package com.autocast.player.ui

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.autocast.player.core.CastIntentHelper

class ClipboardCastActivity : AppCompatActivity() {

    private var handled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val safetyFinish = Runnable {
        if (!handled) {
            handled = true
            finish()
            disableTransitions()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)
        mainHandler.postDelayed(safetyFinish, 1500L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            mainHandler.removeCallbacks(safetyFinish)
            val result = CastIntentHelper.dispatchFromClipboard(this)
            Toast.makeText(applicationContext, result.message, Toast.LENGTH_SHORT).show()
            finish()
            disableTransitions()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(safetyFinish)
        super.onDestroy()
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
