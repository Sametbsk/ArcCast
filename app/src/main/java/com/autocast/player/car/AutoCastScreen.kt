package com.autocast.player.car

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.autocast.player.R
import com.autocast.player.core.CarCastController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class AutoCastScreen(carContext: CarContext) : Screen(carContext) {

    private data class TemplateKey(
        val mode: CarCastController.CastMode,
        val isPlaying: Boolean,
        val canSkipAd: Boolean,
        val isLiveStream: Boolean
    )

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: CarPresentation? = null
    private var screenScope: CoroutineScope? = null
    private var lastSurfaceWidth: Int = 0
    private var lastSurfaceHeight: Int = 0
    private var lastSurfaceDpi: Int = 0
    private var delayedTeardownJob: Job? = null

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
            delayedTeardownJob?.cancel()
            delayedTeardownJob = null

            val surface = surfaceContainer.surface ?: return
            val width = surfaceContainer.width
            val height = surfaceContainer.height
            val dpi = surfaceContainer.dpi
            if (width <= 0 || height <= 0) return

            // Fast reuse path: keep CarPresentation and WebView alive across brief surface hiccups.
            val existingVd = virtualDisplay
            val existingPresentation = presentation
            if (existingVd != null && existingPresentation != null) {
                try {
                    if (width != lastSurfaceWidth || height != lastSurfaceHeight || dpi != lastSurfaceDpi) {
                        existingVd.resize(width, height, dpi)
                    }
                    existingVd.surface = surface
                    lastSurfaceWidth = width
                    lastSurfaceHeight = height
                    lastSurfaceDpi = dpi
                    existingPresentation.onSurfaceReattached()
                    CarCastController.onCarSurfaceConnected(width, height, dpi)
                    return
                } catch (_: Exception) {
                    // Fall through to fresh creation if reuse fails.
                }
            }

            teardownPresentation(stopPlayback = false)

            val dm = carContext.getSystemService(DisplayManager::class.java) ?: return
            val vd = dm.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                dpi,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            ) ?: return
            virtualDisplay = vd
            lastSurfaceWidth = width
            lastSurfaceHeight = height
            lastSurfaceDpi = dpi

            presentation = CarPresentation(carContext, vd.display).also {
                it.show()
            }
            CarCastController.onCarSurfaceConnected(width, height, dpi)
        }

        override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
            try {
                virtualDisplay?.surface = null
            } catch (_: Exception) {
            }
            CarCastController.onCarSurfaceDisconnected()

            delayedTeardownJob?.cancel()
            delayedTeardownJob = screenScope?.launch {
                delay(SURFACE_REUSE_GRACE_MS)
                teardownPresentation(stopPlayback = true)
            }
        }

        override fun onClick(x: Float, y: Float) {
            presentation?.handleSurfaceClick(x, y)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
                screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
                    scope.launch {
                        CarCastController.state
                            .map { TemplateKey(it.mode, it.isPlaying, it.canSkipAd, it.isLiveStream) }
                            .distinctUntilChanged()
                            .collect { invalidate() }
                    }
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                delayedTeardownJob?.cancel()
                delayedTeardownJob = null
                screenScope?.cancel()
                screenScope = null
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                teardownPresentation(stopPlayback = true)
                CarCastController.onCarSurfaceDisconnected()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val state = CarCastController.state.value
        val stripBuilder = ActionStrip.Builder()

        if (state.mode == CarCastController.CastMode.VIDEO && state.isLiveStream) {
            stripBuilder.addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.btn_prev_channel))
                    .setOnClickListener { CarCastController.switchLiveChannel(-1) }
                    .build()
            )
            stripBuilder.addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.btn_next_channel))
                    .setOnClickListener { CarCastController.switchLiveChannel(1) }
                    .build()
            )
        } else {
            if (state.mode == CarCastController.CastMode.WEB && state.canSkipAd) {
                stripBuilder.addAction(
                    Action.Builder()
                        .setTitle(carContext.getString(R.string.btn_skip_ad))
                        .setOnClickListener { CarCastController.skipAd() }
                        .build()
                )
            }

            if (state.mode != CarCastController.CastMode.IDLE) {
                val toggleTitle = if (state.isPlaying) {
                    carContext.getString(R.string.btn_pause)
                } else {
                    carContext.getString(R.string.btn_play)
                }
                stripBuilder.addAction(
                    Action.Builder()
                        .setTitle(toggleTitle)
                        .setOnClickListener { CarCastController.togglePlayPause() }
                        .build()
                )
            }
        }

        // Always provide at least one Action in ActionStrip; Android Auto natively auto-hides it after ~10s idle.
        stripBuilder.addAction(
            Action.Builder()
                .setTitle(carContext.getString(R.string.btn_stop))
                .setOnClickListener { CarCastController.stopCasting() }
                .build()
        )

        return NavigationTemplate.Builder()
            .setActionStrip(stripBuilder.build())
            .build()
    }

    private fun teardownPresentation(stopPlayback: Boolean = false) {
        delayedTeardownJob?.cancel()
        delayedTeardownJob = null

        try {
            presentation?.cleanup()
        } catch (_: Exception) {
        }
        presentation = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        lastSurfaceWidth = 0
        lastSurfaceHeight = 0
        lastSurfaceDpi = 0

        if (stopPlayback && CarCastController.state.value.mode != CarCastController.CastMode.IDLE) {
            CarCastController.stopCasting()
        }
    }

    companion object {
        private const val VIRTUAL_DISPLAY_NAME = "AutoCastCarDisplay"
        private const val SURFACE_REUSE_GRACE_MS = 25_000L
    }
}
