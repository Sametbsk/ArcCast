package com.autocast.player.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.autocast.player.R
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.core.CastIntentHelper
import com.autocast.player.ui.ClipboardCastActivity
import com.autocast.player.ui.MainActivity

class PlaybackForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        setupMediaSession()
        CarCastController.onNotificationUpdate = {
            syncMediaSession()
            if (CarCastController.state.value.mode == CarCastController.CastMode.IDLE) {
                stopForegroundAndCancel()
                stopSelf()
            } else {
                updateNotification()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY_PAUSE -> {
                CarCastController.togglePlayPause()
            }
            ACTION_STOP -> {
                CarCastController.stopCasting()
                stopForegroundAndCancel()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (CarCastController.state.value.mode == CarCastController.CastMode.IDLE) {
            syncMediaSession()
            stopForegroundAndCancel()
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        syncMediaSession()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        CarCastController.onNotificationUpdate = null
        releaseMediaSession()
        releaseWakeLock()
        stopForegroundAndCancel()
        super.onDestroy()
    }

    private fun stopForegroundAndCancel() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun setupMediaSession() {
        val session = MediaSession(this, "ArcCastSession")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (!CarCastController.state.value.isPlaying) {
                    CarCastController.togglePlayPause()
                }
            }

            override fun onPause() {
                if (CarCastController.state.value.isPlaying) {
                    CarCastController.togglePlayPause()
                }
            }

            override fun onSkipToNext() {
                val state = CarCastController.state.value
                when {
                    state.isLiveStream && state.activeChannelId != null ->
                        CarCastController.switchLiveChannel(1)
                    state.queue.isNotEmpty() ->
                        CarCastController.playNextInQueue()
                    else ->
                        CarCastController.seekBy(10_000L)
                }
            }

            override fun onSkipToPrevious() {
                val state = CarCastController.state.value
                if (state.isLiveStream && state.activeChannelId != null) {
                    CarCastController.switchLiveChannel(-1)
                } else {
                    CarCastController.seekBy(-10_000L)
                }
            }

            override fun onStop() {
                CarCastController.stopCasting()
                stopSelf()
            }

            override fun onSeekTo(pos: Long) {
                CarCastController.seekTo(pos)
            }
        })
        mediaSession = session
    }

    private fun syncMediaSession() {
        val session = mediaSession ?: return
        val state = CarCastController.state.value
        if (state.mode == CarCastController.CastMode.IDLE) {
            session.isActive = false
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                    .build()
            )
            return
        }

        val sourceLabel = when {
            state.isLiveStream && state.activeChannelId != null -> getString(R.string.nav_live_tv)
            state.webUrl.isNotBlank() -> CastIntentHelper.detectSourceLabel(state.webUrl)
            else -> getString(R.string.app_name)
        }
        val title = state.mediaTitle.ifBlank { getString(R.string.app_name) }

        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, sourceLabel)
        if (!state.isLiveStream && state.durationMs > 0L) {
            metadataBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs)
        }
        session.setMetadata(metadataBuilder.build())

        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SEEK_TO

        val keepLiveSessionActive = state.isLiveStream &&
            state.activeChannelId != null &&
            CarCastController.exoPlayer.playWhenReady
        val pbState = when {
            state.isPlaying -> PlaybackState.STATE_PLAYING
            keepLiveSessionActive -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        val speed = if (state.isPlaying) 1f else 0f
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, state.positionMs.coerceAtLeast(0L), speed)
                .build()
        )
        session.isActive = true
    }

    private fun releaseMediaSession() {
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // Safety timeout: 6 hours
            }
        }
        if (wifiLock?.isHeld != true) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFILOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
        wifiLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wifiLock = null
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val state = CarCastController.state.value
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PlaybackForegroundService::class.java).setAction(ACTION_TOGGLE_PLAY_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, PlaybackForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modeLabel = when (state.mode) {
            CarCastController.CastMode.VIDEO -> getString(R.string.mode_video)
            CarCastController.CastMode.WEB -> getString(R.string.mode_web)
            CarCastController.CastMode.IDLE -> getString(R.string.mode_ready)
        }
        val subtitle = state.mediaTitle.ifBlank { getString(R.string.notif_subtitle_active, modeLabel) }
        val toggleLabel = if (state.isPlaying) getString(R.string.btn_pause) else getString(R.string.btn_play)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_cast)
            .setContentTitle("${getString(R.string.notif_title)} · $modeLabel")
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, toggleLabel, toggleIntent)

        if (AppSettings.settings.value.notificationPasteActionEnabled) {
            val pasteIntent = PendingIntent.getActivity(
                this,
                3,
                Intent(this, ClipboardCastActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.btn_notif_paste), pasteIntent)
        }

        return builder
            .addAction(0, getString(R.string.btn_stop), stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "autocast_playback"
        const val NOTIFICATION_ID = 1001
        private const val WAKELOCK_TAG = "AutoCastPlayer:CarPlaybackWakeLock"
        private const val WIFILOCK_TAG = "AutoCastPlayer:CarWifiLock"

        const val ACTION_START = "com.autocast.player.action.START"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.autocast.player.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_STOP = "com.autocast.player.action.STOP"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = context.getString(R.string.notif_channel_desc)
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun start(context: Context) {
            ensureChannel(context)
            val intent = Intent(context, PlaybackForegroundService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Ignore ForegroundServiceStartNotAllowedException in restricted background state.
            }
        }

        fun stop(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            val intent = Intent(context, PlaybackForegroundService::class.java)
            context.stopService(intent)
        }
    }
}
