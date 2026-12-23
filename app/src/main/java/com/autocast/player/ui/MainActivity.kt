package com.autocast.player.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import com.autocast.player.BuildConfig
import com.autocast.player.R
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.core.CastIntentHelper
import com.autocast.player.core.UnknownAutoHelper
import com.autocast.player.core.UpdateChecker
import com.autocast.player.databinding.ActivityMainBinding
import com.autocast.player.databinding.DialogActionMenuBinding
import com.autocast.player.databinding.DialogAddChannelBinding
import com.autocast.player.databinding.DialogImportM3uUrlBinding
import com.autocast.player.databinding.DialogImportXtreamBinding
import com.autocast.player.databinding.DialogObsidianConfirmBinding
import com.autocast.player.databinding.DialogQualityPickerBinding
import com.autocast.player.databinding.DialogUpdateAvailableBinding
import com.autocast.player.databinding.DialogUpdateDownloadBinding
import com.autocast.player.databinding.ItemActionOptionBinding
import com.autocast.player.databinding.ItemQualityOptionBinding
import com.autocast.player.databinding.ItemQueueEntryBinding
import com.autocast.player.service.ClipboardCastTileService
import com.autocast.player.tv.TvChannel
import com.autocast.player.tv.TvChannelRepository
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var channelAdapter: TvChannelAdapter

    private var isUserSeeking = false
    private var isBrightnessBarExpanded = false
    private var isActivityStarted = false
    private var isPhoneFullscreen = false
    private var fsControlsHideJob: kotlinx.coroutines.Job? = null
    private var previewFsFadeJob: kotlinx.coroutines.Job? = null
    private var selectedCategory: String = CATEGORY_ALL
    private var searchQuery: String = ""
    private var lastCategoryKeys: List<String> = emptyList()
    private var lastRenderedQueue: List<CarCastController.QueueItem>? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Optional */ }

    private val videoPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                    // Some providers do not support persistable grants.
                }
                val title = CastIntentHelper.queryDisplayName(this, uri) ?: getString(R.string.title_local_video)
                selectBottomTab(BottomTab.CAST)
                CarCastController.playVideo(uri, title)
            }
        }

    private val m3uPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                importM3uFromUri(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        requestNotificationPermissionIfNeeded()
        setupBottomNav()
        setupControls()
        setupLiveTv()
        setupSettings()
        observeState()
        observeErrors()
        observeTvChannels()
        startPositionUpdater()
        scheduleAutoUpdateCheck()
        showOnboardingIfFirstLaunch()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isPhoneFullscreen) {
                    exitPhoneFullscreen()
                } else if (binding.spotlightOverlay.visibility == View.VISIBLE) {
                    binding.spotlightOverlay.dismiss(notifyComplete = true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        if (::binding.isInitialized) {
            updatePhonePreview(CarCastController.state.value)
        }
    }

    override fun onStop() {
        isActivityStarted = false
        if (::binding.isInitialized) {
            binding.phonePreviewPlayerView.player = null
            binding.phoneFullscreenPlayerView.player = null
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateBatteryStatusBadge()
        updateAndroidAutoInstallStatus()
    }

    private fun applySystemBarInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContent) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.mainContent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private enum class BottomTab { CAST, LIVE_TV, SETTINGS }

    private fun setupBottomNav() {
        binding.navTabCast.setOnClickListener { selectBottomTab(BottomTab.CAST) }
        binding.navTabLiveTv.setOnClickListener { selectBottomTab(BottomTab.LIVE_TV) }
        binding.navTabSettings.setOnClickListener { selectBottomTab(BottomTab.SETTINGS) }
        selectBottomTab(BottomTab.CAST)
    }

    private fun selectBottomTab(tab: BottomTab) {
        binding.castPage.visibility = if (tab == BottomTab.CAST) View.VISIBLE else View.GONE
        binding.liveTvPage.visibility = if (tab == BottomTab.LIVE_TV) View.VISIBLE else View.GONE
        binding.settingsPage.visibility = if (tab == BottomTab.SETTINGS) View.VISIBLE else View.GONE

        val activeBg = ContextCompat.getColor(this, R.color.accent_bg)
        val activeFg = ContextCompat.getColor(this, R.color.accent_fg)
        val inactiveFg = ContextCompat.getColor(this, R.color.text_secondary)

        fun applyTabStyle(button: MaterialButton, selected: Boolean) {
            val bg = if (selected) activeBg else Color.TRANSPARENT
            val fg = if (selected) activeFg else inactiveFg
            button.backgroundTintList = ColorStateList.valueOf(bg)
            button.setTextColor(fg)
            button.iconTint = ColorStateList.valueOf(fg)
        }

        applyTabStyle(binding.navTabCast, tab == BottomTab.CAST)
        applyTabStyle(binding.navTabLiveTv, tab == BottomTab.LIVE_TV)
        applyTabStyle(binding.navTabSettings, tab == BottomTab.SETTINGS)
    }

    private fun setupSettings() {
        val current = AppSettings.settings.value
        binding.switchSilentShare.isChecked = current.silentShareEnabled
        binding.switchQuickTile.isChecked = current.quickTileEnabled
        binding.switchNotifPaste.isChecked = current.notificationPasteActionEnabled
        binding.switchWebSniffer.isChecked = current.webVideoSnifferEnabled

        fun updateAddTileVisibility(enabled: Boolean) {
            binding.btnAddQuickTile.visibility =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && enabled) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }
        updateAddTileVisibility(current.quickTileEnabled)

        binding.switchSilentShare.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setSilentShareEnabled(isChecked)
        }
        binding.switchQuickTile.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setQuickTileEnabled(isChecked)
            updateAddTileVisibility(isChecked)
        }
        binding.switchNotifPaste.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setNotificationPasteActionEnabled(isChecked)
        }
        binding.switchWebSniffer.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setWebVideoSnifferEnabled(isChecked)
        }

        binding.btnAddQuickTile.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val statusBarManager = getSystemService(StatusBarManager::class.java) ?: return@setOnClickListener
                val component = ComponentName(this, ClipboardCastTileService::class.java)
                val icon = Icon.createWithResource(this, R.drawable.ic_tile_cast)
                statusBarManager.requestAddTileService(
                    component,
                    getString(R.string.tile_clipboard_label),
                    icon,
                    mainExecutor
                ) { result ->
                    val message = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                            getString(R.string.toast_tile_added)
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                            getString(R.string.toast_tile_already_added)
                        else -> getString(R.string.toast_tile_not_added)
                    }
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnBatterySettings.setOnClickListener {
            openBatterySettings()
        }
        updateBatteryStatusBadge()

        fun renderAudioDelay(delayMs: Int) {
            binding.tvAudioDelayValue.text = when {
                delayMs > 0 -> "+$delayMs ms"
                else -> "$delayMs ms"
            }
            val targetProgress = (delayMs - AppSettings.MIN_AUDIO_DELAY_MS) / AppSettings.AUDIO_DELAY_STEP_MS
            if (binding.seekAudioDelay.progress != targetProgress) {
                binding.seekAudioDelay.progress = targetProgress
            }
        }
        renderAudioDelay(current.audioDelayMs)

        binding.seekAudioDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val delayMs = AppSettings.MIN_AUDIO_DELAY_MS + progress * AppSettings.AUDIO_DELAY_STEP_MS
                    AppSettings.setAudioDelayMs(delayMs)
                    binding.tvAudioDelayValue.text = if (delayMs > 0) "+$delayMs ms" else "$delayMs ms"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.btnAudioDelayMinus.setOnClickListener {
            val next = (AppSettings.settings.value.audioDelayMs - AppSettings.AUDIO_DELAY_STEP_MS)
                .coerceIn(AppSettings.MIN_AUDIO_DELAY_MS, AppSettings.MAX_AUDIO_DELAY_MS)
            AppSettings.setAudioDelayMs(next)
            renderAudioDelay(next)
        }
        binding.btnAudioDelayPlus.setOnClickListener {
            val next = (AppSettings.settings.value.audioDelayMs + AppSettings.AUDIO_DELAY_STEP_MS)
                .coerceIn(AppSettings.MIN_AUDIO_DELAY_MS, AppSettings.MAX_AUDIO_DELAY_MS)
            AppSettings.setAudioDelayMs(next)
            renderAudioDelay(next)
        }
        binding.btnAudioDelayReset.setOnClickListener {
            AppSettings.setAudioDelayMs(0)
            renderAudioDelay(0)
        }

        fun renderAudioBoost(percent: Int) {
            val step = ((percent - AppSettings.MIN_AUDIO_BOOST_PERCENT) / AppSettings.AUDIO_BOOST_STEP_PERCENT)
                .coerceIn(0, binding.seekAudioBoost.max)
            binding.seekAudioBoost.progress = step
            binding.tvAudioBoostValue.text = "$percent%"
            val boosted = percent > AppSettings.MIN_AUDIO_BOOST_PERCENT
            val tintColor = ContextCompat.getColor(
                this,
                if (boosted) R.color.text_primary else R.color.text_secondary
            )
            binding.ivAudioBoostIcon.imageTintList = ColorStateList.valueOf(tintColor)
        }
        renderAudioBoost(current.audioBoostPercent)
        binding.seekAudioBoost.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val percent = AppSettings.MIN_AUDIO_BOOST_PERCENT + progress * AppSettings.AUDIO_BOOST_STEP_PERCENT
                    AppSettings.setAudioBoostPercent(percent)
                    binding.tvAudioBoostValue.text = "$percent%"
                    val tintColor = ContextCompat.getColor(
                        this@MainActivity,
                        if (percent > AppSettings.MIN_AUDIO_BOOST_PERCENT) R.color.text_primary else R.color.text_secondary
                    )
                    binding.ivAudioBoostIcon.imageTintList = ColorStateList.valueOf(tintColor)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvAudioBoostValue.setOnClickListener {
            AppSettings.setAudioBoostPercent(AppSettings.DEFAULT_AUDIO_BOOST_PERCENT)
            renderAudioBoost(AppSettings.DEFAULT_AUDIO_BOOST_PERCENT)
        }

        fun renderCarBrightness(percent: Int) {
            val step = ((percent - AppSettings.MIN_CAR_BRIGHTNESS_PERCENT) / AppSettings.CAR_BRIGHTNESS_STEP_PERCENT)
                .coerceIn(0, binding.seekCarBrightness.max)
            binding.seekCarBrightness.progress = step
            binding.tvCarBrightnessValue.text = "$percent%"
            val dimmed = percent < AppSettings.MAX_CAR_BRIGHTNESS_PERCENT
            val highlighted = dimmed || isBrightnessBarExpanded
            binding.ivCarBrightnessIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (dimmed) R.color.text_primary else R.color.text_secondary)
            )
            binding.btnToggleBrightnessBar.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (highlighted) R.color.accent_bg else R.color.bg_pill)
            )
            binding.btnToggleBrightnessBar.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, if (highlighted) R.color.accent_fg else R.color.text_secondary)
            )
        }
        fun toggleBrightnessBar() {
            isBrightnessBarExpanded = !isBrightnessBarExpanded
            binding.carBrightnessContainer.visibility = if (isBrightnessBarExpanded) View.VISIBLE else View.GONE
            renderCarBrightness(AppSettings.settings.value.carBrightnessPercent)
        }
        renderCarBrightness(current.carBrightnessPercent)
        binding.btnToggleBrightnessBar.setOnClickListener { toggleBrightnessBar() }
        binding.seekCarBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val percent = AppSettings.MIN_CAR_BRIGHTNESS_PERCENT + progress * AppSettings.CAR_BRIGHTNESS_STEP_PERCENT
                    AppSettings.setCarBrightnessPercent(percent)
                    renderCarBrightness(percent)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvCarBrightnessValue.setOnClickListener {
            AppSettings.setCarBrightnessPercent(AppSettings.DEFAULT_CAR_BRIGHTNESS_PERCENT)
            renderCarBrightness(AppSettings.DEFAULT_CAR_BRIGHTNESS_PERCENT)
        }

        binding.phonePreviewContainer.post {
            val w = binding.phonePreviewContainer.width
            if (w > 0) {
                val targetH = (w * 9) / 16
                if (binding.phonePreviewContainer.layoutParams.height != targetH) {
                    binding.phonePreviewContainer.layoutParams = binding.phonePreviewContainer.layoutParams.apply {
                        height = targetH
                    }
                }
            }
        }
        binding.phonePreviewContainer.setOnClickListener {
            schedulePreviewFullscreenFade()
        }
        binding.btnPhoneFullscreen.setOnClickListener { enterPhoneFullscreen() }
        binding.btnExitPhoneFullscreen.setOnClickListener { exitPhoneFullscreen() }
        binding.phoneFullscreenOverlay.setOnClickListener { toggleFullscreenControls() }
        binding.btnFsBack10.setOnClickListener {
            CarCastController.seekVideoBy(-10_000L)
            scheduleHideFullscreenControls()
        }
        binding.btnFsFwd10.setOnClickListener {
            CarCastController.seekVideoBy(10_000L)
            scheduleHideFullscreenControls()
        }
        binding.btnFsPlayPause.setOnClickListener {
            CarCastController.togglePlayPause()
            scheduleHideFullscreenControls()
        }

        binding.switchAutoUpdate.isChecked = current.autoUpdateCheckEnabled
        binding.switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setAutoUpdateCheckEnabled(isChecked)
        }
        binding.btnCheckUpdates.setOnClickListener {
            checkForUpdates(manual = true)
        }

        binding.btnUnknownAutoAction.setOnClickListener {
            if (UnknownAutoHelper.isUnknownAutoInstalled(this)) {
                UnknownAutoHelper.openUnknownAuto(this)
            } else {
                UnknownAutoHelper.openReleasesPage(this)
            }
        }
        binding.btnUnknownAutoGuide.setOnClickListener {
            showUnknownAutoGuideDialog()
        }
        updateAndroidAutoInstallStatus()

        binding.btnShowTour.setOnClickListener {
            startSpotlightTour()
        }

        setupDevLanguageSwitcher()

        val versionName = currentVersionName()
        binding.tvAppVersion.text = "ArcCast · v$versionName"
    }

    private fun setupDevLanguageSwitcher() {
        if (!BuildConfig.DEBUG) {
            binding.devLanguageCard.visibility = View.GONE
            return
        }
        binding.devLanguageCard.visibility = View.VISIBLE

        val tag = AppCompatDelegate.getApplicationLocales().toLanguageTags().lowercase(Locale.US)
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_bg))
        val activeFg = ContextCompat.getColor(this, R.color.accent_fg)
        val inactiveBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_pill))
        val inactiveFg = ContextCompat.getColor(this, R.color.text_secondary)

        fun stylePill(button: MaterialButton, active: Boolean) {
            button.backgroundTintList = if (active) activeBg else inactiveBg
            button.setTextColor(if (active) activeFg else inactiveFg)
        }

        val isEn = tag.startsWith("en")
        val isTr = tag.startsWith("tr")
        stylePill(binding.btnLangSystem, !isEn && !isTr)
        stylePill(binding.btnLangEn, isEn)
        stylePill(binding.btnLangTr, isTr)

        binding.btnLangSystem.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
        }
        binding.btnLangEn.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }
        binding.btnLangTr.setOnClickListener {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("tr"))
        }
    }

    private fun showOnboardingIfFirstLaunch() {
        binding.root.post {
            if (!isFinishing && !isDestroyed && !AppSettings.isOnboardingCompleted()) {
                startSpotlightTour()
            }
        }
    }

    private fun startSpotlightTour() {
        val steps = listOf(
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_1_title),
                body = getString(R.string.tour_1_body),
                targetProvider = { binding.connectionStatusBar },
                onBeforeShow = {
                    selectBottomTab(BottomTab.CAST)
                    binding.castPage.scrollTo(0, 0)
                },
                cornerRadiusDp = 24f
            ),
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_2_title),
                body = getString(R.string.tour_2_body),
                targetProvider = { binding.quickCastDock },
                onBeforeShow = {
                    selectBottomTab(BottomTab.CAST)
                    binding.castPage.post {
                        binding.castPage.scrollTo(0, binding.quickCastDock.bottom)
                    }
                },
                cornerRadiusDp = 22f
            ),
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_3_title),
                body = getString(R.string.tour_3_body),
                targetProvider = { binding.btnAddChannel },
                onBeforeShow = {
                    selectBottomTab(BottomTab.LIVE_TV)
                },
                cornerRadiusDp = 22f
            ),
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_4_title),
                body = getString(R.string.tour_4_body),
                targetProvider = { binding.quickShareCard },
                onBeforeShow = {
                    selectBottomTab(BottomTab.SETTINGS)
                    binding.settingsPage.scrollTo(0, 0)
                },
                cornerRadiusDp = 22f
            ),
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_5_title),
                body = getString(R.string.tour_5_body),
                targetProvider = { binding.audioDelayCard },
                onBeforeShow = {
                    selectBottomTab(BottomTab.SETTINGS)
                    binding.settingsPage.post {
                        val targetY = (binding.audioDelayCard.top - (24 * resources.displayMetrics.density).toInt())
                            .coerceAtLeast(0)
                        binding.settingsPage.scrollTo(0, targetY)
                    }
                },
                cornerRadiusDp = 22f
            ),
            SpotlightTourView.TourStep(
                title = getString(R.string.tour_6_title),
                body = getString(R.string.tour_6_body),
                targetProvider = { binding.batteryCard },
                onBeforeShow = {
                    selectBottomTab(BottomTab.SETTINGS)
                    binding.settingsPage.post {
                        val targetY = (binding.batteryCard.top - (24 * resources.displayMetrics.density).toInt())
                            .coerceAtLeast(0)
                        binding.settingsPage.scrollTo(0, targetY)
                    }
                },
                cornerRadiusDp = 22f
            )
        )

        binding.spotlightOverlay.start(steps) {
            AppSettings.setOnboardingCompleted(true)
            selectBottomTab(BottomTab.CAST)
            binding.castPage.scrollTo(0, 0)
        }
    }

    private fun currentVersionName(): String =
        runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "1.0.0" }

    private fun scheduleAutoUpdateCheck() {
        lifecycleScope.launch {
            delay(2500L)
            if (AppSettings.settings.value.autoUpdateCheckEnabled && AppSettings.shouldAutoCheckUpdate()) {
                checkForUpdates(manual = false)
            }
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        if (manual) {
            Toast.makeText(this, R.string.toast_checking_updates, Toast.LENGTH_SHORT).show()
        }
        AppSettings.markUpdateChecked()
        lifecycleScope.launch {
            when (val result = UpdateChecker.checkLatestRelease(currentVersionName())) {
                is UpdateChecker.CheckResult.UpdateAvailable -> {
                    if (!isFinishing && !isDestroyed) {
                        showUpdateAvailableDialog(result.release)
                    }
                }
                is UpdateChecker.CheckResult.UpToDate -> {
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_up_to_date, result.currentVersion),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is UpdateChecker.CheckResult.NoReleaseYet -> {
                    if (manual) {
                        Toast.makeText(this@MainActivity, R.string.toast_no_release_yet, Toast.LENGTH_SHORT).show()
                    }
                }
                is UpdateChecker.CheckResult.Error -> {
                    if (manual) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_update_check_failed, result.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(release: UpdateChecker.ReleaseInfo) {
        val dialogBinding = DialogUpdateAvailableBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogBinding.tvUpdateVersionBadge.text = release.tagName
        dialogBinding.tvUpdateMeta.text = if (release.apkSizeBytes > 0L) {
            getString(R.string.dialog_update_size_format, release.apkSizeBytes / (1024f * 1024f))
        } else {
            getString(R.string.dialog_update_source)
        }

        val combinedNotes = buildCombinedLocalizedReleaseNotes(release)
            .ifBlank { getString(R.string.dialog_update_no_notes) }
        dialogBinding.tvUpdateNotes.text = formatMarkdownNotes(combinedNotes)

        val maxNotesHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        dialogBinding.svUpdateNotes.post {
            if (dialogBinding.tvUpdateNotes.height > maxNotesHeight) {
                dialogBinding.svUpdateNotes.layoutParams = dialogBinding.svUpdateNotes.layoutParams.apply {
                    height = maxNotesHeight
                }
            }
        }

        dialogBinding.btnUpdateLater.setOnClickListener { dialog.dismiss() }

        if (!release.apkDownloadUrl.isNullOrBlank()) {
            val existingApk = UpdateChecker.findExistingDownloadedApk(this, release)
            dialogBinding.btnUpdateAction.setText(
                if (existingApk != null) R.string.btn_already_downloaded_install
                else R.string.btn_download_apk
            )
            dialogBinding.btnUpdateAction.setOnClickListener {
                dialog.dismiss()
                if (existingApk != null) {
                    showDownloadedApkReadyDialog(existingApk)
                } else {
                    startApkDownload(release)
                }
            }
        } else {
            dialogBinding.btnUpdateAction.setText(R.string.btn_open_release_page)
            dialogBinding.btnUpdateAction.setOnClickListener {
                dialog.dismiss()
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                }
            }
        }

        dialog.show()
    }

    private fun buildCombinedLocalizedReleaseNotes(release: UpdateChecker.ReleaseInfo): String {
        val entries = release.versionNotesList
        if (entries.size <= 1) {
            return extractLocalizedReleaseNotes(release.releaseNotes)
        }
        val redundantHeadingRegex = Regex(
            "^#{1,6}\\s*(?:What's New|Yenilikler)\\s*$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
        return entries.mapNotNull { entry ->
            val localized = extractLocalizedReleaseNotes(entry.rawBody)
                .replace(redundantHeadingRegex, "")
                .trim()
            if (localized.isBlank()) null
            else "### ${entry.tagName}\n$localized"
        }.joinToString("\n\n")
    }

    private fun extractLocalizedReleaseNotes(rawNotes: String): String {
        val trRegex = Regex(
            "<!--\\s*lang:tr\\s*-->([\\s\\S]*?)(?:<!--\\s*/lang:tr\\s*-->|$)",
            RegexOption.IGNORE_CASE
        )
        val match = trRegex.find(rawNotes) ?: return rawNotes.trim()

        val isTurkish = resources.configuration.locales.get(0)?.language?.lowercase(Locale.US) == "tr"
        val trSection = match.groupValues[1]
            .replace(Regex("</?(?:details|summary)[^>]*>", RegexOption.IGNORE_CASE), "")
            .trim()

        val detailsWithTrRegex = Regex(
            "<details>[\\s\\S]*?<!--\\s*lang:tr\\s*-->[\\s\\S]*?</details>",
            RegexOption.IGNORE_CASE
        )
        val enSection = if (detailsWithTrRegex.containsMatchIn(rawNotes)) {
            detailsWithTrRegex.replace(rawNotes, "").trim()
        } else {
            rawNotes.substring(0, match.range.first).trim()
        }

        return if (isTurkish && trSection.isNotBlank()) {
            trSection
        } else {
            enSection.ifBlank { rawNotes.trim() }
        }
    }

    private fun formatMarkdownNotes(markdown: String): CharSequence {
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val pillBg = ContextCompat.getColor(this, R.color.bg_pill)
        val sb = SpannableStringBuilder()
        val lines = markdown.trim().split(Regex("\\r?\\n"))
        var prevBlank = false

        lines.forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                if (!prevBlank && sb.isNotEmpty()) {
                    sb.append("\n")
                    prevBlank = true
                }
                return@forEach
            }
            prevBlank = false
            if (sb.isNotEmpty()) sb.append("\n")

            val headingMatch = Regex("^#{1,6}\\s+(.+)$").matchEntire(trimmed)
            val bulletMatch = Regex("^[-*+]\\s+(.+)$").matchEntire(trimmed)
            when {
                headingMatch != null -> {
                    val start = sb.length
                    appendInlineMarkdown(sb, headingMatch.groupValues[1], textPrimary, pillBg)
                    val end = sb.length
                    if (end > start) {
                        sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(textPrimary), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(RelativeSizeSpan(1.06f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                bulletMatch != null -> {
                    sb.append("•  ")
                    appendInlineMarkdown(sb, bulletMatch.groupValues[1], textPrimary, pillBg)
                }
                else -> {
                    appendInlineMarkdown(sb, trimmed, textPrimary, pillBg)
                }
            }
        }
        return sb
    }

    private fun appendInlineMarkdown(
        sb: SpannableStringBuilder,
        text: String,
        textPrimary: Int,
        codeBg: Int
    ) {
        val tokenRegex = Regex("""(\*\*(.+?)\*\*|__(.+?)__|`([^`]+)`|\[([^\]]+)]\(([^)]+)\)|\*(?!\s)(.+?)(?<!\s)\*)""")
        var cursor = 0
        for (match in tokenRegex.findAll(text)) {
            if (match.range.first > cursor) {
                sb.append(text.substring(cursor, match.range.first))
            }
            val start = sb.length
            when {
                match.groups[2] != null || match.groups[3] != null -> {
                    val content = match.groups[2]?.value ?: match.groups[3]?.value.orEmpty()
                    sb.append(content)
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(textPrimary), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                match.groups[4] != null -> {
                    val content = match.groups[4]?.value.orEmpty()
                    sb.append(" ").append(content).append(" ")
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(textPrimary), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(codeBg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                match.groups[5] != null -> {
                    sb.append(match.groups[5]?.value.orEmpty())
                }
                match.groups[7] != null -> {
                    sb.append(match.groups[7]?.value.orEmpty())
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            sb.append(text.substring(cursor))
        }
    }

    private fun startApkDownload(release: UpdateChecker.ReleaseInfo) {
        val dialogBinding = DialogUpdateDownloadBinding.inflate(layoutInflater)
        dialogBinding.tvDownloadFile.text = release.apkFileName
        dialogBinding.tvDownloadPercent.text = getString(R.string.dialog_downloading_progress, 0)
        dialogBinding.pbDownloadProgress.isIndeterminate = true

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        val downloadJob = lifecycleScope.launch {
            try {
                val downloaded = UpdateChecker.downloadApkToDownloads(this@MainActivity, release) { pct ->
                    if (pct < 0) {
                        dialogBinding.pbDownloadProgress.isIndeterminate = true
                    } else {
                        dialogBinding.pbDownloadProgress.isIndeterminate = false
                        dialogBinding.pbDownloadProgress.progress = pct
                        dialogBinding.tvDownloadPercent.text =
                            getString(R.string.dialog_downloading_progress, pct)
                    }
                }
                if (dialog.isShowing) dialog.dismiss()
                if (!isFinishing && !isDestroyed) {
                    showDownloadedApkReadyDialog(downloaded)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (dialog.isShowing) dialog.dismiss()
            } catch (e: Exception) {
                if (dialog.isShowing) dialog.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    getString(
                        R.string.toast_download_failed,
                        e.message ?: getString(R.string.toast_unknown_error)
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        dialogBinding.btnCancelDownload.setOnClickListener {
            downloadJob.cancel()
            if (dialog.isShowing) dialog.dismiss()
            Toast.makeText(this, R.string.toast_download_cancelled, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDownloadedApkReadyDialog(downloaded: UpdateChecker.DownloadedApk) {
        val hasUnknownAuto = UnknownAutoHelper.isUnknownAutoInstalled(this)
        val dialogBinding = DialogObsidianConfirmBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogBinding.tvConfirmTitle.setText(R.string.dialog_update_ready_title)
        dialogBinding.tvConfirmMessage.text = getString(
            if (hasUnknownAuto) R.string.dialog_update_ready_message_unknownauto
            else R.string.dialog_update_ready_message_no_unknownauto,
            downloaded.displayPath
        )
        dialogBinding.btnConfirmCancel.setText(R.string.btn_close)
        dialogBinding.btnConfirmPositive.setText(
            if (hasUnknownAuto) R.string.btn_open_in_unknownauto
            else R.string.btn_get_unknownauto
        )
        dialogBinding.btnConfirmPositive.setTextColor(ContextCompat.getColor(this, R.color.accent_fg))
        dialogBinding.btnConfirmPositive.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.accent_bg)
        )
        dialogBinding.btnConfirmPositive.strokeWidth = 0

        dialogBinding.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnConfirmPositive.setOnClickListener {
            dialog.dismiss()
            if (hasUnknownAuto) {
                val method = UpdateChecker.launchApkInstaller(
                    this,
                    downloaded.uri,
                    preferUnknownAuto = true
                )
                if (method == UpdateChecker.InstallLaunchMethod.UNKNOWN_AUTO) {
                    Toast.makeText(this, R.string.toast_opening_in_unknownauto, Toast.LENGTH_SHORT).show()
                }
            } else {
                UnknownAutoHelper.openReleasesPage(this)
            }
        }
        dialog.show()
    }

    private fun updateBatteryStatusBadge() {
        if (!::binding.isInitialized) return
        val pm = getSystemService(PowerManager::class.java)
        val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) == true
        if (ignoring) {
            binding.tvBatteryStatus.text = getString(R.string.battery_status_unrestricted)
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connected))
            binding.tvBatteryStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_connected_bg)
            )
        } else {
            binding.tvBatteryStatus.text = getString(R.string.battery_status_optimized)
            binding.tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvBatteryStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.bg_pill)
            )
        }
    }

    private fun openBatterySettings() {
        val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(batteryIntent)
        } catch (_: Exception) {
            runCatching { startActivity(appDetailsIntent) }
        }
    }

    private fun updateAndroidAutoInstallStatus() {
        if (!::binding.isInitialized) return
        val attribution = UnknownAutoHelper.getInstallAttribution(this)
        val hasUnknownAuto = UnknownAutoHelper.isUnknownAutoInstalled(this)

        if (attribution.isPlayAttributed) {
            binding.tvAaInstallStatus.text = getString(R.string.aa_status_play_verified)
            binding.tvAaInstallStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connected))
            binding.tvAaInstallStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_connected_bg)
            )
            binding.tvAaInstallDesc.text = getString(
                if (hasUnknownAuto) R.string.setting_aa_install_desc_verified_ready
                else R.string.setting_aa_install_desc_verified_missing
            )
        } else {
            binding.tvAaInstallStatus.text = getString(R.string.aa_status_sideloaded)
            binding.tvAaInstallStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvAaInstallStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.bg_pill)
            )
            binding.tvAaInstallDesc.text = getString(R.string.setting_aa_install_desc_sideloaded)
        }

        binding.btnUnknownAutoAction.setText(
            if (hasUnknownAuto) R.string.btn_open_unknownauto
            else R.string.btn_get_unknownauto
        )
    }

    private fun showUnknownAutoGuideDialog() {
        val dialogBinding = DialogObsidianConfirmBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogBinding.tvConfirmTitle.setText(R.string.dialog_unknownauto_guide_title)
        dialogBinding.tvConfirmMessage.setText(R.string.dialog_unknownauto_guide_message)
        dialogBinding.btnConfirmCancel.setText(R.string.btn_later)
        dialogBinding.btnConfirmPositive.setText(R.string.btn_download_unknownauto)
        dialogBinding.btnConfirmPositive.setTextColor(ContextCompat.getColor(this, R.color.accent_fg))
        dialogBinding.btnConfirmPositive.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.accent_bg)
        )
        dialogBinding.btnConfirmPositive.strokeWidth = 0

        dialogBinding.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnConfirmPositive.setOnClickListener {
            dialog.dismiss()
            UnknownAutoHelper.openReleasesPage(this)
        }
        dialog.show()
    }

    private fun setupControls() {
        binding.btnPickVideo.setOnClickListener {
            videoPickerLauncher.launch(arrayOf("video/*"))
        }
        binding.connectionStatusBar.setOnLongClickListener {
            val log = CarCastController.getCarEventLog().ifBlank { "No car events recorded yet." }
            val dialogBinding = DialogObsidianConfirmBinding.inflate(layoutInflater)
            val dialog = MaterialAlertDialogBuilder(this)
                .setView(dialogBinding.root)
                .create()
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            dialogBinding.tvConfirmTitle.text = "Car Connection Log"
            dialogBinding.tvConfirmMessage.text = log
            dialogBinding.btnConfirmCancel.setText(R.string.btn_close)
            dialogBinding.btnConfirmPositive.visibility = View.GONE
            dialogBinding.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
            dialog.show()
            true
        }

        binding.btnPasteCast.setOnClickListener {
            castFromClipboard()
        }

        binding.etSmartUrl.doAfterTextChanged { text ->
            binding.btnClearUrl.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        binding.btnClearUrl.setOnClickListener {
            binding.etSmartUrl.setText("")
            binding.etSmartUrl.requestFocus()
        }

        binding.btnSendUrl.setOnClickListener {
            val raw = binding.etSmartUrl.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                Toast.makeText(this, R.string.toast_enter_valid_url, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            castFromUrl(raw)
        }

        binding.etSmartUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE
            ) {
                val raw = binding.etSmartUrl.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    castFromUrl(raw)
                }
                true
            } else {
                false
            }
        }

        binding.btnQueueUrl.setOnClickListener {
            val raw = binding.etSmartUrl.text?.toString()?.trim().orEmpty()
            val result = if (raw.isNotEmpty()) {
                CastIntentHelper.dispatchUrl(this, raw, enqueue = true)
            } else {
                CastIntentHelper.dispatchFromClipboard(this, enqueue = true)
            }
            if (result.success && raw.isNotEmpty()) {
                binding.etSmartUrl.setText("")
            }
            Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
        }

        binding.btnQueueNext.setOnClickListener {
            CarCastController.playNextInQueue()
        }

        binding.btnQueueClear.setOnClickListener {
            CarCastController.clearQueue()
            Toast.makeText(this, R.string.toast_queue_cleared, Toast.LENGTH_SHORT).show()
        }

        // Unified transport controls (adapts to channel zapping when isLiveStream == true)
        binding.btnBack10.setOnClickListener {
            val s = CarCastController.state.value
            when {
                s.isLiveStream && s.activeChannelId != null -> CarCastController.switchLiveChannel(-1)
                s.mode == CarCastController.CastMode.VIDEO -> CarCastController.seekVideoBy(-10_000L)
                s.mode == CarCastController.CastMode.WEB ->
                    CarCastController.sendWebCommand(CarCastController.WebCommand.SeekBack)
            }
        }

        binding.btnFwd10.setOnClickListener {
            val s = CarCastController.state.value
            when {
                s.isLiveStream && s.activeChannelId != null -> CarCastController.switchLiveChannel(1)
                s.mode == CarCastController.CastMode.VIDEO -> CarCastController.seekVideoBy(10_000L)
                s.mode == CarCastController.CastMode.WEB ->
                    CarCastController.sendWebCommand(CarCastController.WebCommand.SeekForward)
            }
        }

        binding.btnPlayPause.setOnClickListener {
            CarCastController.togglePlayPause()
        }

        binding.btnStop.setOnClickListener {
            CarCastController.stopCasting()
        }

        // Audio & quality controls
        binding.btnToggleMute.setOnClickListener {
            CarCastController.toggleMute()
        }

        binding.btnQuality.setOnClickListener {
            showQualityDialog()
        }
        binding.btnZoomMode.setOnClickListener {
            showZoomModeDialog()
        }

        binding.btnSkipAd.setOnClickListener {
            CarCastController.skipAd()
        }

        binding.btnReloadWeb.setOnClickListener {
            CarCastController.reloadCurrent()
        }

        binding.videoSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvCurrentTime.text = formatTime(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                seekBar?.let { CarCastController.seekTo(it.progress.toLong()) }
            }
        })
    }

    private fun setupLiveTv() {
        channelAdapter = TvChannelAdapter(
            onChannelClick = { channel ->
                CarCastController.playLiveChannel(channel)
                selectBottomTab(BottomTab.CAST)
                Toast.makeText(
                    this,
                    getString(R.string.toast_channel_opening, channel.name),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onChannelLongClick = { channel ->
                confirmDeleteChannel(channel)
            },
            onFavoriteClick = { channel ->
                TvChannelRepository.toggleFavorite(channel.id)
            }
        )
        binding.rvChannels.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = channelAdapter
        }

        binding.etChannelSearch.doAfterTextChanged { editable ->
            searchQuery = editable?.toString()?.trim().orEmpty()
            renderChannelList()
        }

        binding.btnAddChannel.setOnClickListener {
            showAddChannelMenu()
        }

        binding.btnEmptyImportUrl.setOnClickListener {
            showImportM3uUrlDialog()
        }

        binding.btnEmptyImportFile.setOnClickListener {
            m3uPickerLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun showAddChannelMenu() {
        val dialogBinding = DialogActionMenuBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogBinding.tvActionMenuTitle.setText(R.string.dialog_add_channel_title)
        dialogBinding.tvActionMenuSubtitle.setText(R.string.dialog_add_channel_subtitle)

        data class MenuEntry(
            val iconRes: Int,
            val titleRes: Int,
            val descRes: Int,
            val danger: Boolean = false,
            val onClick: () -> Unit
        )

        val entries = mutableListOf(
            MenuEntry(
                R.drawable.ic_paste,
                R.string.option_import_m3u_url,
                R.string.option_import_m3u_url_desc
            ) { showImportM3uUrlDialog() },
            MenuEntry(
                R.drawable.ic_live_tv,
                R.string.option_import_xtream,
                R.string.option_import_xtream_desc
            ) { showImportXtreamDialog() },
            MenuEntry(
                R.drawable.ic_video_file,
                R.string.option_import_m3u_file,
                R.string.option_import_m3u_file_desc
            ) { m3uPickerLauncher.launch(arrayOf("*/*")) },
            MenuEntry(
                R.drawable.ic_add,
                R.string.option_add_single_channel,
                R.string.option_add_single_channel_desc
            ) { showAddSingleChannelDialog() }
        )
        if (TvChannelRepository.channels.value.isNotEmpty()) {
            entries.add(
                MenuEntry(
                    R.drawable.ic_stop,
                    R.string.option_clear_all_channels,
                    R.string.option_clear_all_channels_desc,
                    danger = true
                ) { confirmClearAllChannels() }
            )
        }

        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val dangerColor = ContextCompat.getColor(this, R.color.status_danger)

        entries.forEachIndexed { idx, entry ->
            val row = ItemActionOptionBinding.inflate(
                layoutInflater,
                dialogBinding.actionMenuContainer,
                false
            )
            row.ivActionIcon.setImageResource(entry.iconRes)
            row.tvActionTitle.setText(entry.titleRes)
            row.tvActionDesc.setText(entry.descRes)

            val tint = if (entry.danger) dangerColor else textPrimary
            row.ivActionIcon.imageTintList = ColorStateList.valueOf(tint)
            row.tvActionTitle.setTextColor(tint)
            row.tvActionDesc.setTextColor(textSecondary)

            row.actionOptionRow.setOnClickListener {
                dialog.dismiss()
                entry.onClick()
            }

            dialogBinding.actionMenuContainer.addView(row.root)
            if (idx < entries.lastIndex) {
                addHairlineDivider(dialogBinding.actionMenuContainer)
            }
        }

        dialogBinding.btnActionMenuCancel.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun addHairlineDivider(container: LinearLayout) {
        val dp = resources.displayMetrics.density
        val divider = View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.stroke_subtle))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp.toInt().coerceAtLeast(1)
            ).apply {
                val inset = (20 * dp).toInt()
                marginStart = inset
                marginEnd = inset
            }
        }
        container.addView(divider)
    }

    private fun confirmClearAllChannels() {
        showObsidianConfirmDialog(
            title = getString(R.string.dialog_clear_all_title),
            message = getString(R.string.dialog_clear_all_message),
            positiveLabel = getString(R.string.btn_clear_all)
        ) {
            TvChannelRepository.clearAllChannels()
            selectedCategory = CATEGORY_ALL
            Toast.makeText(this, R.string.toast_all_channels_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showImportM3uUrlDialog() {
        val dialogBinding = DialogImportM3uUrlBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun submit() {
            val url = dialogBinding.etM3uUrl.text?.toString()?.trim().orEmpty()
            if (url.isEmpty()) {
                Toast.makeText(this, R.string.toast_enter_m3u_url, Toast.LENGTH_SHORT).show()
                return
            }
            val replace = dialogBinding.switchReplaceM3u.isChecked
            dialog.dismiss()
            Toast.makeText(this, R.string.toast_downloading_list, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                try {
                    val count = TvChannelRepository.importFromM3uUrl(url, replace)
                    val msg = if (count > 0) {
                        getString(R.string.toast_imported_count, count)
                    } else {
                        getString(R.string.toast_no_channels_in_list)
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(
                            R.string.toast_m3u_download_failed,
                            e.message ?: getString(R.string.toast_unknown_error)
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        dialogBinding.etM3uUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                submit()
                true
            } else {
                false
            }
        }
        dialogBinding.btnM3uCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnM3uImport.setOnClickListener { submit() }
        dialog.show()
    }

    private fun showImportXtreamDialog() {
        val dialogBinding = DialogImportXtreamBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun submit() {
            val server = dialogBinding.etXtreamServer.text?.toString()?.trim().orEmpty()
            val user = dialogBinding.etXtreamUser.text?.toString()?.trim().orEmpty()
            val pass = dialogBinding.etXtreamPass.text?.toString()?.trim().orEmpty()
            if (server.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                Toast.makeText(this, R.string.toast_xtream_fill_fields, Toast.LENGTH_SHORT).show()
                return
            }
            val replace = dialogBinding.switchReplaceXtream.isChecked
            dialog.dismiss()
            Toast.makeText(this, R.string.toast_downloading_list, Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                try {
                    val count = TvChannelRepository.importFromXtream(server, user, pass, replace)
                    val msg = if (count > 0) {
                        getString(R.string.toast_imported_count, count)
                    } else {
                        getString(R.string.toast_no_channels_in_list)
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(
                            R.string.toast_m3u_download_failed,
                            e.message ?: getString(R.string.toast_unknown_error)
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        dialogBinding.etXtreamPass.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                submit()
                true
            } else {
                false
            }
        }
        dialogBinding.btnXtreamCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnXtreamImport.setOnClickListener { submit() }
        dialog.show()
    }

    private fun importM3uFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                val text = contentResolver.openInputStream(uri)?.use {
                    TvChannelRepository.readBoundedUtf8(it)
                }.orEmpty()
                val count = TvChannelRepository.importFromM3uText(text, replaceExisting = false)
                val msg = if (count > 0) {
                    getString(R.string.toast_added_count, count)
                } else {
                    getString(R.string.toast_no_channels_in_file)
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    getString(
                        R.string.toast_m3u_read_failed,
                        e.message ?: getString(R.string.toast_unknown_error)
                    ),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showAddSingleChannelDialog() {
        val dialogBinding = DialogAddChannelBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun submit() {
            val url = dialogBinding.etChannelUrl.text?.toString()?.trim().orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                Toast.makeText(this, R.string.toast_enter_http_url, Toast.LENGTH_SHORT).show()
                return
            }
            val ch = TvChannelRepository.addChannel(
                name = dialogBinding.etChannelName.text?.toString().orEmpty(),
                streamUrl = url,
                category = dialogBinding.etChannelCategory.text?.toString().orEmpty()
            )
            dialog.dismiss()
            Toast.makeText(
                this,
                getString(R.string.toast_channel_added, ch.name),
                Toast.LENGTH_SHORT
            ).show()
        }

        dialogBinding.etChannelCategory.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        dialogBinding.btnChannelCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnChannelAdd.setOnClickListener { submit() }
        dialog.show()
    }

    private fun confirmDeleteChannel(channel: TvChannel) {
        showObsidianConfirmDialog(
            title = channel.name,
            message = getString(R.string.dialog_remove_channel_message),
            positiveLabel = getString(R.string.btn_remove)
        ) {
            TvChannelRepository.removeChannel(channel.id)
            Toast.makeText(this, R.string.toast_channel_removed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showObsidianConfirmDialog(
        title: String,
        message: String,
        positiveLabel: String,
        onConfirm: () -> Unit
    ) {
        val dialogBinding = DialogObsidianConfirmBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        dialogBinding.tvConfirmTitle.text = title
        dialogBinding.tvConfirmMessage.text = message
        dialogBinding.btnConfirmPositive.text = positiveLabel
        dialogBinding.btnConfirmCancel.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnConfirmPositive.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        dialog.show()
    }

    private fun observeTvChannels() {
        lifecycleScope.launch {
            TvChannelRepository.channels.collectLatest {
                rebuildCategoryPillsIfNeeded()
                renderChannelList()
            }
        }
        lifecycleScope.launch {
            TvChannelRepository.favoriteIds.collectLatest {
                renderChannelList()
            }
        }
    }

    private fun observeErrors() {
        lifecycleScope.launch {
            CarCastController.errors.collectLatest { message ->
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun rebuildCategoryPillsIfNeeded() {
        val dynamicCats = TvChannelRepository.channels.value
            .map { it.category }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        val keys = listOf(CATEGORY_ALL, CATEGORY_FAV) + dynamicCats
        if (keys == lastCategoryKeys) return
        lastCategoryKeys = keys
        if (selectedCategory !in keys) {
            selectedCategory = CATEGORY_ALL
        }
        renderCategoryPills(keys)
    }

    private fun renderCategoryPills(keys: List<String>) {
        val container = binding.tvCategoryChipsContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val activeBg = ContextCompat.getColor(this, R.color.accent_bg)
        val activeFg = ContextCompat.getColor(this, R.color.accent_fg)
        val inactiveBg = ContextCompat.getColor(this, R.color.bg_pill)
        val inactiveFg = ContextCompat.getColor(this, R.color.text_secondary)

        keys.forEach { cat ->
            val selected = cat == selectedCategory
            val pill = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = when (cat) {
                    CATEGORY_ALL -> getString(R.string.category_all)
                    CATEGORY_FAV -> getString(R.string.category_favorites)
                    else -> cat
                }
                textSize = 12f
                isAllCaps = false
                cornerRadius = (999 * dp).toInt()
                insetTop = 0
                insetBottom = 0
                strokeWidth = 0
                minWidth = 0
                minimumWidth = 0
                minHeight = (36 * dp).toInt()
                minimumHeight = (36 * dp).toInt()
                setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), 0)
                backgroundTintList = ColorStateList.valueOf(if (selected) activeBg else inactiveBg)
                setTextColor(if (selected) activeFg else inactiveFg)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (36 * dp).toInt()
                ).apply {
                    marginEnd = (6 * dp).toInt()
                }
                setOnClickListener {
                    selectedCategory = cat
                    renderCategoryPills(lastCategoryKeys)
                    renderChannelList()
                }
            }
            container.addView(pill)
        }
    }

    private fun renderChannelList() {
        val all = TvChannelRepository.channels.value
        val favs = TvChannelRepository.favoriteIds.value
        val activeId = CarCastController.state.value.activeChannelId
        val q = searchQuery.lowercase(Locale.forLanguageTag("tr-TR"))

        val filtered = all.filter { ch ->
            val catOk = when (selectedCategory) {
                CATEGORY_ALL -> true
                CATEGORY_FAV -> favs.contains(ch.id)
                else -> ch.category == selectedCategory
            }
            val searchOk = q.isEmpty() ||
                ch.name.lowercase(Locale.forLanguageTag("tr-TR")).contains(q) ||
                ch.category.lowercase(Locale.forLanguageTag("tr-TR")).contains(q)
            catOk && searchOk
        }

        channelAdapter.updateMeta(favs, activeId)
        channelAdapter.submitList(filtered)
        if (all.isEmpty()) {
            binding.emptyChannelsCard.visibility = View.VISIBLE
            binding.tvEmptyChannels.visibility = View.GONE
        } else if (filtered.isEmpty()) {
            binding.emptyChannelsCard.visibility = View.GONE
            binding.tvEmptyChannels.visibility = View.VISIBLE
        } else {
            binding.emptyChannelsCard.visibility = View.GONE
            binding.tvEmptyChannels.visibility = View.GONE
        }
    }

    private fun castFromClipboard() {
        val result = CastIntentHelper.dispatchFromClipboard(this)
        if (result.success) {
            result.normalizedUrl?.let { binding.etSmartUrl.setText(it) }
            selectBottomTab(BottomTab.CAST)
        }
        Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
    }

    private fun qualityLabel(quality: CarCastController.VideoQuality): String =
        if (quality == CarCastController.VideoQuality.AUTO) getString(R.string.quality_auto) else quality.label

    private fun qualityDescription(quality: CarCastController.VideoQuality): String = when (quality) {
        CarCastController.VideoQuality.AUTO -> getString(R.string.quality_desc_auto)
        CarCastController.VideoQuality.HD_1080 -> getString(R.string.quality_desc_1080)
        CarCastController.VideoQuality.HD_720 -> getString(R.string.quality_desc_720)
        CarCastController.VideoQuality.SD_480 -> getString(R.string.quality_desc_480)
        CarCastController.VideoQuality.SD_360 -> getString(R.string.quality_desc_360)
    }

    private fun showQualityDialog() {
        val dialogBinding = DialogQualityPickerBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val currentQuality = CarCastController.state.value.preferredQuality
        val checkColor = ContextCompat.getColor(this, R.color.status_connected)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)

        val qualities = CarCastController.VideoQuality.entries
        qualities.forEachIndexed { idx, quality ->
            val item = ItemQualityOptionBinding.inflate(
                layoutInflater,
                dialogBinding.qualityOptionsContainer,
                false
            )
            val selected = quality == currentQuality
            item.tvQualityLabel.text = qualityLabel(quality)
            item.tvQualityDesc.text = qualityDescription(quality)
            item.tvQualityLabel.setTextColor(if (selected) checkColor else textPrimary)
            item.tvQualityLabel.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            item.tvQualityDesc.setTextColor(textSecondary)
            item.ivQualityCheck.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            item.ivQualityCheck.imageTintList = ColorStateList.valueOf(checkColor)

            item.qualityOptionRow.setOnClickListener {
                CarCastController.setPreferredQuality(quality)
                Toast.makeText(
                    this,
                    getString(R.string.toast_quality_selected, qualityLabel(quality)),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }

            dialogBinding.qualityOptionsContainer.addView(item.root)
            if (idx < qualities.lastIndex) {
                addHairlineDivider(dialogBinding.qualityOptionsContainer)
            }
        }

        dialogBinding.btnQualityCancel.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showZoomModeDialog() {
        val currentMode = AppSettings.settings.value.videoZoomMode
        val dialogBinding = DialogQualityPickerBinding.inflate(layoutInflater)
        dialogBinding.tvPickerTitle.setText(R.string.dialog_zoom_title)
        dialogBinding.tvPickerSubtitle.setText(R.string.dialog_zoom_subtitle)

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val checkColor = ContextCompat.getColor(this, R.color.status_connected)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)

        val modes = AppSettings.VideoZoomMode.entries
        modes.forEachIndexed { idx, mode ->
            val item = ItemQualityOptionBinding.inflate(
                layoutInflater,
                dialogBinding.qualityOptionsContainer,
                false
            )
            val selected = mode == currentMode
            item.tvQualityLabel.text = zoomModeLabel(mode)
            item.tvQualityDesc.text = zoomModeDescription(mode)
            item.tvQualityLabel.setTextColor(if (selected) checkColor else textPrimary)
            item.tvQualityLabel.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            item.tvQualityDesc.setTextColor(textSecondary)
            item.ivQualityCheck.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            item.ivQualityCheck.imageTintList = ColorStateList.valueOf(checkColor)

            item.qualityOptionRow.setOnClickListener {
                AppSettings.setVideoZoomMode(mode)
                Toast.makeText(
                    this,
                    getString(R.string.toast_zoom_selected, zoomModeLabel(mode)),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }

            dialogBinding.qualityOptionsContainer.addView(item.root)
            if (idx < modes.lastIndex) {
                addHairlineDivider(dialogBinding.qualityOptionsContainer)
            }
        }

        dialogBinding.btnQualityCancel.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun zoomModeLabel(mode: AppSettings.VideoZoomMode): String = when (mode) {
        AppSettings.VideoZoomMode.FIT -> getString(R.string.zoom_fit)
        AppSettings.VideoZoomMode.BALANCED -> getString(R.string.zoom_balanced)
        AppSettings.VideoZoomMode.ZOOM -> getString(R.string.zoom_fill)
        AppSettings.VideoZoomMode.STRETCH -> getString(R.string.zoom_stretch)
    }

    private fun zoomModeDescription(mode: AppSettings.VideoZoomMode): String = when (mode) {
        AppSettings.VideoZoomMode.FIT -> getString(R.string.zoom_fit_desc)
        AppSettings.VideoZoomMode.BALANCED -> getString(R.string.zoom_balanced_desc)
        AppSettings.VideoZoomMode.ZOOM -> getString(R.string.zoom_fill_desc)
        AppSettings.VideoZoomMode.STRETCH -> getString(R.string.zoom_stretch_desc)
    }

    private fun castFromUrl(rawUrl: String, initialTitle: String? = null) {
        val result = CastIntentHelper.dispatchUrl(this, rawUrl, initialTitle)
        if (result.success) {
            result.normalizedUrl?.let { binding.etSmartUrl.setText(it) }
            selectBottomTab(BottomTab.CAST)
        }
        Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
    }

    private fun observeState() {
        lifecycleScope.launch {
            CarCastController.state.collectLatest { state ->
                val colorConnected = ContextCompat.getColor(this@MainActivity, R.color.status_connected)
                val colorConnectedBg = ContextCompat.getColor(this@MainActivity, R.color.status_connected_bg)
                val colorIdleDot = ContextCompat.getColor(this@MainActivity, R.color.status_idle)
                val colorPill = ContextCompat.getColor(this@MainActivity, R.color.bg_pill)
                val colorAccentBg = ContextCompat.getColor(this@MainActivity, R.color.accent_bg)
                val colorAccentFg = ContextCompat.getColor(this@MainActivity, R.color.accent_fg)
                val colorTextPrimary = ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                val colorTextSecondary = ContextCompat.getColor(this@MainActivity, R.color.text_secondary)

                if (state.isCarConnected) {
                    binding.connectionDot.backgroundTintList = ColorStateList.valueOf(colorConnected)
                    binding.tvConnectionStatus.text =
                        getString(R.string.car_connected_format, state.carWidth, state.carHeight)
                } else {
                    binding.connectionDot.backgroundTintList = ColorStateList.valueOf(colorIdleDot)
                    binding.tvConnectionStatus.text = getString(R.string.car_waiting)
                }

                binding.tvModeBadge.text = when {
                    state.mode == CarCastController.CastMode.IDLE -> getString(R.string.badge_ready)
                    state.isLiveStream -> getString(R.string.badge_live_tv)
                    state.mode == CarCastController.CastMode.VIDEO ->
                        if (state.isPlaying) getString(R.string.badge_live) else getString(R.string.badge_paused)
                    state.canSkipAd -> getString(R.string.badge_ad)
                    state.isPlaying -> getString(R.string.badge_live)
                    else -> getString(R.string.badge_paused)
                }

                val isIdle = state.mode == CarCastController.CastMode.IDLE
                val isVideo = state.mode == CarCastController.CastMode.VIDEO
                val isWeb = state.mode == CarCastController.CastMode.WEB
                val isLive = state.isLiveStream
                val isLiveTvChannel = state.isLiveStream && state.activeChannelId != null

                binding.activeMediaGroup.visibility = if (isIdle) View.GONE else View.VISIBLE
                binding.idleStateGroup.visibility = if (isIdle) View.VISIBLE else View.GONE
                updatePhonePreview(state)
                binding.videoSeekContainer.visibility = if (!isIdle && !isLive) View.VISIBLE else View.GONE
                binding.audioControlsRow.visibility = if (isVideo) View.VISIBLE else View.GONE
                if (isIdle || !isVideo) {
                    isBrightnessBarExpanded = false
                    binding.carBrightnessContainer.visibility = View.GONE
                } else {
                    binding.carBrightnessContainer.visibility = if (isBrightnessBarExpanded) View.VISIBLE else View.GONE
                }
                val showReload = isWeb || (isVideo && state.webUrl.isNotBlank())
                binding.btnZoomMode.visibility = if (isVideo) View.VISIBLE else View.GONE
                binding.btnZoomMode.text = getString(R.string.btn_zoom_prefix, zoomModeLabel(state.videoZoomMode))
                binding.btnReloadWeb.visibility = if (showReload) View.VISIBLE else View.GONE
                (binding.btnReloadWeb.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    val marginStart = if (isVideo && showReload) (8 * resources.displayMetrics.density).toInt() else 0
                    if (lp.marginStart != marginStart) {
                        lp.marginStart = marginStart
                        binding.btnReloadWeb.layoutParams = lp
                    }
                }
                binding.secondaryUtilityRow.visibility = if (isVideo || showReload) View.VISIBLE else View.GONE
                binding.btnSkipAd.visibility = if (isWeb) View.VISIBLE else View.GONE

                if (isLiveTvChannel) {
                    binding.btnBack10.text = "‹"
                    binding.btnFwd10.text = "›"
                    binding.btnBack10.contentDescription = getString(R.string.btn_prev_channel)
                    binding.btnFwd10.contentDescription = getString(R.string.btn_next_channel)
                } else {
                    binding.btnBack10.text = "−10s"
                    binding.btnFwd10.text = "+10s"
                    binding.btnBack10.contentDescription = getString(R.string.cd_seek_back_10)
                    binding.btnFwd10.contentDescription = getString(R.string.cd_seek_fwd_10)
                }

                if (!isIdle) {
                    binding.tvMediaSource.text = when {
                        isLiveTvChannel -> getString(R.string.nav_live_tv)
                        state.webUrl.isNotBlank() -> CastIntentHelper.detectSourceLabel(state.webUrl)
                        isVideo -> getString(R.string.source_local_video)
                        else -> CastIntentHelper.detectSourceLabel(state.webUrl)
                    }
                    binding.tvNowPlaying.text = state.mediaTitle.ifBlank { getString(R.string.title_playing_on_car) }
                }

                binding.btnPlayPause.setIconResource(
                    if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
                binding.btnPlayPause.contentDescription =
                    if (state.isPlaying) getString(R.string.btn_pause) else getString(R.string.btn_play)

                if (state.isMuted) {
                    binding.btnToggleMute.text = getString(R.string.btn_unmute)
                    binding.btnToggleMute.setIconResource(R.drawable.ic_volume_off)
                    binding.btnToggleMute.backgroundTintList = ColorStateList.valueOf(colorAccentBg)
                    binding.btnToggleMute.setTextColor(colorAccentFg)
                    binding.btnToggleMute.iconTint = ColorStateList.valueOf(colorAccentFg)
                } else {
                    binding.btnToggleMute.text = getString(R.string.btn_mute)
                    binding.btnToggleMute.setIconResource(R.drawable.ic_volume_on)
                    binding.btnToggleMute.backgroundTintList = ColorStateList.valueOf(colorPill)
                    binding.btnToggleMute.setTextColor(colorTextPrimary)
                    binding.btnToggleMute.iconTint = ColorStateList.valueOf(colorTextPrimary)
                }

                if (isWeb) {
                    if (state.canSkipAd) {
                        binding.btnSkipAd.backgroundTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(this@MainActivity, R.color.status_ad_bg)
                        )
                        val adFg = ContextCompat.getColor(this@MainActivity, R.color.status_ad_fg)
                        binding.btnSkipAd.setTextColor(adFg)
                        binding.btnSkipAd.iconTint = ColorStateList.valueOf(adFg)
                    } else {
                        binding.btnSkipAd.backgroundTintList = ColorStateList.valueOf(colorPill)
                        binding.btnSkipAd.setTextColor(colorTextSecondary)
                        binding.btnSkipAd.iconTint = ColorStateList.valueOf(colorTextSecondary)
                    }
                }

                val qLabel = qualityLabel(state.preferredQuality)
                val qSuffix = if (isVideo && state.activeVideoHeight > 0 &&
                    (state.preferredQuality == CarCastController.VideoQuality.AUTO ||
                        state.activeVideoHeight != state.preferredQuality.maxHeight)
                ) {
                    " (${state.activeVideoHeight}p)"
                } else {
                    ""
                }
                binding.btnQuality.text =
                    "${getString(R.string.btn_quality_prefix)}: $qLabel$qSuffix"

                if (!isUserSeeking && !isIdle && !isLive) {
                    val durLong = state.durationMs.coerceAtLeast(0L)
                    val posLong = state.positionMs.coerceAtLeast(0L).coerceAtMost(durLong)
                    binding.videoSeekBar.isEnabled = durLong > 0L
                    binding.videoSeekBar.max = durLong.toInt()
                    binding.videoSeekBar.progress = posLong.toInt()
                    binding.tvCurrentTime.text = formatTime(state.positionMs)
                    binding.tvTotalTime.text = if (durLong > 0L) formatTime(durLong) else "--:--"
                }

                channelAdapter.updateMeta(TvChannelRepository.favoriteIds.value, state.activeChannelId)
                renderQueueIfChanged(state.queue)
            }
        }
    }

    private fun renderQueueIfChanged(queue: List<CarCastController.QueueItem>) {
        if (queue == lastRenderedQueue) return
        lastRenderedQueue = queue
        if (queue.isEmpty()) {
            binding.queueCard.visibility = View.GONE
            binding.queueItemsContainer.removeAllViews()
            return
        }
        binding.queueCard.visibility = View.VISIBLE
        binding.tvQueueHeader.text = getString(R.string.queue_header_format, queue.size)
        binding.queueItemsContainer.removeAllViews()
        queue.forEachIndexed { idx, item ->
            val row = ItemQueueEntryBinding.inflate(layoutInflater, binding.queueItemsContainer, false)
            row.tvQueueIndex.text = "${idx + 1}"
            row.tvQueueItemTitle.text = item.title
            row.tvQueueItemSource.text = item.sourceLabel
            row.queueItemRow.setOnClickListener {
                CarCastController.playQueueItem(item.id)
            }
            row.btnQueueItemRemove.setOnClickListener {
                CarCastController.removeQueueItem(item.id)
            }
            binding.queueItemsContainer.addView(row.root)
            if (idx < queue.lastIndex) {
                addHairlineDivider(binding.queueItemsContainer)
            }
        }
    }

    override fun onDestroy() {
        fsControlsHideJob?.cancel()
        previewFsFadeJob?.cancel()
        if (::binding.isInitialized) {
            binding.phonePreviewPlayerView.player = null
            binding.phoneFullscreenPlayerView.player = null
        }
        super.onDestroy()
    }

    private fun enterPhoneFullscreen() {
        val state = CarCastController.state.value
        if (state.isCarConnected || state.mode != CarCastController.CastMode.VIDEO) return
        isPhoneFullscreen = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        binding.phoneFullscreenOverlay.visibility = View.VISIBLE
        binding.phoneFullscreenControls.visibility = View.VISIBLE
        scheduleHideFullscreenControls()
        updatePhonePreview(state)
    }

    private fun exitPhoneFullscreen() {
        if (!isPhoneFullscreen) return
        isPhoneFullscreen = false
        fsControlsHideJob?.cancel()
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
        binding.phoneFullscreenPlayerView.player = null
        binding.phoneFullscreenOverlay.visibility = View.GONE
        binding.phoneFullscreenControls.visibility = View.GONE
        updatePhonePreview(CarCastController.state.value)
    }

    private fun toggleFullscreenControls() {
        if (!isPhoneFullscreen) return
        val showNow = binding.phoneFullscreenControls.visibility != View.VISIBLE
        binding.phoneFullscreenControls.visibility = if (showNow) View.VISIBLE else View.GONE
        if (showNow) {
            scheduleHideFullscreenControls()
        } else {
            fsControlsHideJob?.cancel()
        }
    }

    private fun schedulePreviewFullscreenFade() {
        previewFsFadeJob?.cancel()
        if (!::binding.isInitialized) return
        binding.btnPhoneFullscreen.animate().cancel()
        binding.btnPhoneFullscreen.alpha = 1f
        previewFsFadeJob = lifecycleScope.launch {
            delay(10_000L)
            if (!isPhoneFullscreen && ::binding.isInitialized && binding.phonePreviewContainer.visibility == View.VISIBLE) {
                binding.btnPhoneFullscreen.animate().alpha(0.25f).setDuration(300L).start()
            }
        }
    }

    private fun scheduleHideFullscreenControls() {
        fsControlsHideJob?.cancel()
        fsControlsHideJob = lifecycleScope.launch {
            delay(3_000L)
            if (isPhoneFullscreen && ::binding.isInitialized) {
                binding.phoneFullscreenControls.visibility = View.GONE
            }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun applyPreviewStyle(
        pv: androidx.media3.ui.PlayerView,
        dimView: View,
        state: CarCastController.CastState
    ) {
        when (state.videoZoomMode) {
            AppSettings.VideoZoomMode.FIT -> {
                pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                pv.scaleX = 1f
                pv.scaleY = 1f
            }
            AppSettings.VideoZoomMode.BALANCED -> {
                pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                pv.scaleX = 1.18f
                pv.scaleY = 1.18f
            }
            AppSettings.VideoZoomMode.ZOOM -> {
                pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                pv.scaleX = 1f
                pv.scaleY = 1f
            }
            AppSettings.VideoZoomMode.STRETCH -> {
                pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                pv.scaleX = 1f
                pv.scaleY = 1f
            }
        }

        val percent = state.carBrightnessPercent
        if (percent >= 100) {
            dimView.visibility = View.GONE
            dimView.alpha = 0f
        } else {
            dimView.alpha = ((100 - percent).coerceIn(0, 100) / 100f) * 0.70f
            dimView.visibility = View.VISIBLE
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun updatePhonePreview(state: CarCastController.CastState) {
        if (!::binding.isInitialized) return
        val shouldShow = !state.isCarConnected && state.mode == CarCastController.CastMode.VIDEO
        if (!shouldShow) {
            if (isPhoneFullscreen) {
                exitPhoneFullscreen()
            }
            if (binding.phonePreviewPlayerView.player != null) {
                binding.phonePreviewPlayerView.player = null
            }
            if (binding.phoneFullscreenPlayerView.player != null) {
                binding.phoneFullscreenPlayerView.player = null
            }
            binding.phonePreviewContainer.visibility = View.GONE
            binding.phoneDimOverlay.visibility = View.GONE
            previewFsFadeJob?.cancel()
            return
        }

        binding.btnFsPlayPause.setIconResource(if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)

        if (isPhoneFullscreen) {
            if (binding.phonePreviewPlayerView.player != null) {
                binding.phonePreviewPlayerView.player = null
            }
            binding.phonePreviewContainer.visibility = View.GONE
            binding.phoneFullscreenOverlay.visibility = View.VISIBLE
            if (isActivityStarted) {
                val player = CarCastController.exoPlayer
                if (binding.phoneFullscreenPlayerView.player !== player) {
                    binding.phoneFullscreenPlayerView.player = player
                }
            }
            applyPreviewStyle(binding.phoneFullscreenPlayerView, binding.phoneFullscreenDimOverlay, state)
        } else {
            if (binding.phoneFullscreenPlayerView.player != null) {
                binding.phoneFullscreenPlayerView.player = null
            }
            binding.phoneFullscreenOverlay.visibility = View.GONE
            val wasHidden = binding.phonePreviewContainer.visibility != View.VISIBLE
            binding.phonePreviewContainer.visibility = View.VISIBLE
            if (wasHidden) {
                schedulePreviewFullscreenFade()
            }
            if (isActivityStarted) {
                val player = CarCastController.exoPlayer
                if (binding.phonePreviewPlayerView.player !== player) {
                    binding.phonePreviewPlayerView.player = player
                }
            }
            applyPreviewStyle(binding.phonePreviewPlayerView, binding.phoneDimOverlay, state)
        }
    }

    private fun startPositionUpdater() {
        lifecycleScope.launch {
            while (isActive) {
                delay(1000L)
                if (!isUserSeeking) {
                    CarCastController.refreshVideoPosition()
                }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    companion object {
        private const val CATEGORY_ALL = "__ALL__"
        private const val CATEGORY_FAV = "__FAV__"
    }
}
