package com.autocast.player.core

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.text.Html
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.autocast.player.R
import com.autocast.player.service.ClipboardCastTileService
import com.autocast.player.service.PlaybackForegroundService
import com.autocast.player.tv.TvChannel
import com.autocast.player.tv.TvChannelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

object CarCastController {

    enum class CastMode { IDLE, VIDEO, WEB }

    enum class VideoQuality(
        val label: String,
        val ytQuality: String,
        val maxWidth: Int,
        val maxHeight: Int,
        val maxBitrate: Int
    ) {
        AUTO("Auto", "default", Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE),
        HD_1080("1080p", "hd1080", 1920, 1080, 10_000_000),
        HD_720("720p", "hd720", 1280, 720, 5_000_000),
        SD_480("480p", "large", 854, 480, 2_500_000),
        SD_360("360p", "medium", 640, 360, 1_200_000)
    }

    sealed interface WebCommand {
        data object TogglePlayPause : WebCommand
        data object ToggleMute : WebCommand
        data object SeekBack : WebCommand
        data object SeekForward : WebCommand
        data class SeekTo(val positionMs: Long) : WebCommand
        data object ApplyQuality : WebCommand
        data object SkipAd : WebCommand
        data object GoBack : WebCommand
        data object Reload : WebCommand
    }

    data class QueueItem(
        val id: String = UUID.randomUUID().toString(),
        val title: String,
        val sourceLabel: String,
        val webUrl: String? = null,
        val startSec: Double = 0.0,
        val mediaUri: Uri? = null
    )

    data class CastState(
        val mode: CastMode = CastMode.IDLE,
        val isCarConnected: Boolean = false,
        val carWidth: Int = 0,
        val carHeight: Int = 0,
        val carDpi: Int = 0,
        val isPlaying: Boolean = false,
        val isMuted: Boolean = false,
        val canSkipAd: Boolean = false,
        val isLiveStream: Boolean = false,
        val snifferDisabled: Boolean = false,
        val activeChannelId: String? = null,
        val preferredQuality: VideoQuality = VideoQuality.AUTO,
        val videoZoomMode: AppSettings.VideoZoomMode = AppSettings.VideoZoomMode.FIT,
        val carBrightnessPercent: Int = AppSettings.DEFAULT_CAR_BRIGHTNESS_PERCENT,
        val activeVideoHeight: Int = 0,
        val mediaTitle: String = "",
        val webUrl: String = "",
        val webStartSec: Double = 0.0,
        val webRequestId: Long = 0L,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val queue: List<QueueItem> = emptyList()
    )

