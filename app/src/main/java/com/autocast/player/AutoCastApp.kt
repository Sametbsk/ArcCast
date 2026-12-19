package com.autocast.player

import android.app.Application
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.core.ShareShortcutHelper
import com.autocast.player.service.PlaybackForegroundService
import com.autocast.player.tv.TvChannelRepository

class AutoCastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PlaybackForegroundService.ensureChannel(this)
        AppSettings.init(this)
        CarCastController.init(this)
        TvChannelRepository.init(this)
        ShareShortcutHelper.publishShareShortcut(this)
    }
}
