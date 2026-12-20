package com.autocast.player.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CastIntentHelper

class QueueShareReceiverActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)

        val result = CastIntentHelper.dispatchSharedIntent(this, intent, enqueue = true)
        Toast.makeText(applicationContext, result.message, Toast.LENGTH_SHORT).show()

        if (!AppSettings.settings.value.silentShareEnabled) {
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(mainIntent)
            finish()
            disableTransitions()
        } else if (intent?.type?.startsWith("video/") == true && result.success) {
            window.decorView.postDelayed({
                if (!isFinishing) {
                    finish()
                    disableTransitions()
                }
            }, 180L)
        } else {
            finish()
            disableTransitions()
        }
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
