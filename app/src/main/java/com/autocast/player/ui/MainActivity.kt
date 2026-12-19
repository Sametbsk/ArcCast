package com.autocast.player.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.autocast.player.R
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.core.CastIntentHelper
import com.autocast.player.core.UpdateChecker
import com.autocast.player.databinding.ActivityMainBinding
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
    private var selectedCategory: String = CATEGORY_ALL
    private var searchQuery: String = ""
    private var lastCategoryKeys: List<String> = emptyList()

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
    }

    override fun onResume() {
        super.onResume()
        updateBatteryStatusBadge()
    }

    private fun applySystemBarInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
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

        binding.switchAutoUpdate.isChecked = current.autoUpdateCheckEnabled
        binding.switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setAutoUpdateCheckEnabled(isChecked)
        }
        binding.btnCheckUpdates.setOnClickListener {
            checkForUpdates(manual = true)
        }

        val versionName = currentVersionName()
        binding.tvAppVersion.text = "ArcCast · v$versionName"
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
        val notes = release.releaseNotes.ifBlank { getString(R.string.dialog_update_no_notes) }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_update_title, release.tagName))
            .setMessage(notes)
            .setNegativeButton(R.string.btn_later, null)

        if (!release.apkDownloadUrl.isNullOrBlank()) {
            builder.setPositiveButton(R.string.btn_download_install) { _, _ ->
                startApkDownloadAndInstall(release)
            }
        } else {
            builder.setPositiveButton(R.string.btn_open_release_page) { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                }
            }
        }
        builder.show()
    }

    private fun startApkDownloadAndInstall(release: UpdateChecker.ReleaseInfo) {
        val container = createDialogContainer()
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        val progressLabel = TextView(this).apply {
            text = getString(R.string.dialog_downloading_progress, 0)
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        container.addView(progressBar)
        container.addView(progressLabel)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_downloading_update)
            .setView(container)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            try {
                val apkFile = UpdateChecker.downloadApk(this@MainActivity, release) { pct ->
                    if (pct < 0) {
                        progressBar.isIndeterminate = true
                    } else {
                        progressBar.isIndeterminate = false
                        progressBar.progress = pct
                        progressLabel.text = getString(R.string.dialog_downloading_progress, pct)
                    }
                }
                if (dialog.isShowing) dialog.dismiss()
                UpdateChecker.launchApkInstaller(this@MainActivity, apkFile)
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

    private fun setupControls() {
        binding.btnPickVideo.setOnClickListener {
            videoPickerLauncher.launch(arrayOf("video/*"))
        }

        binding.btnPasteCast.setOnClickListener {
            castFromClipboard()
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

        // Unified transport controls (adapts to channel zapping when isLiveStream == true)
        binding.btnBack10.setOnClickListener {
            val s = CarCastController.state.value
            when {
                s.isLiveStream -> CarCastController.switchLiveChannel(-1)
                s.mode == CarCastController.CastMode.VIDEO -> CarCastController.seekVideoBy(-10_000L)
                s.mode == CarCastController.CastMode.WEB ->
                    CarCastController.sendWebCommand(CarCastController.WebCommand.SeekBack)
            }
        }

        binding.btnFwd10.setOnClickListener {
            val s = CarCastController.state.value
            when {
                s.isLiveStream -> CarCastController.switchLiveChannel(1)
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

        // Audio, subtitle & quality controls
        binding.btnToggleMute.setOnClickListener {
            CarCastController.toggleMute()
        }

        binding.btnToggleCaptions.setOnClickListener {
            CarCastController.toggleCaptions()
        }

        binding.btnQuality.setOnClickListener {
            showQualityDialog()
        }

        binding.btnSkipAd.setOnClickListener {
            CarCastController.skipAd()
        }

        binding.btnReloadWeb.setOnClickListener {
            CarCastController.sendWebCommand(CarCastController.WebCommand.Reload)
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
        val hasChannels = TvChannelRepository.channels.value.isNotEmpty()
        val options = if (hasChannels) {
            arrayOf(
                getString(R.string.option_import_m3u_url),
                getString(R.string.option_import_m3u_file),
                getString(R.string.option_add_single_channel),
                getString(R.string.option_clear_all_channels)
            )
        } else {
            arrayOf(
                getString(R.string.option_import_m3u_url),
                getString(R.string.option_import_m3u_file),
                getString(R.string.option_add_single_channel)
            )
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_add_channel_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showImportM3uUrlDialog()
                    1 -> m3uPickerLauncher.launch(arrayOf("*/*"))
                    2 -> showAddSingleChannelDialog()
                    3 -> confirmClearAllChannels()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun confirmClearAllChannels() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_clear_all_title)
            .setMessage(R.string.dialog_clear_all_message)
            .setPositiveButton(R.string.btn_clear_all) { _, _ ->
                TvChannelRepository.clearAllChannels()
                selectedCategory = CATEGORY_ALL
                Toast.makeText(this, R.string.toast_all_channels_cleared, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showImportM3uUrlDialog() {
        val container = createDialogContainer()
        val urlInput = EditText(this).apply {
            hint = getString(R.string.dialog_m3u_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val replaceCheck = CheckBox(this).apply {
            text = getString(R.string.dialog_m3u_replace)
            isChecked = false
        }
        container.addView(urlInput)
        container.addView(replaceCheck)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.option_import_m3u_url)
            .setView(container)
            .setPositiveButton(R.string.btn_import) { _, _ ->
                val url = urlInput.text?.toString()?.trim().orEmpty()
                if (url.isEmpty()) {
                    Toast.makeText(this, R.string.toast_enter_m3u_url, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, R.string.toast_downloading_list, Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    try {
                        val count = TvChannelRepository.importFromM3uUrl(url, replaceCheck.isChecked)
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
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun importM3uFromUri(uri: Uri) {
        lifecycleScope.launch {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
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
        val container = createDialogContainer()
        val nameInput = EditText(this).apply {
            hint = getString(R.string.dialog_single_name_hint)
            setSingleLine(true)
        }
        val urlInput = EditText(this).apply {
            hint = getString(R.string.dialog_single_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val catInput = EditText(this).apply {
            hint = getString(R.string.dialog_single_cat_hint)
            setSingleLine(true)
        }
        container.addView(nameInput)
        container.addView(urlInput)
        container.addView(catInput)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.option_add_single_channel)
            .setView(container)
            .setPositiveButton(R.string.btn_add_channel) { _, _ ->
                val url = urlInput.text?.toString()?.trim().orEmpty()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(this, R.string.toast_enter_http_url, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val ch = TvChannelRepository.addChannel(
                    name = nameInput.text?.toString().orEmpty(),
                    streamUrl = url,
                    category = catInput.text?.toString().orEmpty()
                )
                Toast.makeText(
                    this,
                    getString(R.string.toast_channel_added, ch.name),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun confirmDeleteChannel(channel: TvChannel) {
        MaterialAlertDialogBuilder(this)
            .setTitle(channel.name)
            .setMessage(R.string.dialog_remove_channel_message)
            .setPositiveButton(R.string.btn_remove) { _, _ ->
                TvChannelRepository.removeChannel(channel.id)
                Toast.makeText(this, R.string.toast_channel_removed, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun createDialogContainer(): LinearLayout {
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (10 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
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

    private fun showQualityDialog() {
        val qualities = CarCastController.VideoQuality.entries
        val labels = qualities.map { qualityLabel(it) }.toTypedArray()
        val currentIdx = qualities.indexOf(CarCastController.state.value.preferredQuality).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_quality_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val selected = qualities[which]
                CarCastController.setPreferredQuality(selected)
                Toast.makeText(
                    this,
                    getString(R.string.toast_quality_selected, qualityLabel(selected)),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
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

                binding.activeMediaGroup.visibility = if (isIdle) View.GONE else View.VISIBLE
                binding.idleStateGroup.visibility = if (isIdle) View.VISIBLE else View.GONE
                binding.videoSeekContainer.visibility = if (!isIdle && !isLive) View.VISIBLE else View.GONE
                binding.btnReloadWeb.visibility = if (isWeb) View.VISIBLE else View.GONE
                binding.btnSkipAd.visibility = if (isWeb) View.VISIBLE else View.GONE

                if (isLive) {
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
                        isLive -> getString(R.string.nav_live_tv)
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

                if (state.captionsEnabled) {
                    binding.btnToggleCaptions.text = getString(R.string.btn_captions_on)
                    binding.btnToggleCaptions.backgroundTintList = ColorStateList.valueOf(colorConnectedBg)
                    binding.btnToggleCaptions.setTextColor(colorConnected)
                    binding.btnToggleCaptions.iconTint = ColorStateList.valueOf(colorConnected)
                } else {
                    binding.btnToggleCaptions.text = getString(R.string.btn_captions_off)
                    binding.btnToggleCaptions.backgroundTintList = ColorStateList.valueOf(colorPill)
                    binding.btnToggleCaptions.setTextColor(colorTextSecondary)
                    binding.btnToggleCaptions.iconTint = ColorStateList.valueOf(colorTextSecondary)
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

                binding.btnQuality.text =
                    "${getString(R.string.btn_quality_prefix)}: ${qualityLabel(state.preferredQuality)}"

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
            }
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
