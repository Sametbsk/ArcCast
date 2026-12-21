package com.autocast.player.core

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.service.quicksettings.TileService
import com.autocast.player.service.ClipboardCastTileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AppSettings {

    private const val PREFS_NAME = "autocast_settings"
    private const val KEY_SILENT_SHARE = "silent_share_enabled"
    private const val KEY_QUICK_TILE = "quick_tile_enabled"
    private const val KEY_NOTIF_PASTE = "notif_paste_enabled"
    private const val KEY_WEB_SNIFFER = "web_video_sniffer_enabled"
    private const val KEY_AUDIO_DELAY_MS = "audio_delay_ms"
    private const val KEY_AUDIO_BOOST_PERCENT = "audio_boost_percent"
    private const val KEY_VIDEO_ZOOM_MODE = "video_zoom_mode"
    private const val KEY_CAR_BRIGHTNESS_PERCENT = "car_brightness_percent"
    private const val KEY_AUTO_UPDATE = "auto_update_check_enabled"
    private const val KEY_LAST_UPDATE_CHECK = "last_update_check_ms"
    private const val KEY_ONBOARDING_DONE = "onboarding_completed"
    private const val AUTO_UPDATE_INTERVAL_MS = 12L * 60L * 60L * 1000L

    const val MIN_AUDIO_DELAY_MS = -1000
    const val MAX_AUDIO_DELAY_MS = 1000
    const val AUDIO_DELAY_STEP_MS = 50

    const val MIN_AUDIO_BOOST_PERCENT = 100
    const val MAX_AUDIO_BOOST_PERCENT = 200
    const val AUDIO_BOOST_STEP_PERCENT = 5
    const val DEFAULT_AUDIO_BOOST_PERCENT = 100

    const val MIN_CAR_BRIGHTNESS_PERCENT = 30
    const val MAX_CAR_BRIGHTNESS_PERCENT = 100
    const val CAR_BRIGHTNESS_STEP_PERCENT = 5
    const val DEFAULT_CAR_BRIGHTNESS_PERCENT = 100

    enum class VideoZoomMode(val id: String) {
        FIT("fit"),
        BALANCED("balanced"),
        ZOOM("zoom"),
        STRETCH("stretch");

        companion object {
            fun fromId(id: String?): VideoZoomMode =
                entries.firstOrNull { it.id == id } ?: FIT
        }
    }

    data class Settings(
        val silentShareEnabled: Boolean = true,
        val quickTileEnabled: Boolean = true,
        val notificationPasteActionEnabled: Boolean = true,
        val webVideoSnifferEnabled: Boolean = true,
        val audioDelayMs: Int = 0,
        val audioBoostPercent: Int = DEFAULT_AUDIO_BOOST_PERCENT,
        val videoZoomMode: VideoZoomMode = VideoZoomMode.FIT,
        val carBrightnessPercent: Int = DEFAULT_CAR_BRIGHTNESS_PERCENT,
        val autoUpdateCheckEnabled: Boolean = true
    )

    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp

        val loaded = Settings(
            silentShareEnabled = sp.getBoolean(KEY_SILENT_SHARE, true),
            quickTileEnabled = sp.getBoolean(KEY_QUICK_TILE, true),
            notificationPasteActionEnabled = sp.getBoolean(KEY_NOTIF_PASTE, true),
            webVideoSnifferEnabled = sp.getBoolean(KEY_WEB_SNIFFER, true),
            audioDelayMs = sp.getInt(KEY_AUDIO_DELAY_MS, 0).coerceIn(MIN_AUDIO_DELAY_MS, MAX_AUDIO_DELAY_MS),
            audioBoostPercent = sanitizeAudioBoost(sp.getInt(KEY_AUDIO_BOOST_PERCENT, DEFAULT_AUDIO_BOOST_PERCENT)),
            videoZoomMode = VideoZoomMode.fromId(sp.getString(KEY_VIDEO_ZOOM_MODE, VideoZoomMode.FIT.id)),
            carBrightnessPercent = sanitizeCarBrightness(sp.getInt(KEY_CAR_BRIGHTNESS_PERCENT, DEFAULT_CAR_BRIGHTNESS_PERCENT)),
            autoUpdateCheckEnabled = sp.getBoolean(KEY_AUTO_UPDATE, true)
        )
        _settings.value = loaded
        CarCastController.setAudioDelayMs(loaded.audioDelayMs)
        CarCastController.setAudioBoostPercent(loaded.audioBoostPercent)
        CarCastController.setVideoZoomMode(loaded.videoZoomMode)
        CarCastController.setCarBrightnessPercent(loaded.carBrightnessPercent)
        syncQuickTileComponent(ctx, loaded.quickTileEnabled)
    }

    fun setSilentShareEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_SILENT_SHARE, enabled)?.apply()
        _settings.value = _settings.value.copy(silentShareEnabled = enabled)
    }

    fun setQuickTileEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_QUICK_TILE, enabled)?.apply()
        _settings.value = _settings.value.copy(quickTileEnabled = enabled)
        appContext?.let { syncQuickTileComponent(it, enabled) }
    }

    fun setNotificationPasteActionEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_NOTIF_PASTE, enabled)?.apply()
        _settings.value = _settings.value.copy(notificationPasteActionEnabled = enabled)
        CarCastController.onNotificationUpdate?.invoke()
    }

    fun setWebVideoSnifferEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_WEB_SNIFFER, enabled)?.apply()
        _settings.value = _settings.value.copy(webVideoSnifferEnabled = enabled)
    }

    fun setAudioDelayMs(delayMs: Int) {
        val clamped = delayMs.coerceIn(MIN_AUDIO_DELAY_MS, MAX_AUDIO_DELAY_MS)
        prefs?.edit()?.putInt(KEY_AUDIO_DELAY_MS, clamped)?.apply()
        _settings.value = _settings.value.copy(audioDelayMs = clamped)
        CarCastController.setAudioDelayMs(clamped)
    }

    fun setAudioBoostPercent(percent: Int) {
        val sanitized = sanitizeAudioBoost(percent)
        prefs?.edit()?.putInt(KEY_AUDIO_BOOST_PERCENT, sanitized)?.apply()
        _settings.value = _settings.value.copy(audioBoostPercent = sanitized)
        CarCastController.setAudioBoostPercent(sanitized)
    }

    fun setVideoZoomMode(mode: VideoZoomMode) {
        prefs?.edit()?.putString(KEY_VIDEO_ZOOM_MODE, mode.id)?.apply()
        _settings.value = _settings.value.copy(videoZoomMode = mode)
        CarCastController.setVideoZoomMode(mode)
    }

    fun setCarBrightnessPercent(percent: Int) {
        val sanitized = sanitizeCarBrightness(percent)
        prefs?.edit()?.putInt(KEY_CAR_BRIGHTNESS_PERCENT, sanitized)?.apply()
        _settings.value = _settings.value.copy(carBrightnessPercent = sanitized)
        CarCastController.setCarBrightnessPercent(sanitized)
    }

    private fun sanitizeCarBrightness(percent: Int): Int =
        percent.coerceIn(MIN_CAR_BRIGHTNESS_PERCENT, MAX_CAR_BRIGHTNESS_PERCENT)

    private fun sanitizeAudioBoost(percent: Int): Int =
        percent.coerceIn(MIN_AUDIO_BOOST_PERCENT, MAX_AUDIO_BOOST_PERCENT)

    fun setAutoUpdateCheckEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_AUTO_UPDATE, enabled)?.apply()
        _settings.value = _settings.value.copy(autoUpdateCheckEnabled = enabled)
    }

    fun shouldAutoCheckUpdate(nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = prefs?.getLong(KEY_LAST_UPDATE_CHECK, 0L) ?: 0L
        return (nowMs - last) >= AUTO_UPDATE_INTERVAL_MS
    }

    fun markUpdateChecked(nowMs: Long = System.currentTimeMillis()) {
        prefs?.edit()?.putLong(KEY_LAST_UPDATE_CHECK, nowMs)?.apply()
    }

    fun isOnboardingCompleted(): Boolean =
        prefs?.getBoolean(KEY_ONBOARDING_DONE, false) ?: false

    fun setOnboardingCompleted(completed: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ONBOARDING_DONE, completed)?.apply()
    }

    private fun syncQuickTileComponent(context: Context, enabled: Boolean) {
        val component = ComponentName(context, ClipboardCastTileService::class.java)
        try {
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                component,
                newState,
                PackageManager.DONT_KILL_APP
            )
        } catch (_: Exception) {
        }
        if (enabled) {
            try {
                TileService.requestListeningState(context, component)
            } catch (_: Exception) {
            }
        }
    }
}
