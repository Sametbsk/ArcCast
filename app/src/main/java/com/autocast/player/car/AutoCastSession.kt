package com.autocast.player.car

import android.content.Intent
import androidx.car.app.Screen
import androidx.car.app.Session

class AutoCastSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        return AutoCastScreen(carContext)
    }
}
