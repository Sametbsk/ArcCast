package com.autocast.player.core

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.autocast.player.R
import com.autocast.player.service.ClipboardCastTileService
import com.autocast.player.service.PlaybackForegroundService
import com.autocast.player.tv.TvChannel
import com.autocast.player.tv.TvChannelRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object CarCastController {

    enum class CastMode { IDLE, VIDEO, WEB }

    enum class VideoQuality(
        val label: String,
        val ytQuality: String,
        val maxWidth: Int,
        val maxHeight: Int
    ) {
        AUTO("Auto", "default", Int.MAX_VALUE, Int.MAX_VALUE),
        HD_1080("1080p", "hd1080", 1920, 1080),
        HD_720("720p", "hd720", 1280, 720),
        SD_480("480p", "large", 854, 480),
        SD_360("360p", "medium", 640, 360)
    }

    sealed interface WebCommand {
        data object TogglePlayPause : WebCommand
        data object ToggleMute : WebCommand
        data object ToggleCaptions : WebCommand
        data object SeekBack : WebCommand
        data object SeekForward : WebCommand
        data class SeekTo(val positionMs: Long) : WebCommand
        data object ApplyQuality : WebCommand
        data object SkipAd : WebCommand
        data object GoBack : WebCommand
        data object Reload : WebCommand
    }

    data class CastState(
        val mode: CastMode = CastMode.IDLE,
        val isCarConnected: Boolean = false,
        val carWidth: Int = 0,
        val carHeight: Int = 0,
        val carDpi: Int = 0,
        val isPlaying: Boolean = false,
        val isMuted: Boolean = false,
        val captionsEnabled: Boolean = false,
        val canSkipAd: Boolean = false,
        val isLiveStream: Boolean = false,
        val activeChannelId: String? = null,
        val preferredQuality: VideoQuality = VideoQuality.AUTO,
        val mediaTitle: String = "",
        val webUrl: String = "",
        val webStartSec: Double = 0.0,
        val webRequestId: Long = 0L,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var playerInstance: ExoPlayer? = null
    private val LIVE_RETRY_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L)
    private var liveRetryCount = 0
    private var liveRetryRunnable: Runnable? = null

    private val _state = MutableStateFlow(CastState())
    val state: StateFlow<CastState> = _state.asStateFlow()

    private val _webCommands = MutableSharedFlow<WebCommand>(extraBufferCapacity = 16)
    val webCommands: SharedFlow<WebCommand> = _webCommands.asSharedFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    var onNotificationUpdate: (() -> Unit)? = null

    val exoPlayer: ExoPlayer
        get() {
            val existing = playerInstance
            if (existing != null) return existing
            val ctx = requireNotNull(appContext) { "CarCastController.init() must be called first" }
            return buildPlayer(ctx).also { playerInstance = it }
        }

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        runOnMain {
            if (playerInstance == null) {
                playerInstance = buildPlayer(ctx)
            }
        }
    }

    private fun buildPlayer(context: Context): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .build()

        return ExoPlayer.Builder(context)
            .build()
            .apply {
                setAudioAttributes(audioAttributes, true)
                setWakeMode(C.WAKE_MODE_NETWORK)
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (_state.value.mode == CastMode.VIDEO) {
                            _state.update {
                                it.copy(
                                    isPlaying = isPlaying,
                                    durationMs = duration.coerceAtLeast(0L),
                                    positionMs = currentPosition.coerceAtLeast(0L)
                                )
                            }
                            notifyStatusChanged()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            cancelLiveRetry()
                        }
                        if (_state.value.mode == CastMode.VIDEO) {
                            _state.update {
                                it.copy(
                                    durationMs = duration.coerceAtLeast(0L),
                                    positionMs = currentPosition.coerceAtLeast(0L)
                                )
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val current = _state.value
                        if (current.mode == CastMode.VIDEO &&
                            current.isLiveStream &&
                            liveRetryCount < LIVE_RETRY_DELAYS_MS.size
                        ) {
                            val channel = TvChannelRepository.channels.value
                                .firstOrNull { it.id == current.activeChannelId }
                            if (channel != null) {
                                val attempt = liveRetryCount + 1
                                val delayMs = LIVE_RETRY_DELAYS_MS[liveRetryCount++]
                                _errors.tryEmit(
                                    context.getString(
                                        R.string.error_live_reconnecting,
                                        attempt,
                                        LIVE_RETRY_DELAYS_MS.size
                                    )
                                )
                                liveRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                                val retryTask = Runnable {
                                    val latest = _state.value
                                    if (latest.mode == CastMode.VIDEO &&
                                        latest.isLiveStream &&
                                        latest.activeChannelId == channel.id
                                    ) {
                                        exoPlayer.apply {
                                            stop()
                                            setMediaItem(MediaItem.fromUri(Uri.parse(channel.streamUrl)))
                                            prepare()
                                            play()
                                        }
                                    }
                                }
                                liveRetryRunnable = retryTask
                                mainHandler.postDelayed(retryTask, delayMs)
                                return
                            }
                        }
                        _errors.tryEmit(
                            context.getString(R.string.error_playback_failed, error.errorCodeName)
                        )
                    }
                })
            }
    }

    fun onCarSurfaceConnected(width: Int, height: Int, dpi: Int) {
        _state.update {
            it.copy(
                isCarConnected = true,
                carWidth = width,
                carHeight = height,
                carDpi = dpi
            )
        }
        requestQuickTileRefresh()
    }

    fun onCarSurfaceDisconnected() {
        _state.update {
            it.copy(
                isCarConnected = false,
                carWidth = 0,
                carHeight = 0,
                carDpi = 0
            )
        }
        requestQuickTileRefresh()
    }

    fun playVideo(uri: Uri, title: String) {
        val ctx = appContext ?: return
        runOnMain {
            cancelLiveRetry()
            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    mediaTitle = title,
                    isPlaying = true,
                    isMuted = false,
                    captionsEnabled = false,
                    isLiveStream = false,
                    activeChannelId = null,
                    positionMs = 0L,
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            exoPlayer.apply {
                volume = 1f
                val quality = _state.value.preferredQuality
                val paramBuilder = trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                if (quality == VideoQuality.AUTO) {
                    paramBuilder.clearVideoSizeConstraints()
                } else {
                    paramBuilder.setMaxVideoSize(quality.maxWidth, quality.maxHeight)
                }
                trackSelectionParameters = paramBuilder.build()
                stop()
                setMediaItem(MediaItem.fromUri(uri))
                prepare()
                play()
            }
            notifyStatusChanged()
        }
    }

    fun playLiveChannel(channel: TvChannel) {
        val ctx = appContext ?: return
        runOnMain {
            cancelLiveRetry()
            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    mediaTitle = channel.name,
                    isPlaying = true,
                    isMuted = false,
                    captionsEnabled = false,
                    canSkipAd = false,
                    isLiveStream = true,
                    activeChannelId = channel.id,
                    positionMs = 0L,
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            exoPlayer.apply {
                volume = 1f
                val quality = _state.value.preferredQuality
                val paramBuilder = trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                if (quality == VideoQuality.AUTO) {
                    paramBuilder.clearVideoSizeConstraints()
                } else {
                    paramBuilder.setMaxVideoSize(quality.maxWidth, quality.maxHeight)
                }
                trackSelectionParameters = paramBuilder.build()
                stop()
                setMediaItem(MediaItem.fromUri(Uri.parse(channel.streamUrl)))
                prepare()
                play()
            }
            notifyStatusChanged()
        }
    }

    fun switchLiveChannel(delta: Int) {
        val list = TvChannelRepository.channels.value
        if (list.isEmpty()) return
        val currentId = _state.value.activeChannelId
        val currentIdx = list.indexOfFirst { it.id == currentId }
        val nextIdx = if (currentIdx < 0) {
            0
        } else {
            ((currentIdx + delta) % list.size + list.size) % list.size
        }
        playLiveChannel(list[nextIdx])
    }

    fun castWeb(url: String, startSec: Double, initialTitle: String? = null) {
        val ctx = appContext ?: return
        runOnMain {
            cancelLiveRetry()
            playerInstance?.pause()
            _state.update {
                it.copy(
                    mode = CastMode.WEB,
                    mediaTitle = cleanWebTitle(initialTitle) ?: ctx.getString(R.string.car_loading_title_lower),
                    webUrl = url,
                    webStartSec = startSec.coerceAtLeast(0.0),
                    webRequestId = it.webRequestId + 1L,
                    isPlaying = true,
                    isMuted = false,
                    captionsEnabled = false,
                    canSkipAd = false,
                    isLiveStream = false,
                    activeChannelId = null,
                    positionMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            notifyStatusChanged()
        }
    }

    fun updateWebTitle(rawTitle: String?) {
        val cleaned = cleanWebTitle(rawTitle) ?: return
        _state.update { current ->
            if (current.mode != CastMode.WEB || current.mediaTitle == cleaned) {
                return@update current
            }
            mainHandler.post { notifyStatusChanged() }
            current.copy(mediaTitle = cleaned)
        }
    }

    private fun cleanWebTitle(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val stripped = trimmed.replace(TITLE_SUFFIX_REGEX, "").trim()
        if (stripped.isEmpty()) return null
        val lower = stripped.lowercase()
        if (lower in GENERIC_WEB_TITLES ||
            lower.startsWith("http://") ||
            lower.startsWith("https://")
        ) {
            return null
        }
        return stripped
    }

    fun setPreferredQuality(quality: VideoQuality) {
        _state.update { it.copy(preferredQuality = quality) }
        runOnMain {
            playerInstance?.let { p ->
                val paramBuilder = p.trackSelectionParameters.buildUpon()
                if (quality == VideoQuality.AUTO) {
                    paramBuilder.clearVideoSizeConstraints()
                } else {
                    paramBuilder.setMaxVideoSize(quality.maxWidth, quality.maxHeight)
                }
                p.trackSelectionParameters = paramBuilder.build()
            }
            if (_state.value.mode == CastMode.WEB) {
                _webCommands.tryEmit(WebCommand.ApplyQuality)
            }
        }
    }

    fun updateWebProgress(
        url: String,
        rawTitle: String?,
        currentSec: Double,
        durationSec: Double,
        isPlaying: Boolean,
        isMuted: Boolean,
        captionsEnabled: Boolean,
        canSkipAd: Boolean
    ) {
        val cleanedTitle = cleanWebTitle(rawTitle)
        _state.update { current ->
            if (current.mode != CastMode.WEB) return@update current
            val changedPlaying = current.isPlaying != isPlaying
            val changedTitle = cleanedTitle != null && cleanedTitle != current.mediaTitle
            val updated = current.copy(
                webUrl = if (url.isNotBlank() && url != "about:blank") url else current.webUrl,
                webStartSec = currentSec.coerceAtLeast(0.0),
                positionMs = (currentSec * 1000.0).toLong().coerceAtLeast(0L),
                durationMs = (durationSec * 1000.0).toLong().coerceAtLeast(0L),
                isPlaying = isPlaying,
                isMuted = isMuted,
                captionsEnabled = captionsEnabled,
                canSkipAd = canSkipAd,
                mediaTitle = cleanedTitle ?: current.mediaTitle
            )
            if (changedPlaying || changedTitle) {
                mainHandler.post { notifyStatusChanged() }
            }
            updated
        }
    }

    fun skipAd() {
        runOnMain {
            if (_state.value.mode == CastMode.WEB) {
                _webCommands.tryEmit(WebCommand.SkipAd)
            }
        }
    }

    fun updateWebMuted(isMuted: Boolean) {
        _state.update { current ->
            if (current.mode != CastMode.WEB) return@update current
            current.copy(isMuted = isMuted)
        }
    }

    fun updateWebCaptions(enabled: Boolean) {
        _state.update { current ->
            if (current.mode != CastMode.WEB) return@update current
            current.copy(captionsEnabled = enabled)
        }
    }

    fun toggleMute() {
        runOnMain {
            when (_state.value.mode) {
                CastMode.VIDEO -> {
                    val p = exoPlayer
                    val muteNow = p.volume > 0f
                    p.volume = if (muteNow) 0f else 1f
                    _state.update { it.copy(isMuted = muteNow) }
                }
                CastMode.WEB -> {
                    _webCommands.tryEmit(WebCommand.ToggleMute)
                }
                CastMode.IDLE -> Unit
            }
        }
    }

    fun toggleCaptions() {
        runOnMain {
            when (_state.value.mode) {
                CastMode.VIDEO -> {
                    val newEnabled = !_state.value.captionsEnabled
                    val p = exoPlayer
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !newEnabled)
                        .build()
                    _state.update { it.copy(captionsEnabled = newEnabled) }
                }
                CastMode.WEB -> {
                    _webCommands.tryEmit(WebCommand.ToggleCaptions)
                }
                CastMode.IDLE -> Unit
            }
        }
    }

    fun togglePlayPause() {
        runOnMain {
            when (_state.value.mode) {
                CastMode.VIDEO -> {
                    val p = exoPlayer
                    if (p.isPlaying) {
                        p.pause()
                    } else {
                        if (p.playbackState == Player.STATE_ENDED) {
                            p.seekTo(0L)
                        }
                        p.play()
                    }
                }
                CastMode.WEB -> {
                    _webCommands.tryEmit(WebCommand.TogglePlayPause)
                }
                CastMode.IDLE -> Unit
            }
        }
    }

    fun seekTo(positionMs: Long) {
        when (_state.value.mode) {
            CastMode.VIDEO -> seekVideoTo(positionMs)
            CastMode.WEB -> {
                val dur = _state.value.durationMs
                val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
                _state.update { it.copy(positionMs = clamped) }
                _webCommands.tryEmit(WebCommand.SeekTo(clamped))
            }
            CastMode.IDLE -> Unit
        }
    }

    fun seekVideoBy(deltaMs: Long) {
        runOnMain {
            if (_state.value.mode != CastMode.VIDEO) return@runOnMain
            val p = exoPlayer
            val duration = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (p.currentPosition + deltaMs).coerceIn(0L, duration)
            p.seekTo(target)
            refreshVideoPosition()
        }
    }

    fun seekVideoTo(positionMs: Long) {
        runOnMain {
            if (_state.value.mode != CastMode.VIDEO) return@runOnMain
            val p = exoPlayer
            val duration = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            p.seekTo(positionMs.coerceIn(0L, duration))
            refreshVideoPosition()
        }
    }

    fun sendWebCommand(command: WebCommand) {
        _webCommands.tryEmit(command)
    }

    fun stopCasting() {
        val ctx = appContext
        runOnMain {
            cancelLiveRetry()
            playerInstance?.let { p ->
                p.pause()
                p.stop()
                p.clearMediaItems()
            }
            _state.update {
                it.copy(
                    mode = CastMode.IDLE,
                    isPlaying = false,
                    isMuted = false,
                    captionsEnabled = false,
                    canSkipAd = false,
                    isLiveStream = false,
                    activeChannelId = null,
                    mediaTitle = "",
                    durationMs = 0L,
                    positionMs = 0L
                )
            }
            ctx?.let { PlaybackForegroundService.stop(it) }
            notifyStatusChanged()
        }
    }

    fun refreshVideoPosition() {
        runOnMain {
            val p = playerInstance ?: return@runOnMain
            if (_state.value.mode != CastMode.VIDEO) return@runOnMain
            _state.update {
                it.copy(
                    positionMs = p.currentPosition.coerceAtLeast(0L),
                    durationMs = p.duration.coerceAtLeast(0L)
                )
            }
        }
    }

    private fun cancelLiveRetry() {
        liveRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        liveRetryRunnable = null
        liveRetryCount = 0
    }

    private fun requestQuickTileRefresh() {
        if (!AppSettings.settings.value.quickTileEnabled) return
        appContext?.let { ctx ->
            runCatching {
                TileService.requestListeningState(
                    ctx,
                    ComponentName(ctx, ClipboardCastTileService::class.java)
                )
            }
        }
    }

    private fun notifyStatusChanged() {
        onNotificationUpdate?.invoke()
    }

    private val TITLE_SUFFIX_REGEX = Regex(
        """\s*(?:[-–|:/]\s*(?:YouTube|Instagram|TikTok|X|Twitter|Twitch|Vimeo|Dailymotion|Reddit|Facebook)|\s+on\s+(?:Instagram|X|Twitter|Vimeo|Reddit|Facebook))\s*$""",
        RegexOption.IGNORE_CASE
    )

    private val GENERIC_WEB_TITLES = setOf(
        "about:blank",
        "youtube",
        "m.youtube.com",
        "www.youtube.com",
        "instagram",
        "tiktok",
        "x",
        "twitter",
        "facebook",
        "reddit",
        "twitch",
        "vimeo",
        "dailymotion"
    )

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