    private const val TAG = "CarCastController"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appContext: Context? = null
    private var playerInstance: ExoPlayer? = null
    private var activeExtractionJob: Job? = null
    private var activeYouTubeMedia: YouTubeStreamExtractor.ExtractedYouTubeMedia? = null
    private var activeYouTubeTier: Int = 0
    private var activeLivePlatformStream: LivePlatformExtractor.ExtractedLiveStream? = null
    private var activeSniffedStream: WebStreamSniffer.SniffedStream? = null
    @Volatile
    private var audioDelayMs: Int = 0
    private val volumeBoostProcessor = VolumeBoostAudioProcessor()
    private var activeResumeKey: String? = null
    private var lastPositionSavedAtMs: Long = 0L
    private var activeSurfaceOwner: Any? = null
    private val LIVE_RETRY_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 12_000L)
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
        PlaybackPositionStore.init(ctx)
        audioDelayMs = AppSettings.settings.value.audioDelayMs
        volumeBoostProcessor.boostPercent = AppSettings.settings.value.audioBoostPercent
        _state.update {
            it.copy(
                videoZoomMode = AppSettings.settings.value.videoZoomMode,
                carBrightnessPercent = AppSettings.settings.value.carBrightnessPercent
            )
        }
        runOnMain {
            if (playerInstance == null) {
                playerInstance = buildPlayer(ctx)
            }
        }
    }

    fun setAudioDelayMs(delayMs: Int) {
        audioDelayMs = delayMs.coerceIn(AppSettings.MIN_AUDIO_DELAY_MS, AppSettings.MAX_AUDIO_DELAY_MS)
    }

    fun setAudioBoostPercent(percent: Int) {
        volumeBoostProcessor.boostPercent = percent.coerceIn(100, 200)
    }

    fun setVideoZoomMode(mode: AppSettings.VideoZoomMode) {
        _state.update { it.copy(videoZoomMode = mode) }
    }

    fun setCarBrightnessPercent(percent: Int) {
        val clamped = percent.coerceIn(AppSettings.MIN_CAR_BRIGHTNESS_PERCENT, AppSettings.MAX_CAR_BRIGHTNESS_PERCENT)
        _state.update { it.copy(carBrightnessPercent = clamped) }
    }

    @OptIn(UnstableApi::class)
    private fun buildPlayer(context: Context): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)

        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(volumeBoostProcessor))
                    .build()
            }

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                videoRendererEventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                out.add(
                    object : MediaCodecVideoRenderer(
                        context,
                        codecAdapterFactory,
                        mediaCodecSelector,
                        allowedVideoJoiningTimeMs,
                        enableDecoderFallback,
                        eventHandler,
                        videoRendererEventListener,
                        DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
                    ) {
                        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                            val offsetUs = audioDelayMs * 1000L
                            val adjustedPosUs = if (offsetUs == 0L) {
                                positionUs
                            } else {
                                (positionUs + offsetUs).coerceAtLeast(0L)
                            }
                            super.render(adjustedPosUs, elapsedRealtimeUs)
                        }
                    }
                )
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000, // minBufferMs
                50_000, // maxBufferMs
                1_500,  // bufferForPlaybackMs
                2_500   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                setAudioAttributes(audioAttributes, true)
                setWakeMode(C.WAKE_MODE_NETWORK)
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (_state.value.mode == CastMode.VIDEO && videoSize.height > 0) {
                            _state.update { it.copy(activeVideoHeight = videoSize.height) }
                        }
                    }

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
                            val detectedLive = if (playbackState == Player.STATE_READY && activeSniffedStream != null) {
                                isCurrentMediaItemLive
                            } else {
                                _state.value.isLiveStream
                            }
                            _state.update {
                                it.copy(
                                    isLiveStream = detectedLive,
                                    durationMs = duration.coerceAtLeast(0L),
                                    positionMs = currentPosition.coerceAtLeast(0L)
                                )
                            }
                            if (playbackState == Player.STATE_READY && activeSniffedStream != null) {
                                notifyStatusChanged()
                            }
                            if (playbackState == Player.STATE_ENDED &&
                                !_state.value.isLiveStream &&
                                _state.value.queue.isNotEmpty()
                            ) {
                                playNextInQueue()
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val current = _state.value
                        val sniffed = activeSniffedStream
                        if (current.mode == CastMode.VIDEO && sniffed != null) {
                            Log.w(
                                TAG,
                                "Sniffed stream playback failed (${error.errorCodeName}); falling back to WebView"
                            )
                            activeSniffedStream = null
                            castWebDirect(
                                url = sniffed.pageUrl,
                                startSec = 0.0,
                                initialTitle = sniffed.pageTitle,
                                disableSniffer = true
                            )
                            return
                        }
                        val liveStream = activeLivePlatformStream
                        if (current.mode == CastMode.VIDEO && liveStream != null) {
                            val resumeSec = if (liveStream.isLive) {
                                0.0
                            } else {
                                (exoPlayer.currentPosition.coerceAtLeast(0L)) / 1000.0
                            }
                            Log.w(
                                TAG,
                                "Native ${liveStream.platform} playback failed (${error.errorCodeName}); falling back to WebView"
                            )
                            activeLivePlatformStream = null
                            castWebDirect(
                                url = liveStream.originalUrl,
                                startSec = resumeSec,
                                initialTitle = liveStream.title,
                                disableSniffer = true
                            )
                            return
                        }
                        val ytMedia = activeYouTubeMedia
                        if (current.mode == CastMode.VIDEO && ytMedia != null) {
                            val fallbackUrl = ytMedia.originalUrl
                            val fallbackTitle = ytMedia.title
                            val resumeSec = (exoPlayer.currentPosition.coerceAtLeast(0L)) / 1000.0
                            Log.w(
                                TAG,
                                "Native YouTube tier $activeYouTubeTier failed (${error.errorCodeName}: " +
                                    "${error.cause?.javaClass?.simpleName} - ${error.cause?.message})"
                            )
                            if (!ytMedia.isLive && activeYouTubeTier == 0 && !ytMedia.hlsUrl.isNullOrBlank()) {
                                playExtractedYouTube(
                                    media = ytMedia,
                                    startSec = resumeSec,
                                    quality = current.preferredQuality,
                                    tier = 1,
                                    playWhenReady = true
                                )
                                return
                            }
                            if (!ytMedia.isLive && activeYouTubeTier < 2 && ytMedia.muxedOptions.isNotEmpty()) {
                                playExtractedYouTube(
                                    media = ytMedia,
                                    startSec = resumeSec,
                                    quality = current.preferredQuality,
                                    tier = 2,
                                    playWhenReady = true
                                )
                                return
                            }
                            Log.w(TAG, "All native YouTube tiers failed; falling back to WebView")
                            activeYouTubeMedia = null
                            activeYouTubeTier = 0
                            castWebDirect(fallbackUrl, resumeSec, fallbackTitle, disableSniffer = true)
                            return
                        }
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
                        notifyStatusChanged()
                    }
                })
            }
    }

    fun onCarSurfaceConnected(width: Int, height: Int, dpi: Int, owner: Any? = null) {
        if (owner != null) {
            activeSurfaceOwner = owner
        }
        _state.update {
            it.copy(
                isCarConnected = true,
                carWidth = width,
                carHeight = height,
                carDpi = dpi
            )
        }
        if (_state.value.preferredQuality == VideoQuality.AUTO && _state.value.mode == CastMode.VIDEO) {
            runOnMain {
                playerInstance?.let { p ->
                    applyExoQualityConstraints(
                        p,
                        VideoQuality.AUTO,
                        preferredAudioLanguage = activeYouTubeMedia?.originalAudioLanguage
                    )
                }
            }
        }
        requestQuickTileRefresh()
    }

    fun onCarSurfaceDisconnected(owner: Any? = null) {
        if (owner != null && activeSurfaceOwner != null && activeSurfaceOwner !== owner) {
            recordCarEvent("onCarSurfaceDisconnected ignored (stale owner)")
            return
        }
        activeSurfaceOwner = null
        recordCarEvent("state -> disconnected")
        _state.update {
            it.copy(
                isCarConnected = false,
                carWidth = 0,
                carHeight = 0,
                carDpi = 0
            )
        }
        if (_state.value.mode == CastMode.IDLE) {
            appContext?.let { PlaybackForegroundService.stop(it) }
        }
        requestQuickTileRefresh()
    }

    fun recordCarEvent(event: String) {
        val ctx = appContext ?: return
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val line = "$time  $event"
        runCatching {
            val prefs = ctx.getSharedPreferences("autocast_car_diag", Context.MODE_PRIVATE)
            val prev = prefs.getString("events", "").orEmpty()
            val lines = prev.lineSequence().filter { it.isNotBlank() }.toMutableList()
            lines.add(line)
            while (lines.size > 20) lines.removeAt(0)
            prefs.edit().putString("events", lines.joinToString("\n")).apply()
        }
    }

    fun getCarEventLog(): String {
        val ctx = appContext ?: return ""
        return runCatching {
            ctx.getSharedPreferences("autocast_car_diag", Context.MODE_PRIVATE)
                .getString("events", "").orEmpty()
        }.getOrDefault("")
    }

    fun playVideo(uri: Uri, title: String) {
        val ctx = appContext ?: return
        runOnMain {
            saveCurrentPositionIfEligible(force = true)
            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeExtractionJob = null
            activeYouTubeMedia = null
            activeYouTubeTier = 0
            activeLivePlatformStream = null
            activeSniffedStream = null
            val resumeKey = buildLocalResumeKey(uri, title)
            activeResumeKey = resumeKey
            val savedMs = PlaybackPositionStore.getSavedPositionMs(resumeKey)
            exoPlayer.apply {
                stop()
                clearMediaItems()
            }
            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    mediaTitle = title,
                    webUrl = "",
                    isPlaying = true,
                    isMuted = false,
                    isLiveStream = false,
                    snifferDisabled = false,
                    activeChannelId = null,
                    activeVideoHeight = 0,
                    positionMs = savedMs,
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            exoPlayer.apply {
                volume = 1f
                applyExoQualityConstraints(this, _state.value.preferredQuality)
                setMediaItem(MediaItem.fromUri(uri))
                if (savedMs > 0L) {
                    seekTo(savedMs)
                }
                prepare()
                play()
            }
            if (savedMs > 0L) {
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.toast_resumed_from, PlaybackPositionStore.formatResumeTime(savedMs)),
                    Toast.LENGTH_SHORT
                ).show()
            }
            notifyStatusChanged()
        }
    }

    fun playLiveChannel(channel: TvChannel) {
        val ctx = appContext ?: return
        runOnMain {
            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeExtractionJob = null
            activeYouTubeMedia = null
            activeYouTubeTier = 0
            activeLivePlatformStream = null
            activeSniffedStream = null
            exoPlayer.apply {
                stop()
                clearMediaItems()
            }
            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    mediaTitle = channel.name,
                    webUrl = "",
                    isPlaying = true,
                    isMuted = false,
                    canSkipAd = false,
                    isLiveStream = true,
                    snifferDisabled = false,
                    activeChannelId = channel.id,
                    activeVideoHeight = 0,
                    positionMs = 0L,
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            exoPlayer.apply {
                volume = 1f
                applyExoQualityConstraints(this, _state.value.preferredQuality)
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
            saveCurrentPositionIfEligible(force = true)
            val isYouTube = CastIntentHelper.isYouTubeUrl(url)
            val isLivePlatform = !isYouTube && LivePlatformExtractor.isSupportedUrl(url)
            val webKey = buildWebResumeKey(url)
            val savedMs = if (startSec <= 0.0 && !isLivePlatform) {
                PlaybackPositionStore.getSavedPositionMs(webKey)
            } else {
                0L
            }
            val effectiveStartSec = if (startSec > 0.0) startSec else savedMs / 1000.0
            if (savedMs > 0L) {
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.toast_resumed_from, PlaybackPositionStore.formatResumeTime(savedMs)),
                    Toast.LENGTH_SHORT
                ).show()
            }

            if (!isYouTube && !isLivePlatform) {
                activeResumeKey = webKey
                castWebDirect(url, effectiveStartSec, initialTitle)
                return@runOnMain
            }

            activeResumeKey = if (!isLivePlatform) webKey else null
            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeYouTubeMedia = null
            activeYouTubeTier = 0
            activeLivePlatformStream = null
            activeSniffedStream = null
            playerInstance?.let { p ->
                p.pause()
                p.stop()
                p.clearMediaItems()
            }
            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    mediaTitle = cleanWebTitle(initialTitle) ?: ctx.getString(R.string.car_loading_title_lower),
                    webUrl = url,
                    webStartSec = effectiveStartSec.coerceAtLeast(0.0),
                    isPlaying = true,
                    isMuted = false,
                    canSkipAd = false,
                    isLiveStream = isLivePlatform,
                    activeChannelId = null,
                    activeVideoHeight = 0,
                    positionMs = (effectiveStartSec * 1000.0).toLong().coerceAtLeast(0L),
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            notifyStatusChanged()

            if (isLivePlatform) {
                activeExtractionJob = controllerScope.launch {
                    val extracted = LivePlatformExtractor.extract(url)
                    if (!isActive || _state.value.mode != CastMode.VIDEO || _state.value.webUrl != url) {
                        return@launch
                    }
                    if (extracted != null) {
                        playExtractedLivePlatform(extracted, effectiveStartSec)
                    } else {
                        Log.w(TAG, "Falling back to WebView + Sniffer for $url")
                        castWebDirect(url, effectiveStartSec, initialTitle, disableSniffer = false)
                    }
                }
                return@runOnMain
            }

            activeExtractionJob = controllerScope.launch {
                val extracted = YouTubeStreamExtractor.extract(url)
                if (!isActive || _state.value.mode != CastMode.VIDEO || _state.value.webUrl != url) {
                    return@launch
                }
                val hasPlayableMedia = extracted != null && (
                    !extracted.hlsUrl.isNullOrBlank() ||
                        extracted.videoOptions.isNotEmpty() ||
                        extracted.muxedOptions.isNotEmpty()
                    )
                if (hasPlayableMedia && extracted != null) {
                    activeYouTubeMedia = extracted
                    val initialTier = when {
                        extracted.isLive && !extracted.hlsUrl.isNullOrBlank() -> 1
                        extracted.videoOptions.isNotEmpty() -> 0
                        !extracted.hlsUrl.isNullOrBlank() -> 1
                        else -> 2
                    }
                    playExtractedYouTube(
                        media = extracted,
                        startSec = effectiveStartSec,
                        quality = _state.value.preferredQuality,
                        tier = initialTier,
                        playWhenReady = true
                    )
                } else {
                    Log.w(TAG, "Falling back to WebView for $url")
                    castWebDirect(url, effectiveStartSec, initialTitle, disableSniffer = true)
                }
            }
        }
    }

    private fun castWebDirect(
        url: String,
        startSec: Double,
        initialTitle: String? = null,
        disableSniffer: Boolean = false
    ) {
        val ctx = appContext ?: return
        runOnMain {
            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeExtractionJob = null
            activeYouTubeMedia = null
            activeYouTubeTier = 0
            activeLivePlatformStream = null
            activeSniffedStream = null
            playerInstance?.let { p ->
                p.pause()
                p.stop()
                p.clearMediaItems()
            }
            _state.update {
                it.copy(
                    mode = CastMode.WEB,
                    mediaTitle = cleanWebTitle(initialTitle) ?: ctx.getString(R.string.car_loading_title_lower),
                    webUrl = url,
                    webStartSec = startSec.coerceAtLeast(0.0),
                    webRequestId = it.webRequestId + 1L,
                    isPlaying = true,
                    isMuted = false,
                    canSkipAd = false,
                    isLiveStream = false,
                    snifferDisabled = disableSniffer,
                    activeChannelId = null,
                    activeVideoHeight = 0,
                    positionMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                    durationMs = 0L
                )
            }
            PlaybackForegroundService.start(ctx)
            notifyStatusChanged()
        }
    }

    @OptIn(UnstableApi::class)
    fun playSniffedStream(stream: WebStreamSniffer.SniffedStream) {
        runOnMain {
            val current = _state.value
            if (current.mode != CastMode.WEB || current.snifferDisabled) return@runOnMain

            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeExtractionJob = null
            activeYouTubeMedia = null
            activeLivePlatformStream = null
            activeSniffedStream = stream

            val userAgent = stream.headers.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value
            val otherHeaders = stream.headers
                .filterKeys { !it.equals("User-Agent", ignoreCase = true) }

            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .apply {
                    if (!userAgent.isNullOrBlank()) {
                        setUserAgent(userAgent)
                    }
                    if (otherHeaders.isNotEmpty()) {
                        setDefaultRequestProperties(otherHeaders)
                    }
                }

            val mediaItemBuilder = MediaItem.Builder()
                .setUri(Uri.parse(stream.streamUrl))
            if (!stream.mimeType.isNullOrBlank()) {
                mediaItemBuilder.setMimeType(stream.mimeType)
            }

            val mediaSource = DefaultMediaSourceFactory(httpFactory)
                .createMediaSource(mediaItemBuilder.build())

            val p = exoPlayer
            p.volume = if (current.isMuted) 0f else 1f
            applyExoQualityConstraints(p, current.preferredQuality)
            p.stop()
            p.setMediaSource(mediaSource)
            p.prepare()
            p.play()

            _state.update {
                it.copy(
                    mode = CastMode.VIDEO,
                    webUrl = stream.pageUrl,
                    mediaTitle = cleanWebTitle(stream.pageTitle) ?: stream.pageTitle.ifBlank { it.mediaTitle },
                    isPlaying = true,
                    canSkipAd = false,
                    isLiveStream = false,
                    snifferDisabled = false,
                    activeChannelId = null,
                    activeVideoHeight = 0,
                    positionMs = 0L,
                    durationMs = 0L
                )
            }
            notifyStatusChanged()
        }
    }

    @OptIn(UnstableApi::class)
    private fun playExtractedLivePlatform(
        stream: LivePlatformExtractor.ExtractedLiveStream,
        startSec: Double
    ) {
        activeLivePlatformStream = stream

        val userAgent = stream.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
        val otherHeaders = stream.headers
            .filterKeys { !it.equals("User-Agent", ignoreCase = true) }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .apply {
                if (!userAgent.isNullOrBlank()) {
                    setUserAgent(userAgent)
                }
                if (otherHeaders.isNotEmpty()) {
                    setDefaultRequestProperties(otherHeaders)
                }
            }

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(stream.streamUrl))
            .setMimeType(stream.mimeType)
            .build()

        val mediaSource = DefaultMediaSourceFactory(httpFactory)
            .createMediaSource(mediaItem)

        val p = exoPlayer
        p.volume = if (_state.value.isMuted) 0f else 1f
        applyExoQualityConstraints(p, _state.value.preferredQuality)
        p.stop()
        p.setMediaSource(mediaSource)
        if (!stream.isLive && startSec > 0.0) {
            p.seekTo((startSec * 1000.0).toLong())
        }
        p.prepare()
        p.play()

        _state.update {
            it.copy(
                mode = CastMode.VIDEO,
                webUrl = stream.originalUrl,
                mediaTitle = cleanWebTitle(stream.title) ?: stream.title.ifBlank { it.mediaTitle },
                isPlaying = true,
                canSkipAd = false,
                isLiveStream = stream.isLive,
                snifferDisabled = false,
                activeChannelId = null,
                activeVideoHeight = 0,
                positionMs = if (stream.isLive) 0L else (startSec * 1000.0).toLong().coerceAtLeast(0L),
                durationMs = 0L
            )
        }
        notifyStatusChanged()
    }

    @OptIn(UnstableApi::class)
    private fun playExtractedYouTube(
        media: YouTubeStreamExtractor.ExtractedYouTubeMedia,
        startSec: Double,
        quality: VideoQuality,
        tier: Int,
        playWhenReady: Boolean
    ) {
        activeYouTubeTier = tier
        val p = exoPlayer
        p.volume = if (_state.value.isMuted) 0f else 1f
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
        val chunkedFactory = ChunkedHttpDataSource.Factory(httpFactory)

        p.stop()
        when (tier) {
            1 -> {
                val hls = media.hlsUrl ?: return
                Log.i(
                    TAG,
                    "Playing YouTube native tier=1 (HLS, live=${media.isLive}, origLang=${media.originalAudioLanguage}, startSec=$startSec)"
                )
                applyExoQualityConstraints(p, quality, preferredAudioLanguage = media.originalAudioLanguage)
                val hlsItem = MediaItem.Builder()
                    .setUri(Uri.parse(hls))
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                p.setMediaSource(DefaultMediaSourceFactory(httpFactory).createMediaSource(hlsItem))
                if (!media.isLive && startSec > 0.0) {
                    p.seekTo((startSec * 1000.0).toLong())
                }
            }
            2 -> {
                val muxed = pickVideoOption(media.muxedOptions, quality) ?: return
                Log.i(TAG, "Playing YouTube native tier=2 (muxed, height=${muxed.height}, startSec=$startSec)")
                p.trackSelectionParameters = p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearVideoSizeConstraints()
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .build()
                val muxedSource = ProgressiveMediaSource.Factory(chunkedFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(muxed.url)))
                p.setMediaSource(muxedSource)
                if (startSec > 0.0) {
                    p.seekTo((startSec * 1000.0).toLong())
                }
            }
            else -> {
                val chosenVideo = pickVideoOption(media.videoOptions, quality) ?: return
                Log.i(
                    TAG,
                    "Playing YouTube native tier=0 (chunked adaptive, height=${chosenVideo.height}, " +
                        "videoOnly=${chosenVideo.isVideoOnly}, codecScore=${chosenVideo.codecScore}, startSec=$startSec)"
                )
                p.trackSelectionParameters = p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .clearVideoSizeConstraints()
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .build()
                val videoSource: MediaSource = ProgressiveMediaSource.Factory(chunkedFactory)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(chosenVideo.url)))
                val finalSource: MediaSource = if (chosenVideo.isVideoOnly && !media.audioUrl.isNullOrBlank()) {
                    val audioSource: MediaSource = ProgressiveMediaSource.Factory(chunkedFactory)
                        .createMediaSource(MediaItem.fromUri(Uri.parse(media.audioUrl)))
                    MergingMediaSource(videoSource, audioSource)
                } else {
                    videoSource
                }
                p.setMediaSource(finalSource)
                if (startSec > 0.0) {
                    p.seekTo((startSec * 1000.0).toLong())
                }
            }
        }

        p.playWhenReady = playWhenReady
        p.prepare()

        _state.update {
            it.copy(
                mode = CastMode.VIDEO,
                mediaTitle = cleanWebTitle(media.title) ?: media.title.ifBlank { it.mediaTitle },
                isLiveStream = media.isLive,
                canSkipAd = false,
                isPlaying = playWhenReady,
                positionMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
            )
        }
        notifyStatusChanged()
    }

    private fun smartAutoCap(): Triple<Int, Int, Int> {
        val h = _state.value.carHeight
        return when {
            h <= 0 -> Triple(1280, 720, 5_000_000)
            h <= 480 -> Triple(854, 480, 2_500_000)
            h <= 768 -> Triple(1280, 720, 5_000_000)
            else -> Triple(1920, 1080, 10_000_000)
        }
    }

    private fun pickVideoOption(
        options: List<YouTubeStreamExtractor.VideoOption>,
        quality: VideoQuality
    ): YouTubeStreamExtractor.VideoOption? {
        if (options.isEmpty()) return null
        val targetMax = if (quality == VideoQuality.AUTO) {
            smartAutoCap().second
        } else {
            quality.maxHeight
        }
        return options.filter { it.height <= targetMax }.maxByOrNull { it.height }
            ?: options.minByOrNull { it.height }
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
            val current = _state.value
            val ytMedia = activeYouTubeMedia
            if (current.mode == CastMode.VIDEO && ytMedia != null && !ytMedia.isLive) {
                if (activeYouTubeTier == 1) {
                    applyExoQualityConstraints(exoPlayer, quality, preferredAudioLanguage = ytMedia.originalAudioLanguage)
                } else {
                    val currentSec = (exoPlayer.currentPosition.coerceAtLeast(0L)) / 1000.0
                    val wasPlaying = exoPlayer.isPlaying
                    playExtractedYouTube(
                        media = ytMedia,
                        startSec = currentSec,
                        quality = quality,
                        tier = activeYouTubeTier,
                        playWhenReady = wasPlaying
                    )
                }
                return@runOnMain
            }
            playerInstance?.let { p ->
                applyExoQualityConstraints(p, quality)
            }
            if (current.mode == CastMode.WEB) {
                _webCommands.tryEmit(WebCommand.ApplyQuality)
            }
        }
    }

    private fun applyExoQualityConstraints(
        player: ExoPlayer,
        quality: VideoQuality,
        preferredAudioLanguage: String? = null
    ) {
        val paramBuilder = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setForceHighestSupportedBitrate(false)
        if (!preferredAudioLanguage.isNullOrBlank()) {
            paramBuilder.setPreferredAudioLanguage(preferredAudioLanguage)
        } else {
            paramBuilder.setPreferredAudioLanguage(null)
        }
        if (quality == VideoQuality.AUTO) {
            val (maxW, maxH, maxBr) = smartAutoCap()
            paramBuilder
                .setMaxVideoSize(maxW, maxH)
                .setMaxVideoBitrate(maxBr)
        } else {
            paramBuilder
                .setMaxVideoSize(quality.maxWidth, quality.maxHeight)
                .setMaxVideoBitrate(quality.maxBitrate)
        }
        player.trackSelectionParameters = paramBuilder.build()
    }

    fun reloadCurrent() {
        runOnMain {
            val current = _state.value
            when (current.mode) {
                CastMode.WEB -> {
                    val url = current.webUrl
                    val resumeSec = current.positionMs / 1000.0
                    val title = current.mediaTitle
                    if (url.isNotBlank()) {
                        hardResetBeforeReload()
                        mainHandler.postDelayed({
                            castWebDirect(url, resumeSec, title, disableSniffer = current.snifferDisabled)
                        }, 80L)
                    } else {
                        _webCommands.tryEmit(WebCommand.Reload)
                    }
                }
                CastMode.VIDEO -> {
                    val sniffed = activeSniffedStream
                    if (sniffed != null) {
                        hardResetBeforeReload()
                        mainHandler.postDelayed({
                            castWeb(sniffed.pageUrl, 0.0, sniffed.pageTitle)
                        }, 80L)
                        return@runOnMain
                    }
                    val live = activeLivePlatformStream
                    if (live != null) {
                        val resumeSec = if (live.isLive) 0.0 else (exoPlayer.currentPosition.coerceAtLeast(0L)) / 1000.0
                        hardResetBeforeReload()
                        mainHandler.postDelayed({
                            castWeb(live.originalUrl, resumeSec, live.title)
                        }, 80L)
                        return@runOnMain
                    }
                    val url = activeYouTubeMedia?.originalUrl ?: current.webUrl
                    if (url.isNotBlank()) {
                        val resumeSec = (exoPlayer.currentPosition.coerceAtLeast(0L)) / 1000.0
                        val title = activeYouTubeMedia?.title ?: current.mediaTitle
                        hardResetBeforeReload()
                        mainHandler.postDelayed({
                            castWeb(url, resumeSec, title)
                        }, 80L)
                    }
                }
                CastMode.IDLE -> Unit
            }
        }
    }

    private fun hardResetBeforeReload() {
        cancelLiveRetry()
        activeExtractionJob?.cancel()
        activeExtractionJob = null
        activeYouTubeMedia = null
        activeYouTubeTier = 0
        activeLivePlatformStream = null
        activeSniffedStream = null
        playerInstance?.let { p ->
            p.pause()
            p.stop()
            p.clearMediaItems()
            p.clearVideoSurface()
        }
        _state.update {
            it.copy(
                mode = CastMode.IDLE,
                isPlaying = false,
                canSkipAd = false,
                activeVideoHeight = 0
            )
        }
    }

    fun updateWebProgress(
        url: String,
        rawTitle: String?,
        currentSec: Double,
        durationSec: Double,
        isPlaying: Boolean,
        isMuted: Boolean,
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

    fun togglePlayPause() {
        runOnMain {
            when (_state.value.mode) {
                CastMode.VIDEO -> {
                    val p = exoPlayer
                    if (p.isPlaying) {
                        saveCurrentPositionIfEligible(force = true)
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

    fun seekBy(deltaMs: Long) {
        when (_state.value.mode) {
            CastMode.VIDEO -> seekVideoBy(deltaMs)
            CastMode.WEB -> {
                val cmd = if (deltaMs >= 0L) WebCommand.SeekForward else WebCommand.SeekBack
                _webCommands.tryEmit(cmd)
            }
            CastMode.IDLE -> Unit
        }
    }

    fun enqueueUrl(url: String, startSec: Double = 0.0, initialTitle: String? = null): Boolean {
        if (_state.value.mode == CastMode.IDLE) {
            castWeb(url, startSec, initialTitle)
            return false
        }
        val source = CastIntentHelper.detectSourceLabel(url)
        val cleanedInitial = cleanWebTitle(initialTitle)
        val displayTitle = cleanedInitial ?: url.removePrefix("https://").removePrefix("http://").take(64)
        val item = QueueItem(
            title = displayTitle,
            sourceLabel = source,
            webUrl = url,
            startSec = startSec.coerceAtLeast(0.0)
        )
        _state.update { it.copy(queue = it.queue + item) }
        notifyStatusChanged()
        if (cleanedInitial == null) {
            resolveQueueItemTitleAsync(item.id, url)
        }
        return true
    }

    private fun resolveQueueItemTitleAsync(itemId: String, url: String) {
        controllerScope.launch(Dispatchers.IO) {
            val resolved = fetchRemoteVideoTitle(url) ?: return@launch
            val cleaned = cleanWebTitle(resolved) ?: return@launch
            withContext(Dispatchers.Main.immediate) {
                var changed = false
                _state.update { current ->
                    val updatedQueue = current.queue.map { entry ->
                        if (entry.id == itemId && entry.title != cleaned) {
                            changed = true
                            entry.copy(title = cleaned)
                        } else {
                            entry
                        }
                    }
                    if (changed) current.copy(queue = updatedQueue) else current
                }
                if (changed) notifyStatusChanged()
            }
        }
    }

    private fun fetchRemoteVideoTitle(url: String): String? {
        if (CastIntentHelper.isYouTubeUrl(url)) {
            fetchYouTubeOEmbedTitle(url)?.let { return it }
        }
        return fetchHtmlPageTitle(url)
    }

    private fun fetchYouTubeOEmbedTitle(url: String): String? {
        var conn: java.net.HttpURLConnection? = null
        return runCatching {
            val encoded = java.net.URLEncoder.encode(url, "UTF-8")
            val endpoint = "https://www.youtube.com/oembed?url=$encoded&format=json"
            conn = (java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }
            if (conn?.responseCode !in 200..299) return@runCatching null
            val body = conn?.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return@runCatching null
            org.json.JSONObject(body).optString("title").trim().takeIf { it.isNotBlank() }
        }.getOrNull().also {
            conn?.disconnect()
        }
    }

    private fun fetchHtmlPageTitle(url: String): String? {
        var conn: java.net.HttpURLConnection? = null
        return runCatching {
            conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
            }
            if (conn?.responseCode !in 200..299) return@runCatching null
            val bytes = ByteArray(32 * 1024)
            val totalRead = conn?.inputStream?.use { input ->
                var offset = 0
                while (offset < bytes.size) {
                    val n = input.read(bytes, offset, bytes.size - offset)
                    if (n <= 0) break
                    offset += n
                }
                offset
            } ?: 0
            if (totalRead <= 0) return@runCatching null
            val snippet = String(bytes, 0, totalRead, Charsets.UTF_8)
            val ogMatch = Regex(
                """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(snippet) ?: Regex(
                """<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:title["']""",
                RegexOption.IGNORE_CASE
            ).find(snippet)
            val raw = ogMatch?.groupValues?.getOrNull(1)
                ?: Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
                    .find(snippet)?.groupValues?.getOrNull(1)
                ?: return@runCatching null
            Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()
                .takeIf { it.isNotBlank() }
        }.getOrNull().also {
            conn?.disconnect()
        }
    }

    fun enqueueVideo(uri: Uri, title: String): Boolean {
        if (_state.value.mode == CastMode.IDLE) {
            playVideo(uri, title)
            return false
        }
        val ctx = appContext
        val source = ctx?.getString(R.string.source_local_video) ?: "Video"
        val item = QueueItem(
            title = title.ifBlank { source },
            sourceLabel = source,
            mediaUri = uri
        )
        _state.update { it.copy(queue = it.queue + item) }
        notifyStatusChanged()
        return true
    }

    fun playNextInQueue(): Boolean {
        val currentQueue = _state.value.queue
        if (currentQueue.isEmpty()) return false
        val next = currentQueue.first()
        _state.update { it.copy(queue = it.queue.drop(1)) }
        playQueueEntry(next)
        return true
    }

    fun playQueueItem(id: String) {
        val target = _state.value.queue.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(queue = it.queue.filterNot { item -> item.id == id }) }
        playQueueEntry(target)
    }

    fun removeQueueItem(id: String) {
        _state.update { it.copy(queue = it.queue.filterNot { item -> item.id == id }) }
        notifyStatusChanged()
    }

    fun clearQueue() {
        if (_state.value.queue.isEmpty()) return
        _state.update { it.copy(queue = emptyList()) }
        notifyStatusChanged()
    }

    fun onWebVideoEnded() {
        runOnMain {
            if (_state.value.mode == CastMode.WEB && _state.value.queue.isNotEmpty()) {
                playNextInQueue()
            }
        }
    }

    private fun playQueueEntry(item: QueueItem) {
        val uri = item.mediaUri
        val url = item.webUrl
        when {
            uri != null -> playVideo(uri, item.title)
            !url.isNullOrBlank() -> castWeb(url, item.startSec, item.title)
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
            saveCurrentPositionIfEligible(force = true)
            activeResumeKey = null
            cancelLiveRetry()
            activeExtractionJob?.cancel()
            activeExtractionJob = null
            activeYouTubeMedia = null
            activeYouTubeTier = 0
            activeLivePlatformStream = null
            activeSniffedStream = null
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
                    canSkipAd = false,
                    isLiveStream = false,
                    snifferDisabled = false,
                    activeChannelId = null,
                    activeVideoHeight = 0,
                    mediaTitle = "",
                    webUrl = "",
                    durationMs = 0L,
                    positionMs = 0L
                )
            }
            notifyStatusChanged()
            ctx?.let { PlaybackForegroundService.stop(it) }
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
            saveCurrentPositionIfEligible(force = false)
        }
    }

    private fun saveCurrentPositionIfEligible(force: Boolean) {
        val state = _state.value
        val key = activeResumeKey ?: return
        if (state.isLiveStream) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPositionSavedAtMs < 5_000L) return

        val posMs: Long
        val durMs: Long
        if (state.mode == CastMode.VIDEO) {
            val p = playerInstance ?: return
            posMs = p.currentPosition.coerceAtLeast(0L)
            durMs = p.duration.coerceAtLeast(0L)
        } else if (state.mode == CastMode.WEB) {
            posMs = state.positionMs
            durMs = state.durationMs
        } else {
            return
        }
        if (durMs <= 0L) return
        lastPositionSavedAtMs = now
        PlaybackPositionStore.updatePosition(key, posMs, durMs)
    }

    private fun buildLocalResumeKey(uri: Uri, title: String): String {
        val cleaned = title.trim()
        return if (cleaned.isNotBlank()) "local:$cleaned" else "local_uri:$uri"
    }

    private fun buildWebResumeKey(url: String): String {
        val ytId = extractYouTubeIdForKey(url)
        if (!ytId.isNullOrBlank()) return "yt:$ytId"
        return "web:${url.substringBefore('#').trim()}"
    }

    private fun extractYouTubeIdForKey(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (host.endsWith("youtu.be")) {
            return uri.pathSegments.firstOrNull()?.takeIf { it.length == 11 }
        }
        if (host.contains("youtube.com")) {
            uri.getQueryParameter("v")?.takeIf { it.length == 11 }?.let { return it }
            val segments = uri.pathSegments
            if (segments.size >= 2 && (segments[0] == "shorts" || segments[0] == "live" || segments[0] == "embed")) {
                return segments[1].takeIf { it.length == 11 }
            }
        }
        return null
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
        "kick",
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
