package com.autocast.player.car

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.autocast.player.BuildConfig
import com.autocast.player.R
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.core.CastIntentHelper
import com.autocast.player.core.WebStreamSniffer
import com.autocast.player.databinding.PresentationCarBinding
import com.autocast.player.tv.TvChannelRepository
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

class CarPresentation(
    carContext: Context,
    display: Display,
    private val onOpenLiveTv: (() -> Unit)? = null
) : Presentation(carContext, display) {

    private lateinit var binding: PresentationCarBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var carWebView: CarWebView? = null
    private var lastLoadedRequestId: Long = -1L
    @Volatile
    private var activeWebRequestId: Long = -1L
    @Volatile
    private var activeWebPageUrl: String = ""
    @Volatile
    private var activeWebUserAgent: String = MOBILE_UA
    @Volatile
    private var sniffedForRequestId: Long = -1L
    private val probedUrlsForRequest = Collections.synchronizedSet(HashSet<String>())
    private val probedCountForRequest = AtomicInteger(0)
    private var endedReportedRequestId: Long = -1L
    private var pendingStartSec: Double = 0.0

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var progressPollerJob: Job? = null
    private var unmuteJob: Job? = null
    private var loadingTimeoutJob: Job? = null
    private var hudAutoHideJob: Job? = null
    private var isLoadingVisible: Boolean = false
    private var hasRenderedFrameForCurrentVideo: Boolean = false
    private var lastVideoKey: String = ""
    private var playerListenerAttached: Boolean = false

    private val blackPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF000000.toInt())
        }
    }

    private val exoPlayerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (CarCastController.state.value.mode != CarCastController.CastMode.VIDEO) return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (hasRenderedFrameForCurrentVideo) return
                    val state = CarCastController.state.value
                    showLoadingOverlay(
                        title = state.mediaTitle.ifBlank {
                            if (state.isLiveStream) {
                                context.getString(R.string.car_loading_live_tv)
                            } else {
                                context.getString(R.string.car_loading_title)
                            }
                        },
                        subtitle = if (state.isLiveStream) {
                            context.getString(R.string.car_loading_live_subtitle)
                        } else {
                            context.getString(R.string.car_loading_video_subtitle)
                        },
                        timeoutMs = if (state.isLiveStream) 15_000L else 10_000L
                    )
                }
                Player.STATE_READY, Player.STATE_ENDED -> {
                    if (playbackState == Player.STATE_READY) {
                        hasRenderedFrameForCurrentVideo = true
                        hideWebError()
                    }
                    hideLoadingOverlay(animate = true)
                }
                Player.STATE_IDLE -> Unit
            }
        }

        override fun onRenderedFirstFrame() {
            hasRenderedFrameForCurrentVideo = true
            hideWebError()
            hideLoadingOverlay(animate = true)
        }

        override fun onPlayerError(error: PlaybackException) {
            val state = CarCastController.state.value
            if (state.mode == CarCastController.CastMode.VIDEO && state.isLiveStream) {
                val name = state.mediaTitle.ifBlank { context.getString(R.string.nav_live_tv) }
                showWebError(context.getString(R.string.car_live_stream_error, name))
            } else {
                hideLoadingOverlay(animate = false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = PresentationCarBinding.inflate(layoutInflater)
        setContentView(binding.root)

        observeState()
        observeWebCommands()
        observeLiveChannels()
    }

    private fun observeLiveChannels() {
        scope.launch {
            TvChannelRepository.channels.collectLatest { channels ->
                if (!::binding.isInitialized) return@collectLatest
                val vis = if (channels.isNotEmpty() && onOpenLiveTv != null) View.VISIBLE else View.GONE
                binding.standbyLiveTvBtn.visibility = vis
            }
        }
    }

    private fun observeState() {
        scope.launch {
            CarCastController.state.collectLatest { state ->
                if (!::binding.isInitialized) return@collectLatest
                if (state.carWidth > 0 && state.carHeight > 0) {
                    binding.standbyResolution.text = "${state.carWidth}×${state.carHeight} (${state.carDpi} dpi)"
                }
                if (isLoadingVisible && state.mediaTitle.isNotBlank()) {
                    binding.loadingTitle.text = state.mediaTitle
                }

                when (state.mode) {
                    CarCastController.CastMode.IDLE -> showStandby()
                    CarCastController.CastMode.VIDEO -> showVideo(state)
                    CarCastController.CastMode.WEB -> showWeb(state)
                }
                applyCarBrightness(
                    percent = state.carBrightnessPercent,
                    active = state.mode != CarCastController.CastMode.IDLE
                )
                updateCarTouchHud(state)
            }
        }
    }

    private fun applyCarBrightness(percent: Int, active: Boolean) {
        if (!active || percent >= 100) {
            binding.carDimOverlay.visibility = View.GONE
            binding.carDimOverlay.alpha = 0f
            return
        }
        val dimAlpha = ((100 - percent).coerceIn(0, 100) / 100f) * 0.70f
        binding.carDimOverlay.alpha = dimAlpha
        binding.carDimOverlay.visibility = View.VISIBLE
    }

    private fun observeWebCommands() {
        scope.launch {
            CarCastController.webCommands.collectLatest { command ->
                handleWebCommand(command)
            }
        }
    }

    private fun showStandby() {
        stopProgressPoller()
        detachPlayerListener()
        hideLoadingOverlay(animate = false)
        hideWebError()
        hideCarTouchHud()
        binding.carPlayerView.player = null
        binding.carPlayerView.visibility = View.GONE
        hideCarTouchHud()
        destroyCarWebView()
        binding.webViewContainer.visibility = View.GONE
        binding.fullscreenContainer.visibility = View.GONE
        binding.standbyContainer.visibility = View.VISIBLE
        lastLoadedRequestId = -1L
        activeWebRequestId = -1L
        activeWebPageUrl = ""
        sniffedForRequestId = -1L
        probedUrlsForRequest.clear()
        probedCountForRequest.set(0)
        endedReportedRequestId = -1L
        hasRenderedFrameForCurrentVideo = false
        lastVideoKey = ""
    }

    private fun showVideo(state: CarCastController.CastState) {
        stopProgressPoller()
        hideWebError()
        destroyCarWebView()
        val videoKey = "${state.activeChannelId.orEmpty()}|${state.webUrl}|${state.isLiveStream}"
        if (videoKey != lastVideoKey) {
            lastVideoKey = videoKey
            hasRenderedFrameForCurrentVideo = false
        }
        binding.webViewContainer.visibility = View.GONE
        binding.fullscreenContainer.visibility = View.GONE
        binding.standbyContainer.visibility = View.GONE
        binding.carPlayerView.visibility = View.VISIBLE
        applyVideoZoomMode(state.videoZoomMode)
        val player = CarCastController.exoPlayer
        if (binding.carPlayerView.player !== player) {
            binding.carPlayerView.player = player
        }
        attachPlayerListener()
        when (player.playbackState) {
            Player.STATE_BUFFERING, Player.STATE_IDLE -> {
                if (!hasRenderedFrameForCurrentVideo) {
                    showLoadingOverlay(
                        title = state.mediaTitle.ifBlank {
                            if (state.isLiveStream) {
                                context.getString(R.string.car_loading_live_tv)
                            } else {
                                context.getString(R.string.car_loading_title)
                            }
                        },
                        subtitle = if (state.isLiveStream) {
                            context.getString(R.string.car_loading_live_subtitle)
                        } else {
                            context.getString(R.string.car_loading_video_subtitle)
                        },
                        timeoutMs = if (state.isLiveStream) 15_000L else 10_000L
                    )
                }
            }
            Player.STATE_READY -> {
                hasRenderedFrameForCurrentVideo = true
                hideLoadingOverlay(animate = true)
            }
            Player.STATE_ENDED -> hideLoadingOverlay(animate = false)
        }
        lastLoadedRequestId = -1L
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun applyVideoZoomMode(mode: AppSettings.VideoZoomMode) {
        val playerView = binding.carPlayerView
        when (mode) {
            AppSettings.VideoZoomMode.FIT -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                playerView.scaleX = 1f
                playerView.scaleY = 1f
            }
            AppSettings.VideoZoomMode.BALANCED -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                playerView.scaleX = 1.18f
                playerView.scaleY = 1.18f
            }
            AppSettings.VideoZoomMode.ZOOM -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                playerView.scaleX = 1f
                playerView.scaleY = 1f
            }
            AppSettings.VideoZoomMode.STRETCH -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                playerView.scaleX = 1f
                playerView.scaleY = 1f
            }
        }
    }

    private fun showWeb(state: CarCastController.CastState) {
        detachPlayerListener()
        hasRenderedFrameForCurrentVideo = false
        lastVideoKey = ""
        binding.carPlayerView.player = null
        binding.carPlayerView.visibility = View.GONE
        hideCarTouchHud()
        binding.standbyContainer.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE

        val needsNewLoad = lastLoadedRequestId != state.webRequestId && state.webUrl.isNotBlank()
        if (needsNewLoad) {
            stopProgressPoller()
            destroyCarWebView()
            val wv = createCarWebView().also { created ->
                carWebView = created
                binding.webViewContainer.addView(
                    created,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            lastLoadedRequestId = state.webRequestId
            activeWebRequestId = state.webRequestId
            activeWebPageUrl = state.webUrl
            sniffedForRequestId = -1L
            probedUrlsForRequest.clear()
            probedCountForRequest.set(0)
            endedReportedRequestId = -1L
            pendingStartSec = state.webStartSec
            val targetUa = if (CastIntentHelper.isYouTubeUrl(state.webUrl)) MOBILE_UA else DESKTOP_UA
            activeWebUserAgent = targetUa
            if (wv.settings.userAgentString != targetUa) {
                wv.settings.userAgentString = targetUa
            }
            val source = CastIntentHelper.detectSourceLabel(state.webUrl)
            val subtitle = if (source == "Web") {
                context.getString(R.string.car_loading_video_subtitle)
            } else {
                context.getString(R.string.car_loading_source_subtitle, source)
            }
            showLoadingOverlay(
                title = state.mediaTitle.ifBlank { context.getString(R.string.car_loading_title) },
                subtitle = subtitle,
                timeoutMs = 8_500L
            )
            hideWebError()
            wv.loadUrl(state.webUrl)
        } else if (carWebView == null) {
            carWebView = createCarWebView().also { created ->
                binding.webViewContainer.addView(
                    created,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            lastLoadedRequestId = -1L
        }
        startProgressPoller()
    }

    private fun showLoadingOverlay(title: String, subtitle: String, timeoutMs: Long = 9000L) {
        if (!::binding.isInitialized) return
        val resolvedTitle = title.ifBlank { context.getString(R.string.car_loading_title) }
        if (isLoadingVisible && binding.loadingOverlay.visibility == View.VISIBLE) {
            binding.loadingTitle.text = resolvedTitle
            binding.loadingSubtitle.text = subtitle
            return
        }
        loadingTimeoutJob?.cancel()
        binding.loadingOverlay.animate().cancel()
        binding.loadingTitle.text = resolvedTitle
        binding.loadingSubtitle.text = subtitle
        binding.loadingOverlay.alpha = 1f
        binding.loadingOverlay.visibility = View.VISIBLE
        isLoadingVisible = true
        loadingTimeoutJob = scope.launch {
            delay(timeoutMs)
            val state = CarCastController.state.value
            if (state.mode == CarCastController.CastMode.VIDEO &&
                state.isLiveStream &&
                !hasRenderedFrameForCurrentVideo
            ) {
                val name = state.mediaTitle.ifBlank { context.getString(R.string.nav_live_tv) }
                showWebError(context.getString(R.string.car_live_stream_error, name))
            } else {
                hideLoadingOverlay(animate = true)
            }
        }
    }

    private fun hideLoadingOverlay(animate: Boolean) {
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = null
        if (!::binding.isInitialized) return
        if (!isLoadingVisible && binding.loadingOverlay.visibility != View.VISIBLE) return
        isLoadingVisible = false
        binding.loadingOverlay.animate().cancel()
        if (animate) {
            binding.loadingOverlay.animate()
                .alpha(0f)
                .setDuration(240L)
                .withEndAction {
                    binding.loadingOverlay.visibility = View.GONE
                    binding.loadingOverlay.alpha = 1f
                }
                .start()
        } else {
            binding.loadingOverlay.visibility = View.GONE
            binding.loadingOverlay.alpha = 1f
        }
    }

    private fun showWebError(message: String) {
        if (!::binding.isInitialized) return
        hideLoadingOverlay(animate = false)
        binding.webErrorSubtitle.text = message
        binding.webErrorOverlay.visibility = View.VISIBLE
    }

    private fun hideWebError() {
        if (!::binding.isInitialized) return
        binding.webErrorOverlay.visibility = View.GONE
    }

    private fun attachPlayerListener() {
        if (playerListenerAttached) return
        CarCastController.exoPlayer.addListener(exoPlayerListener)
        playerListenerAttached = true
    }

    private fun detachPlayerListener() {
        if (!playerListenerAttached) return
        CarCastController.exoPlayer.removeListener(exoPlayerListener)
        playerListenerAttached = false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createCarWebView(): CarWebView {
        return CarWebView(context).apply {
            keepAliveWhenScreenOff = true
            setBackgroundColor(0xFF000000.toInt())

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                setSupportZoom(true)
                builtInZoomControls = false
                displayZoomControls = false
                userAgentString = MOBILE_UA
            }

            val webViewRef = this
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webViewRef, true)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (request != null &&
                        !request.isForMainFrame &&
                        AppSettings.settings.value.webVideoSnifferEnabled &&
                        !CarCastController.state.value.snifferDisabled &&
                        CarCastController.state.value.mode == CarCastController.CastMode.WEB &&
                        activeWebRequestId != -1L &&
                        sniffedForRequestId != activeWebRequestId
                    ) {
                        val streamUrl = request.url?.toString().orEmpty()
                        val pageUrl = activeWebPageUrl
                        val capturedRequestId = activeWebRequestId
                        val mimeType = WebStreamSniffer.detectMimeType(streamUrl, pageUrl)
                        if (mimeType != null) {
                            sniffedForRequestId = capturedRequestId
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(streamUrl)
                                    ?: CookieManager.getInstance().getCookie(pageUrl)
                            }.getOrNull()
                            val headers = WebStreamSniffer.buildHeaders(
                                requestHeaders = request.requestHeaders,
                                streamUrl = streamUrl,
                                pageUrl = pageUrl,
                                fallbackUserAgent = activeWebUserAgent,
                                cookie = cookie
                            )
                            val pageTitle = CarCastController.state.value.mediaTitle
                            Log.i("CarPresentation", "Sniffed stream ($mimeType): $streamUrl")
                            scope.launch {
                                CarCastController.playSniffedStream(
                                    WebStreamSniffer.SniffedStream(
                                        streamUrl = streamUrl,
                                        pageUrl = pageUrl,
                                        pageTitle = pageTitle,
                                        headers = headers,
                                        mimeType = mimeType
                                    )
                                )
                            }
                        } else if (WebStreamSniffer.isProbeCandidate(streamUrl, pageUrl, request.requestHeaders) &&
                            probedUrlsForRequest.add(streamUrl) &&
                            probedCountForRequest.incrementAndGet() <= MAX_SNIFFER_PROBES_PER_PAGE
                        ) {
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(streamUrl)
                                    ?: CookieManager.getInstance().getCookie(pageUrl)
                            }.getOrNull()
                            val headers = WebStreamSniffer.buildHeaders(
                                requestHeaders = request.requestHeaders,
                                streamUrl = streamUrl,
                                pageUrl = pageUrl,
                                fallbackUserAgent = activeWebUserAgent,
                                cookie = cookie
                            )
                            scope.launch {
                                val probedMime = WebStreamSniffer.probeManifestMimeType(streamUrl, headers)
                                if (probedMime != null &&
                                    activeWebRequestId == capturedRequestId &&
                                    sniffedForRequestId != capturedRequestId
                                ) {
                                    sniffedForRequestId = capturedRequestId
                                    val pageTitle = CarCastController.state.value.mediaTitle
                                    Log.i("CarPresentation", "Probed stream ($probedMime): $streamUrl")
                                    CarCastController.playSniffedStream(
                                        WebStreamSniffer.SniffedStream(
                                            streamUrl = streamUrl,
                                            pageUrl = pageUrl,
                                            pageTitle = pageTitle,
                                            headers = headers,
                                            mimeType = probedMime
                                        )
                                    )
                                }
                            }
                        } else if (BuildConfig.DEBUG) {
                            val lower = streamUrl.lowercase(Locale.US)
                            if (lower.contains("m3u8") ||
                                lower.contains(".mpd") ||
                                lower.contains(".mp4") ||
                                lower.contains("chunklist") ||
                                lower.contains("manifest") ||
                                lower.contains("/hls")
                            ) {
                                Log.d("CarPresentation", "Skipped media-like URL: $streamUrl")
                            }
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase(Locale.US)
                    return scheme != "http" && scheme != "https"
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    hideWebError()
                    applyCinemaMode(view ?: return)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    val code = error?.errorCode ?: 0
                    if (code == WebViewClient.ERROR_UNSUPPORTED_SCHEME) return
                    if (code == WebViewClient.ERROR_UNKNOWN &&
                        request.url.toString() != view?.url &&
                        !isLoadingVisible
                    ) {
                        return
                    }
                    val message = when (code) {
                        WebViewClient.ERROR_HOST_LOOKUP,
                        WebViewClient.ERROR_CONNECT,
                        WebViewClient.ERROR_PROXY_AUTHENTICATION ->
                            context.getString(R.string.car_web_error_network)
                        WebViewClient.ERROR_TIMEOUT ->
                            context.getString(R.string.car_web_error_timeout)
                        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE ->
                            context.getString(R.string.car_web_error_ssl)
                        else ->
                            context.getString(R.string.car_web_error_generic, code)
                    }
                    showWebError(message)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val startSec = pendingStartSec
                    pendingStartSec = 0.0
                    injectResumeAndAutoPlay(view ?: return, startSec)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun getDefaultVideoPoster(): Bitmap = blackPosterBitmap

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    CarCastController.updateWebTitle(title)
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    binding.webViewContainer.visibility = View.GONE
                    binding.fullscreenContainer.removeAllViews()
                    binding.fullscreenContainer.addView(
                        view,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    binding.fullscreenContainer.visibility = View.VISIBLE
                }

                override fun onHideCustomView() {
                    exitCustomFullscreen()
                }
            }
        }
    }

    private fun exitCustomFullscreen() {
        val view = customView ?: return
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
    }

    private fun injectResumeAndAutoPlay(view: WebView, startSec: Double) {
        applyCinemaMode(view)
        val seekCode = if (startSec > 1.0) {
            "if (!didSeek) { try { v.currentTime = $startSec; didSeek = true; } catch(e) {} }"
        } else {
            ""
        }
        val js = """
            (function() {
                var attempts = 0;
                var didSeek = false;
                var unmuteSel = '.ytp-unmute, button.ytp-unmute, .ytm-mute-button, button[aria-label*="Unmute" i], button[aria-label*="Sesi aç" i], button[aria-label*="Sesi ac" i], button[aria-label*="Audio is muted" i], button[aria-label*="Toggle audio" i], button[aria-label*="Play" i], button[aria-label*="Oynat" i], [data-testid="playButton"], .vjs-big-play-button, .vp-play-button, .plyr__control--overlaid';
                function tryUnmuteAndPlay() {
                    if (typeof window.__autocastIsolateMedia === 'function') {
                        window.__autocastIsolateMedia();
                    }
                    var btn = document.querySelector(unmuteSel);
                    if (btn && btn.offsetParent !== null) {
                        try { btn.click(); } catch(e) {}
                    }
                    var v = document.querySelector('video.autocast-primary-video') || document.querySelector('video');
                    if (v) {
                        $seekCode
                        try {
                            v.playsInline = true;
                            v.controls = false;
                            v.muted = false;
                            v.volume = 1.0;
                        } catch(e) {}
                        if (v.paused) {
                            var p = v.play();
                            if (p && typeof p.catch === 'function') {
                                p.catch(function() {
                                    try {
                                        v.muted = true;
                                        var p2 = v.play();
                                        if (p2 && typeof p2.catch === 'function') { p2.catch(function(){}); }
                                    } catch(e2) {}
                                });
                            }
                        }
                    }
                    var videos = document.querySelectorAll('video');
                    var anyPlaying = false;
                    for (var k = 0; k < videos.length; k++) {
                        if (!videos[k].paused && videos[k].readyState >= 2) { anyPlaying = true; break; }
                    }
                    if (!anyPlaying) {
                        var playBtns = document.querySelectorAll('.vjs-big-play-button, .jw-icon-display, .plyr__control--overlaid, .clappr-play-button, button[aria-label="Play"]');
                        for (var b = 0; b < playBtns.length; b++) {
                            try {
                                var pBtn = playBtns[b];
                                var br = pBtn.getBoundingClientRect();
                                if (br.width > 0 && br.height > 0) {
                                    pBtn.click();
                                    break;
                                }
                            } catch (e) {}
                        }
                    }
                    if (++attempts < 16) {
                        setTimeout(tryUnmuteAndPlay, 500);
                    }
                }
                setTimeout(tryUnmuteAndPlay, 300);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)

        unmuteJob?.cancel()
        unmuteJob = scope.launch {
            for (waitMs in listOf(1200L, 1400L, 1600L)) {
                delay(waitMs)
                if (carWebView !== view) return@launch
                applyCinemaMode(view)
                if (CastIntentHelper.isYouTubeUrl(CarCastController.state.value.webUrl)) {
                    applyPreferredQuality(view, CarCastController.state.value.preferredQuality)
                }
                probeAndTapUnmute(view)
            }
        }
    }

    private fun applyCinemaMode(wv: WebView) {
        val js = """
            (function() {
                var host = (location.hostname || '').toLowerCase();
                var isYouTube = host.indexOf('youtube.com') !== -1 || host.indexOf('youtu.be') !== -1;
                var styleId = 'autocast-cinema-style';
                var css = '';
                if (isYouTube) {
                    css = [
                        'html, body { overflow: hidden !important; background: #000 !important; margin: 0 !important; padding: 0 !important; }',
                        'ytm-mobile-topbar-renderer, .mobile-topbar-header, #masthead-container, ytd-masthead, ytm-pivot-bar-renderer, ytm-watch-below-the-player, ytm-item-section-renderer, ytm-slim-video-metadata-section-renderer, ytm-engagement-panel-section-list-renderer, ytm-promoted-sparkles-web-renderer, ytm-companion-slot, .open-in-app-button, .ytm-open-app-button, c3-toast, #below, #secondary, #related, #comments, .ytp-chrome-top, .ytp-gradient-top, .ytp-watermark, .iv-branding, .branding-img-container, .ytp-ce-element, .ytp-cards-teaser, .ytp-suggested-action, .player-controls-top, .ytm-autonav-bar, .ytp-paid-content-overlay, .ytp-title, .ytp-youtube-button, .ytm-media-item { display: none !important; visibility: hidden !important; }',
                        '#player-container-id, .player-container, #movie_player, .html5-video-player { position: fixed !important; inset: 0 !important; top: 0 !important; left: 0 !important; width: 100vw !important; height: 100vh !important; max-width: 100vw !important; max-height: 100vh !important; background: #000 !important; margin: 0 !important; padding: 0 !important; z-index: 2147483645 !important; }',
                        '#movie_player video, .html5-video-player video { width: 100vw !important; height: 100vh !important; left: 0 !important; top: 0 !important; object-fit: contain !important; background: #000 !important; }',
                        '.ytp-chrome-bottom, .ytp-gradient-bottom, .player-controls-bottom, .player-controls-middle, .player-controls-background { opacity: 0 !important; pointer-events: none !important; }',
                        '.ytp-ad-skip-button-container, .ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-player-overlay-skip-or-preview, .ytp-ad-player-overlay-layout { opacity: 1 !important; pointer-events: auto !important; z-index: 2147483647 !important; }',
                        '.ytp-caption-window-container { z-index: 2147483647 !important; opacity: 1 !important; visibility: visible !important; }',
                        'video::-webkit-media-controls, video::-webkit-media-controls-enclosure, video::-webkit-media-controls-overlay-play-button { display: none !important; opacity: 0 !important; }'
                    ].join('\n');
                } else {
                    css = [
                        'html, body { overflow: hidden !important; background: #000 !important; margin: 0 !important; padding: 0 !important; }',
                        'header, [role="banner"], [class*="AppBanner" i], [class*="OpenInApp" i], [class*="smartbanner" i] { display: none !important; visibility: hidden !important; }',
                        'html.autocast-has-video, body.autocast-has-video { overflow: hidden !important; background: #000 !important; margin: 0 !important; padding: 0 !important; width: 100vw !important; height: 100vh !important; }',
                        'body.autocast-has-video *:not(.autocast-video-ancestor):not(.autocast-primary-video):not(.autocast-primary-video *) { visibility: hidden !important; opacity: 0 !important; pointer-events: none !important; }',
                        '.autocast-video-ancestor { transform: none !important; filter: none !important; perspective: none !important; clip-path: none !important; contain: none !important; overflow: visible !important; z-index: auto !important; position: static !important; margin: 0 !important; padding: 0 !important; border: none !important; background: transparent !important; max-width: none !important; max-height: none !important; }',
                        '.autocast-primary-video { position: fixed !important; inset: 0 !important; top: 0 !important; left: 0 !important; width: 100vw !important; height: 100vh !important; max-width: 100vw !important; max-height: 100vh !important; margin: 0 !important; padding: 0 !important; border: none !important; background: #000 !important; object-fit: contain !important; z-index: 2147483646 !important; visibility: visible !important; opacity: 1 !important; pointer-events: auto !important; transform: none !important; }',
                        'video::-webkit-media-controls, video::-webkit-media-controls-enclosure, video::-webkit-media-controls-overlay-play-button { display: none !important; opacity: 0 !important; }'
                    ].join('\n');
                }
                var existing = document.getElementById(styleId);
                if (!existing) {
                    existing = document.createElement('style');
                    existing.id = styleId;
                    (document.head || document.documentElement).appendChild(existing);
                }
                if (existing.textContent !== css) {
                    existing.textContent = css;
                }

                if (!isYouTube) {
                    window.__autocastIsolateMedia = function() {
                        var root = document.documentElement;
                        var body = document.body;
                        if (!root || !body) return false;

                        var videos = document.querySelectorAll('video');
                        var best = null;
                        var bestScore = -1;
                        for (var i = 0; i < videos.length; i++) {
                            var v = videos[i];
                            var r = v.getBoundingClientRect();
                            var area = Math.max(0, r.width * r.height);
                            if (v.videoWidth > 0 && v.readyState >= 2) {
                                var score = 1000000 + area;
                                if (!v.paused) score += 10000000;
                                if (score > bestScore) {
                                    bestScore = score;
                                    best = v;
                                }
                            }
                        }

                        if (!best) {
                            var iframes = document.querySelectorAll('iframe');
                            var embedRe = /youtube|youtu\.be|vimeo|dailymotion|twitch|kick|streamable|player|embed|live|stream|channel|hls|video|watch/i;
                            var adIframeRe = /doubleclick|googlesyndication|googleadservices|adnxs|taboola|outbrain|recaptcha|hcaptcha|turnstile|chat|comment|disqus|facebook\.com\/plugins|twitter\.com\/widgets|banner|pop/i;
                            var bestArea = 0;
                            for (var j = 0; j < iframes.length; j++) {
                                var f = iframes[j];
                                var fSrc = (f.src || f.getAttribute('data-src') || '');
                                if (!/^https?:\/\//i.test(fSrc)) continue;
                                if (adIframeRe.test(fSrc)) continue;
                                var fr = f.getBoundingClientRect();
                                var fArea = Math.max(0, fr.width * fr.height);
                                if (fArea >= 20000 && embedRe.test(fSrc) && fArea > bestArea) {
                                    bestArea = fArea;
                                    best = f;
                                }
                            }
                        }

                        if (!best) {
                            root.classList.remove('autocast-has-video');
                            body.classList.remove('autocast-has-video');
                            return false;
                        }

                        var prevPrimary = document.querySelectorAll('.autocast-primary-video');
                        for (var p = 0; p < prevPrimary.length; p++) {
                            if (prevPrimary[p] !== best) prevPrimary[p].classList.remove('autocast-primary-video');
                        }
                        var prevAnc = document.querySelectorAll('.autocast-video-ancestor');
                        for (var a = 0; a < prevAnc.length; a++) {
                            prevAnc[a].classList.remove('autocast-video-ancestor');
                        }

                        best.classList.add('autocast-primary-video');
                        if (best.tagName && best.tagName.toLowerCase() === 'video') {
                            try {
                                best.playsInline = true;
                                best.controls = false;
                            } catch (e) {}
                        }
                        var node = best.parentElement;
                        while (node && node !== root) {
                            node.classList.add('autocast-video-ancestor');
                            node = node.parentElement;
                        }
                        root.classList.add('autocast-has-video');
                        body.classList.add('autocast-has-video');
                        return true;
                    };

                    window.__autocastIsolateMedia();

                    if (!window.__autocastObserverInstalled && typeof MutationObserver !== 'undefined') {
                        window.__autocastObserverInstalled = true;
                        var isolateTimer = null;
                        var observer = new MutationObserver(function() {
                            if (isolateTimer) return;
                            isolateTimer = setTimeout(function() {
                                isolateTimer = null;
                                if (typeof window.__autocastIsolateMedia === 'function') {
                                    window.__autocastIsolateMedia();
                                }
                            }, 250);
                        });
                        observer.observe(document.documentElement, { childList: true, subtree: true });
                    }
                }
                window.dispatchEvent(new Event('resize'));
            })();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    private fun applyPreferredQuality(wv: WebView, quality: CarCastController.VideoQuality) {
        val target = quality.ytQuality
        val isAuto = quality == CarCastController.VideoQuality.AUTO
        val js = if (isAuto) {
            """
            (function() {
                var player = document.getElementById('movie_player');
                if (!player) return;
                try {
                    if (typeof player.setPlaybackQualityRange === 'function') {
                        player.setPlaybackQualityRange('tiny', 'highres');
                    }
                    if (typeof player.setPlaybackQuality === 'function') {
                        player.setPlaybackQuality('default');
                    }
                } catch (e) {}
            })();
            """.trimIndent()
        } else {
            """
            (function() {
                var player = document.getElementById('movie_player');
                if (!player) return;
                try {
                    var order = ['hd1080', 'hd720', 'large', 'medium', 'small', 'tiny'];
                    var desired = '$target';
                    var levels = (typeof player.getAvailableQualityLevels === 'function')
                        ? (player.getAvailableQualityLevels() || [])
                        : [];
                    var chosen = desired;
                    if (levels.length > 0 && levels.indexOf(desired) === -1) {
                        var startIdx = order.indexOf(desired);
                        if (startIdx >= 0) {
                            for (var i = startIdx + 1; i < order.length; i++) {
                                if (levels.indexOf(order[i]) !== -1) {
                                    chosen = order[i];
                                    break;
                                }
                            }
                        }
                        if (levels.indexOf(chosen) === -1) {
                            chosen = levels[0];
                        }
                    }
                    if (typeof player.setPlaybackQualityRange === 'function') {
                        player.setPlaybackQualityRange(chosen, chosen);
                    }
                    if (typeof player.setPlaybackQuality === 'function') {
                        player.setPlaybackQuality(chosen);
                    }
                } catch (e) {}
            })();
            """.trimIndent()
        }
        wv.evaluateJavascript(js, null)
    }

    private fun probeAndTapUnmute(wv: WebView) {
        val js = """
            (function() {
                var v = document.querySelector('video.autocast-primary-video') || document.querySelector('video');
                var actionSel = '.ytp-unmute, button.ytp-unmute, .ytm-mute-button, button[aria-label*="Unmute" i], button[aria-label*="Sesi aç" i], button[aria-label*="Sesi ac" i], button[aria-label*="Audio is muted" i], button[aria-label*="Toggle audio" i], button[aria-label*="Play" i], button[aria-label*="Oynat" i], [data-testid="playButton"], .vjs-big-play-button, .vp-play-button, .plyr__control--overlaid';
                var btn = document.querySelector(actionSel);
                var muted = v ? !!v.muted : false;
                var paused = v ? !!v.paused : false;
                var tapX = -1, tapY = -1;
                if (btn) {
                    var r = btn.getBoundingClientRect();
                    if (r && r.width > 0 && r.height > 0) {
                        tapX = r.left + r.width / 2;
                        tapY = r.top + r.height / 2;
                    }
                }
                if ((tapX < 0 || tapY < 0) && v && paused) {
                    var vr = v.getBoundingClientRect();
                    if (vr && vr.width > 0 && vr.height > 0) {
                        tapX = vr.left + vr.width / 2;
                        tapY = vr.top + vr.height / 2;
                    }
                }
                return JSON.stringify({ muted: muted, paused: paused, tapX: tapX, tapY: tapY });
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            try {
                val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                val json = JSONObject(unquoted)
                val muted = json.optBoolean("muted", false)
                val paused = json.optBoolean("paused", false)
                val tapX = json.optDouble("tapX", -1.0).toFloat()
                val tapY = json.optDouble("tapY", -1.0).toFloat()
                if ((muted || paused) && tapX >= 0f && tapY >= 0f) {
                    dispatchTrustedTap(wv, tapX, tapY)
                    wv.evaluateJavascript(
                        "(function(){ var v=document.querySelector('video.autocast-primary-video')||document.querySelector('video'); if(v){ v.muted=false; v.volume=1.0; if(v.paused){ var p=v.play(); if(p&&p.catch)p.catch(function(){}); } } })();",
                        null
                    )
                }
                CarCastController.updateWebMuted(muted)
            } catch (_: Exception) {
            }
        }
    }

    fun handleSurfaceDoubleTapIfHudOpen(pixelX: Float, pixelY: Float) {
        if (!::binding.isInitialized) return
        val state = CarCastController.state.value
        if (state.mode == CarCastController.CastMode.VIDEO && binding.carTouchHud.visibility == View.VISIBLE) {
            handleVideoHudClick(pixelX, pixelY, state)
        }
    }

    fun handleSurfaceClick(pixelX: Float, pixelY: Float) {
        if (!::binding.isInitialized) return
        val state = CarCastController.state.value
        if (state.mode == CarCastController.CastMode.IDLE) {
            val slopPx = 12f * context.resources.displayMetrics.density
            if (isViewHit(binding.standbyLiveTvBtn, pixelX, pixelY, slopPx)) {
                flashHudButton(binding.standbyLiveTvBtn)
                onOpenLiveTv?.invoke()
            }
            return
        }
        if (state.mode == CarCastController.CastMode.VIDEO) {
            handleVideoHudClick(pixelX, pixelY, state)
            return
        }
        val target: View = when {
            binding.fullscreenContainer.visibility == View.VISIBLE -> binding.fullscreenContainer
            state.mode == CarCastController.CastMode.WEB && carWebView != null ->
                carWebView ?: return
            else -> return
        }
        if (target.width <= 0 || target.height <= 0) return
        val x = pixelX.coerceIn(1f, (target.width - 1).toFloat())
        val y = pixelY.coerceIn(1f, (target.height - 1).toFloat())
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        target.dispatchTouchEvent(downEvent)
        downEvent.recycle()
        target.postDelayed({
            val upTime = SystemClock.uptimeMillis()
            val upEvent = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0)
            target.dispatchTouchEvent(upEvent)
            upEvent.recycle()
        }, 40L)
    }

    private fun handleVideoHudClick(
        pixelX: Float,
        pixelY: Float,
        state: CarCastController.CastState
    ) {
        if (binding.carTouchHud.visibility != View.VISIBLE) {
            showCarTouchHud(state)
            return
        }
        val slopPx = (6f * context.resources.displayMetrics.density)
        val tightSlopPx = 0f
        when {
            isViewHit(binding.carHudPlayPause, pixelX, pixelY, slopPx) -> {
                flashHudButton(binding.carHudPlayPause)
                CarCastController.togglePlayPause()
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudBack, pixelX, pixelY, slopPx) -> {
                flashHudButton(binding.carHudBack)
                if (state.isLiveStream) {
                    CarCastController.switchLiveChannel(-1)
                } else {
                    CarCastController.seekVideoBy(-10_000L)
                }
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudFwd, pixelX, pixelY, slopPx) -> {
                flashHudButton(binding.carHudFwd)
                if (state.isLiveStream) {
                    CarCastController.switchLiveChannel(1)
                } else {
                    CarCastController.seekVideoBy(10_000L)
                }
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudZoom, pixelX, pixelY, tightSlopPx) -> {
                flashHudButton(binding.carHudZoom)
                val modes = AppSettings.VideoZoomMode.entries
                val next = modes[(modes.indexOf(state.videoZoomMode) + 1) % modes.size]
                AppSettings.setVideoZoomMode(next)
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudBrightMinus, pixelX, pixelY, tightSlopPx) -> {
                flashHudButton(binding.carHudBrightMinus)
                AppSettings.setCarBrightnessPercent(state.carBrightnessPercent - 10)
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudBrightPlus, pixelX, pixelY, tightSlopPx) -> {
                flashHudButton(binding.carHudBrightPlus)
                AppSettings.setCarBrightnessPercent(state.carBrightnessPercent + 10)
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudBrightReset, pixelX, pixelY, tightSlopPx) -> {
                flashHudButton(binding.carHudBrightReset)
                AppSettings.setCarBrightnessPercent(AppSettings.DEFAULT_CAR_BRIGHTNESS_PERCENT)
                scheduleCarTouchHudAutoHide()
            }
            isViewHit(binding.carHudStop, pixelX, pixelY, tightSlopPx) -> {
                flashHudButton(binding.carHudStop)
                CarCastController.stopCasting()
            }
            else -> hideCarTouchHud()
        }
    }

    private fun flashHudButton(view: View) {
        view.animate().cancel()
        view.alpha = 0.55f
        view.animate().alpha(1f).setDuration(140L).start()
    }

    private fun isViewHit(view: View, x: Float, y: Float, slopPx: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        val loc = IntArray(2)
        view.getLocationInWindow(loc)
        val left = loc[0] - slopPx
        val top = loc[1] - slopPx
        val right = loc[0] + view.width + slopPx
        val bottom = loc[1] + view.height + slopPx
        return x in left..right && y in top..bottom
    }

    private fun showCarTouchHud(state: CarCastController.CastState) {
        updateCarTouchHud(state)
        binding.carTouchHud.visibility = View.VISIBLE
        scheduleCarTouchHudAutoHide()
    }

    private fun hideCarTouchHud() {
        hudAutoHideJob?.cancel()
        hudAutoHideJob = null
        if (::binding.isInitialized) {
            binding.carTouchHud.visibility = View.GONE
        }
    }

    private fun scheduleCarTouchHudAutoHide() {
        hudAutoHideJob?.cancel()
        hudAutoHideJob = scope.launch {
            delay(5_000L)
            if (::binding.isInitialized) {
                binding.carTouchHud.visibility = View.GONE
            }
        }
    }

    private fun updateCarTouchHud(state: CarCastController.CastState) {
        if (!::binding.isInitialized) return
        if (state.mode != CarCastController.CastMode.VIDEO) {
            hideCarTouchHud()
            return
        }
        binding.carHudPlayPause.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        binding.carHudBack.text = if (state.isLiveStream) "‹" else "−10s"
        binding.carHudFwd.text = if (state.isLiveStream) "›" else "+10s"
        val zoomLabel = when (state.videoZoomMode) {
            AppSettings.VideoZoomMode.FIT -> context.getString(R.string.zoom_fit)
            AppSettings.VideoZoomMode.BALANCED -> context.getString(R.string.zoom_balanced)
            AppSettings.VideoZoomMode.ZOOM -> context.getString(R.string.zoom_fill)
            AppSettings.VideoZoomMode.STRETCH -> context.getString(R.string.zoom_stretch)
        }
        binding.carHudZoom.text = context.getString(R.string.btn_zoom_prefix, zoomLabel)
        binding.carHudBrightValue.text = "${state.carBrightnessPercent}%"
    }

    private fun dispatchTrustedTap(wv: WebView, cssX: Float, cssY: Float) {
        if (wv.width <= 0 || wv.height <= 0) return
        val density = wv.resources.displayMetrics.density
        val x = (cssX * density).coerceIn(1f, (wv.width - 1).toFloat())
        val y = (cssY * density).coerceIn(1f, (wv.height - 1).toFloat())
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        wv.dispatchTouchEvent(downEvent)
        downEvent.recycle()
        wv.postDelayed({
            val upTime = SystemClock.uptimeMillis()
            val upEvent = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0)
            wv.dispatchTouchEvent(upEvent)
            upEvent.recycle()
        }, 40L)
    }

    private fun handleWebCommand(command: CarCastController.WebCommand) {
        val wv = carWebView ?: return
        when (command) {
            CarCastController.WebCommand.TogglePlayPause -> {
                wv.evaluateJavascript(
                    """
                    (function() {
                        var v = document.querySelector('video.autocast-primary-video') || document.querySelector('video');
                        if (!v) return;
                        if (v.paused) {
                            var p = v.play();
                            if (p && typeof p.catch === 'function') { p.catch(function(){}); }
                        } else {
                            v.pause();
                        }
                    })();
                    """.trimIndent(),
                    null
                )
            }
            CarCastController.WebCommand.ToggleMute -> {
                wv.evaluateJavascript(
                    """
                    (function() {
                        var v = document.querySelector('video.autocast-primary-video') || document.querySelector('video');
                        var unmuteSel = '.ytp-unmute, button.ytp-unmute, .ytm-mute-button, button[aria-label*="Unmute" i], button[aria-label*="Sesi aç" i], button[aria-label*="Sesi ac" i], button[aria-label*="Audio is muted" i], button[aria-label*="Toggle audio" i]';
                        var btn = document.querySelector(unmuteSel);
                        var tapX = -1, tapY = -1;
                        if (btn) {
                            var r = btn.getBoundingClientRect();
                            if (r && r.width > 0 && r.height > 0) {
                                tapX = r.left + r.width / 2;
                                tapY = r.top + r.height / 2;
                            }
                        }
                        if (!v) return JSON.stringify({ muted: false, triedUnmute: false, tapX: tapX, tapY: tapY });
                        var wasMuted = !!v.muted;
                        if (wasMuted) {
                            if (btn && btn.offsetParent !== null) {
                                try { btn.click(); } catch(e) {}
                            }
                            try { v.muted = false; v.volume = 1.0; } catch(e) {}
                            if (v.paused) {
                                var p = v.play();
                                if (p && typeof p.catch === 'function') { p.catch(function(){}); }
                            }
                        } else {
                            v.muted = true;
                        }
                        return JSON.stringify({ muted: !!v.muted, triedUnmute: wasMuted, tapX: tapX, tapY: tapY });
                    })();
                    """.trimIndent()
                ) { raw ->
                    if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                    try {
                        val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                        val json = JSONObject(unquoted)
                        val muted = json.optBoolean("muted", false)
                        val triedUnmute = json.optBoolean("triedUnmute", false)
                        val tapX = json.optDouble("tapX", -1.0).toFloat()
                        val tapY = json.optDouble("tapY", -1.0).toFloat()
                        if (triedUnmute && muted && tapX >= 0f && tapY >= 0f) {
                            dispatchTrustedTap(wv, tapX, tapY)
                        }
                        CarCastController.updateWebMuted(muted)
                    } catch (_: Exception) {
                    }
                }
            }
            CarCastController.WebCommand.SeekBack -> {
                wv.evaluateJavascript(
                    "(function(){ var v=document.querySelector('video.autocast-primary-video')||document.querySelector('video'); if(v){ v.currentTime=Math.max(0,(v.currentTime||0)-10); } })();",
                    null
                )
            }
            CarCastController.WebCommand.SeekForward -> {
                wv.evaluateJavascript(
                    "(function(){ var v=document.querySelector('video.autocast-primary-video')||document.querySelector('video'); if(v){ v.currentTime=(v.currentTime||0)+10; } })();",
                    null
                )
            }
            is CarCastController.WebCommand.SeekTo -> {
                val targetSec = command.positionMs / 1000.0
                wv.evaluateJavascript(
                    "(function(){ var v=document.querySelector('video.autocast-primary-video')||document.querySelector('video'); if(v && isFinite(v.duration) && v.duration > 0){ v.currentTime = Math.max(0, Math.min(v.duration, $targetSec)); } })();",
                    null
                )
            }
            CarCastController.WebCommand.ApplyQuality -> {
                applyPreferredQuality(wv, CarCastController.state.value.preferredQuality)
            }
            CarCastController.WebCommand.SkipAd -> {
                wv.evaluateJavascript(
                    """
                    (function() {
                        var sel = '.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, button[class*="skip-ad" i], button[class*="ad-skip" i], button[aria-label*="Atla" i], button[aria-label*="Skip" i]';
                        var buttons = document.querySelectorAll(sel);
                        for (var i = 0; i < buttons.length; i++) {
                            var btn = buttons[i];
                            var r = btn.getBoundingClientRect();
                            if (r && r.width > 0 && r.height > 0) {
                                try { btn.click(); } catch (e) {}
                                return JSON.stringify({
                                    tapX: r.left + r.width / 2,
                                    tapY: r.top + r.height / 2
                                });
                            }
                        }
                        return JSON.stringify({ tapX: -1, tapY: -1 });
                    })();
                    """.trimIndent()
                ) { raw ->
                    if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                    try {
                        val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                        val json = JSONObject(unquoted)
                        val tapX = json.optDouble("tapX", -1.0).toFloat()
                        val tapY = json.optDouble("tapY", -1.0).toFloat()
                        if (tapX >= 0f && tapY >= 0f) {
                            dispatchTrustedTap(wv, tapX, tapY)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            CarCastController.WebCommand.GoBack -> {
                if (customView != null) {
                    exitCustomFullscreen()
                } else if (wv.canGoBack()) {
                    wv.goBack()
                }
            }
            CarCastController.WebCommand.Reload -> {
                hideWebError()
                showLoadingOverlay(
                    title = CarCastController.state.value.mediaTitle.ifBlank {
                        context.getString(R.string.car_loading_title)
                    },
                    subtitle = context.getString(R.string.car_loading_reloading),
                    timeoutMs = 8_500L
                )
                wv.reload()
            }
        }
    }

    private fun startProgressPoller() {
        if (progressPollerJob?.isActive == true) return
        progressPollerJob = scope.launch {
            while (isActive) {
                delay(if (isLoadingVisible) 350L else 1000L)
                val wv = carWebView ?: continue
                wv.evaluateJavascript(
                    """
                    (function() {
                        if (document.body && !document.body.classList.contains('autocast-has-video') &&
                            typeof window.__autocastIsolateMedia === 'function') {
                            window.__autocastIsolateMedia();
                        }
                        var v = document.querySelector('video.autocast-primary-video') || document.querySelector('video');
                        var canSkipAd = false;
                        try {
                            var skipSel = '.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, button[class*="skip-ad" i], button[class*="ad-skip" i], button[aria-label*="Atla" i], button[aria-label*="Skip" i]';
                            var skipBtns = document.querySelectorAll(skipSel);
                            for (var s = 0; s < skipBtns.length; s++) {
                                var r = skipBtns[s].getBoundingClientRect();
                                if (r && r.width > 0 && r.height > 0) {
                                    canSkipAd = true;
                                    break;
                                }
                            }
                        } catch (e) {}
                        return JSON.stringify({
                            url: location.href || '',
                            title: (function() {
                                var el = document.querySelector('h1.slim-video-information-title, .slim-video-metadata-header h2, ytm-slim-video-metadata-section-renderer h2, h1.ytd-watch-metadata, meta[property="og:title"]');
                                return (el && (el.content || el.innerText)) || document.title || '';
                            })(),
                            time: v && isFinite(v.currentTime) ? v.currentTime : 0,
                            duration: v && isFinite(v.duration) && v.duration > 0 ? v.duration : 0,
                            playing: v ? !v.paused : false,
                            muted: v ? !!v.muted : false,
                            ended: v ? !!v.ended : false,
                            canSkipAd: canSkipAd,
                            videoReady: !!(v && v.readyState >= 2 && v.videoWidth > 0 && (!v.paused || v.currentTime > 0))
                        });
                    })();
                    """.trimIndent()
                ) { raw ->
                    parseWebProgress(raw)
                }
            }
        }
    }

    private fun parseWebProgress(rawResult: String?) {
        if (rawResult.isNullOrBlank() || rawResult == "null") return
        try {
            val unquoted = JSONObject("{\"v\":$rawResult}").getString("v")
            val json = JSONObject(unquoted)
            val url = json.optString("url", "")
            val title = json.optString("title", "")
            val time = json.optDouble("time", 0.0)
            val duration = json.optDouble("duration", 0.0)
            val playing = json.optBoolean("playing", false)
            val muted = json.optBoolean("muted", false)
            val ended = json.optBoolean("ended", false)
            val canSkipAd = json.optBoolean("canSkipAd", false)
            val videoReady = json.optBoolean("videoReady", false)
            CarCastController.updateWebProgress(url, title, time, duration, playing, muted, canSkipAd)
            if (videoReady) {
                hideWebError()
            }
            if (isLoadingVisible && (videoReady || canSkipAd)) {
                hideLoadingOverlay(animate = true)
            }
            if (ended && duration > 5.0 && endedReportedRequestId != lastLoadedRequestId) {
                endedReportedRequestId = lastLoadedRequestId
                CarCastController.onWebVideoEnded()
            }
        } catch (_: Exception) {
            // Ignore transient JS parse issues during page navigation.
        }
    }

    private fun stopProgressPoller() {
        unmuteJob?.cancel()
        unmuteJob = null
        progressPollerJob?.cancel()
        progressPollerJob = null
    }

    private fun destroyCarWebView() {
        activeWebRequestId = -1L
        activeWebPageUrl = ""
        sniffedForRequestId = -1L
        exitCustomFullscreen()
        carWebView?.let { wv ->
            wv.stopLoading()
            wv.loadUrl("about:blank")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        }
        carWebView = null
        binding.webViewContainer.removeAllViews()
    }

    fun onSurfaceReattached() {
        if (!::binding.isInitialized) return
        binding.root.postInvalidate()
        carWebView?.postInvalidate()
        binding.carPlayerView.postInvalidate()
    }

    fun cleanup() {
        stopProgressPoller()
        detachPlayerListener()
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = null
        hideCarTouchHud()
        hideLoadingOverlay(animate = false)
        if (::binding.isInitialized) {
            binding.carPlayerView.player = null
            destroyCarWebView()
        }
        scope.cancel()
        if (isShowing) {
            dismiss()
        }
    }

    companion object {
        private const val MAX_SNIFFER_PROBES_PER_PAGE = 8
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
