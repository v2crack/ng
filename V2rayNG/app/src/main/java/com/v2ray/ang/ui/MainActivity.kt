package com.v2ray.ang.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.navigation.NavigationView
import com.google.android.material.tabs.TabLayoutMediator
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.SubscriptionUpdateListener
import com.v2ray.ang.AngApplication
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityMainBinding
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.fmt.AmneziaFmt
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.ByeDpiProbeRunner
import com.v2ray.ang.handler.ByeDpiSplitRouting
import com.v2ray.ang.handler.ByeDpiStrategyStore
import com.v2ray.ang.handler.GeoManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.V2RayServiceManager
import com.v2ray.ang.handler.WhoisManager
import com.v2ray.ang.ui.widget.PressFeedback
import com.v2ray.ang.util.BackgroundBlurHelper
import com.v2ray.ang.util.DynamicColorHelper
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.util.PanelBlurHelper
import com.v2ray.ang.util.UiButtonsManager
import com.v2ray.ang.util.Utils
import com.v2ray.ang.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : HelperBaseActivity(), NavigationView.OnNavigationItemSelectedListener, SubscriptionUpdateListener {
    private val binding by lazy {
        ActivityMainBinding.inflate(layoutInflater)
    }

    /**
     * The background/backdrop loading run. `applyCustomBackground()` is called from both onCreate
     * and onResume, and two overlapping runs used to rebuild and recycle the same backdrop bitmap
     * under each other's feet, which left the panels without a picture.
     */
    private var backgroundJob: Job? = null

    /**
     * Feeds frames from the playing background video into the panel blur.
     *
     * A job rather than a handler because frame capture and blurring are both suspendable work that
     * must stop the moment the background changes or the screen goes away.
     */
    private var liveVideoBlurJob: Job? = null

    /** Panels registered with [PanelBlurHelper] keep their original background themselves. */
    private var blurPanelsRegistered = false

    val mainViewModel: MainViewModel by viewModels()
    private lateinit var groupPagerAdapter: GroupPagerAdapter
    private var tabMediator: TabLayoutMediator? = null
    private var pendingByeDpi = false
    /** Whether the first page of the tab strip has been chosen, so later refreshes leave it alone. */
    private var initialPageApplied = false
    /** Group ids currently shown as tabs, so a change in the set can be detected on resume. */
    private var shownGroups: List<com.v2ray.ang.dto.GroupMapItem> = emptyList()
    private var shownPrimeId: String? = null
    private var splitBarAnimator: ValueAnimator? = null
    private var splitBarExpanded = false
    /** Pending "back to the real status" pass after a temporary line in the bottom bar. */
    private var bottomStatusJob: Job? = null
    /** Icon currently shown in the bottom bar, used to tell a state change from a progress tick. */
    private var statusIconRes: Int? = null
    /** Tint currently painted on that icon, so a colour animation starts where it is. */
    private var statusTint: Int? = null
    private var statusTintAnimator: ValueAnimator? = null
    private var connectionTransition = false

    private val requestVpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val isByeDpiRequest = pendingByeDpi
        pendingByeDpi = false
        if (it.resultCode == RESULT_OK) {
            if (isByeDpiRequest) startByeDpi() else startV2Ray()
        } else {
            mainViewModel.finishConnectionTransition()
            applyRunningState(isLoading = false, isRunning = mainViewModel.isRunning.value == true)
        }
    }
    private val requestActivityLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (SettingsChangeManager.consumeRestartService() && mainViewModel.isRunning.value == true) {
            restartV2Ray()
        }
        if (SettingsChangeManager.consumeSetupGroupTab()) {
            setupGroupTab()
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!MmkvManager.decodeSettingsBool(WelcomeActivity.DONE, false)) {
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            if (packageInfo.firstInstallTime == packageInfo.lastUpdateTime) {
                startActivity(Intent(this, WelcomeActivity::class.java))
                finish()
                return
            }
            // An upgrade is not a first launch: keep existing users' appearance untouched.
            MmkvManager.encodeSettings(WelcomeActivity.DONE, true)
        }
        pendingByeDpi = savedInstanceState?.getBoolean("pending_byedpi_permission") ?: false
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        AngApplication.addSubscriptionListener(this)
        setContentView(binding.root)
        setupToolbar(binding.toolbar, false, "v2crackNG")

        applyCustomBackground()
        applyAppColors()

        // setup viewpager and tablayout
        groupPagerAdapter = GroupPagerAdapter(
            this,
            emptyList(),
            storedByeDpiPageIndex(),
            includeByeDpi = android.os.Build.VERSION.SDK_INT >= 29
        )
        binding.viewPager.adapter = groupPagerAdapter


        binding.viewPager.isUserInputEnabled = true
        if (android.os.Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()) {
            binding.viewPager.setPageTransformer { page, position ->
                page.alpha = 1f - 0.22f * kotlin.math.abs(position).coerceAtMost(1f)
            }
        }
        binding.viewPager.registerOnPageChangeCallback(object : androidx.viewpager2.widget.ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateByeDpiChrome(groupPagerAdapter.isByeDpiPage(position))
                // The menu offers profile actions that do not apply to the ByeDPI page.
                invalidateOptionsMenu()
            }
        })

        // setup navigation drawer
        val toggle = ActionBarDrawerToggle(
            this, binding.drawerLayout, binding.toolbar, R.string.navigation_drawer_open, R.string.navigation_drawer_close
        )
        binding.drawerLayout.addDrawerListener(toggle)
        toggle.syncState()

        // Full-screen frosted layer behind the drawer: shown and faded with the drawer's slide,
        // instead of the region tracking that used to drift out of register while it opened.
        PanelBlurHelper.attachDrawerBlurView(binding.drawerBlurView)
        binding.drawerLayout.addDrawerListener(object : androidx.drawerlayout.widget.DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                PanelBlurHelper.setDrawerReveal(slideOffset)
            }

            override fun onDrawerClosed(drawerView: View) {
                PanelBlurHelper.setDrawerReveal(0f)
            }

            override fun onDrawerOpened(drawerView: View) {
                PanelBlurHelper.setDrawerReveal(1f)
            }
        })

        binding.navView.setNavigationItemSelectedListener(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        binding.connectButton.setOnClickListener { handleFabAction() }
        // The shock wave fires on press-down, not on click: reacting only on release would read as
        // lag, and the wave should already be travelling while the finger is still on the button.
        binding.connectButton.onPressed = { triggerShockWave() }
        setupConnectButtonPreview()
        binding.layoutTest.setOnClickListener { handleLayoutTestClick() }
        binding.byedpiSplitSwitch.setOnClickListener {
            val enabled = binding.byedpiSplitSwitch.isChecked
            if (!MmkvManager.encodeSettings(ByeDpiSplitRouting.ENABLED, enabled)) {
                refreshByeDpiSplitSwitch()
                toast(R.string.toast_failure)
                return@setOnClickListener
            }
            if (SettingsManager.isVpnMode() && mainViewModel.isRunning.value == true &&
                mainViewModel.runningEngine != "byedpi" && !V2RayServiceManager.isAwgProfileSelected()
            ) {
                restartV2Ray()
            }
        }
        binding.btnReloadSubscription.setOnClickListener { handleReloadSubscriptionClick() }
        binding.btnPingAll.setOnClickListener { handlePingAllClick() }

        // A run takes tens of seconds, so the bottom bar reports progress instead of leaving the
        // previous status text in place as if nothing were happening.
        lifecycleScope.launch {
            ByeDpiProbeRunner.state.collect { state ->
                if (state.running) {
                    refreshStatusForPage()
                } else if (state.host != null) {
                    showProbeOutcome(state)
                } else {
                    refreshStatusForPage()
                }
            }
        }

        // The quick-action pills get the same press treatment as the connect button: a ripple that
        // starts at the touch point, a scale dip and a haptic tick, plus the shock wave the connect
        // button already sends. Without it a tap on a pill only produced feedback after the action
        // had finished, which made a hit and a miss look identical.
        PressFeedback.attach(binding.btnReloadSubscription) { triggerShockWave(binding.btnReloadSubscription) }
        PressFeedback.attach(binding.btnPingAll) { triggerShockWave(binding.btnPingAll) }

        // Translucent, blurred panels (settings: "Включить блюр панелей").
        registerBlurPanels()

        // "Start on this subscription" is applied before the tabs are built, so the first frame already
        // shows the requested group instead of briefly showing the previous one.
        mainViewModel.applyDefaultSubscription()

        setupGroupTab()
        setupViewModel()
        mainViewModel.reloadServerList()

        // Advanced settings: refresh subscriptions / ping all profiles when the app opens.
        mainViewModel.runStartupAutomation()

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {
        }
    }

/**
     * Paints the main screen's chrome with the dynamic palette.
     *
     * The chrome follows the device theme, or the custom background picture when that is switched on
     * - which is the whole point of the feature: with a picture of your own, the panels take their
     * tint from it.
     *
     * Called after [applyCustomBackground], which reports whether a picture is showing, so the two
     * never fight over the same view. When the feature is off the palette is null and
     * `applyChrome` puts the theme's own colours back, which is what makes the setting take effect
     * on returning from the settings screen rather than on the next launch.
     */
    private fun applyAppColors() {
        DynamicColorHelper.applyChrome(
            this,
            DynamicColorHelper.panelPalette(this),
            // Panel backgrounds belong to the frosted-panel effect while it is on; it paints them
            // translucent so the blurred backdrop shows through.
            paintPanels = !PanelBlurHelper.isEnabled()
        )
    }

    /**
     * Paints the area behind the profile list.
     *
     * Single place that decides this colour: the picture, the dynamic palette and the static layout
     * default all went through this view, and they used to overwrite each other in whichever order
     * the background happened to finish loading.
     *
     * @param pictureVisible true while a custom background is actually showing, in which case the
     *        list must stay transparent for the picture to remain visible
     */
    private fun applyListBackground(pictureVisible: Boolean) {
        binding.viewPager.setBackgroundColor(
            if (pictureVisible) {
                android.graphics.Color.TRANSPARENT
            } else {
                DynamicColorHelper.backgroundColor(this, R.color.md_theme_background_real_other)
            }
        )
    }

    private fun applyCustomBackground() {
        val enabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)
        val path = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI)

        if (!enabled || path.isNullOrEmpty()) {
            binding.backgroundContainer.visibility = View.GONE
            binding.ivCustomBackground.setImageDrawable(null)
            binding.vvCustomBackground.stopPlayback()
            applyListBackground(pictureVisible = false)
            stopPanelBlur()
            return
        }

        binding.backgroundContainer.visibility = View.VISIBLE
        applyListBackground(pictureVisible = true)

        // Video: no pre-blurred file exists, so the panels are fed frames as it plays.
        val isVideo = path.startsWith("content://") &&
            contentResolver.getType(Uri.parse(path))?.startsWith("video") == true

        if (isVideo) {
            try {
                val uri = Uri.parse(path)
                binding.ivCustomBackground.visibility = View.GONE
                binding.ivCustomBackground.setImageDrawable(null)
                binding.vvCustomBackground.visibility = View.VISIBLE
                // Looping and the centerCrop transform are handled inside the view itself, so the
                // video fills the screen the same way a photo background does.
                binding.vvCustomBackground.setVideoUri(uri, loop = true)
                // A video cannot be pre-blurred into a file, so the panels get frames as they play.
                startLiveVideoBlur()
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to play background video", e)
                binding.backgroundContainer.visibility = View.GONE
                applyListBackground(pictureVisible = false)
                stopPanelBlur()
            }
            return
        }

        // A picture is taking over: stop feeding video frames to the panels.
        stopLiveVideoBlur()

        // Image: load pre-rendered blurred (or original) file off the main thread
        binding.vvCustomBackground.visibility = View.GONE
        binding.vvCustomBackground.stopPlayback()
        binding.ivCustomBackground.visibility = View.VISIBLE

        val blurLevel = MmkvManager.decodeSettingsInt(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR, 0)
        // Only one loading run at a time: this method is called from both onCreate and onResume, and
        // overlapping runs used to rebuild and recycle the same backdrop bitmap under each other.
        backgroundJob?.cancel()
        backgroundJob = lifecycleScope.launch {
            // The wallpaper blur and the panel blur are independent: the background honours the
            // "Размытие фона" setting exactly, while the panels get their own, much stronger blur
            // from their own source image.
            val displayPath = withContext(Dispatchers.IO) {
                BackgroundBlurHelper.ensureDisplayImage(this@MainActivity, blurLevel)
            }
            if (displayPath.isNullOrBlank()) {
                binding.backgroundContainer.visibility = View.GONE
                applyListBackground(pictureVisible = false)
                stopPanelBlur()
                return@launch
            }
            try {
                val file = File(displayPath)
                if (file.exists()) {
                    val bmp = withContext(Dispatchers.IO) {
                        BackgroundBlurHelper.decodeForDisplay(file)
                    }
                    binding.ivCustomBackground.setImageBitmap(bmp)
                } else {
                    // Legacy content URI fallback
                    binding.ivCustomBackground.setImageURI(Uri.parse(displayPath))
                }
                applyPanelBlur(displayPath)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to show custom background", e)
                binding.backgroundContainer.visibility = View.GONE
                applyListBackground(pictureVisible = false)
                stopPanelBlur()
            }
        }
    }

    /**
     * Keeps the panels frosted over a playing video background.
     *
     * A picture is pre-blurred once into a file; a video changes every frame, so instead of a file
     * the panels are fed fresh frames: the view is asked for the current frame, which is blurred and
     * handed to [PanelBlurHelper] on a background thread. The cadence is deliberately slow (a few
     * frames per second) - the panel blur is a soft wash, so a slowly updated copy is visually
     * identical, while the cost stays negligible and the video never stutters.
     */
    private fun startLiveVideoBlur() {
        if (!PanelBlurHelper.isEnabled()) {
            // Transparency alone does not need frames; keep the panels opaque-coloured.
            PanelBlurHelper.stop()
            return
        }
        liveVideoBlurJob?.cancel()
        liveVideoBlurJob = lifecycleScope.launch {
            // The panel layers have to be attached before frames can land in them. Unlike the photo
            // path there is no source file, so ensureBackdrop() is skipped and the first frame below
            // is what creates the backdrop.
            withContext(Dispatchers.Main) {
                PanelBlurHelper.start(
                    this@MainActivity,
                    binding.root,
                    binding.panelBlurView,
                    binding.backgroundContainer,
                    binding.ivCustomBackground,
                    binding.panelContentBlurView
                )
            }

            // The frame is captured at a fixed, deliberately small size. Reading a frame back from a
            // playing TextureView forces a GPU sync, which is what pulled the video down to a few
            // frames per second at panel resolution - a small capture keeps that cost marginal.
            val frameW = if (binding.vvCustomBackground.width > 0) {
                binding.vvCustomBackground.width
            } else {
                binding.root.width
            }
            val frameH = if (binding.vvCustomBackground.height > 0) {
                binding.vvCustomBackground.height
            } else {
                binding.root.height
            }
            if (frameW <= 0 || frameH <= 0) return@launch

            val ratio = PanelBlurHelper.LIVE_LONG_EDGE.toFloat() / max(frameW, frameH)
            val targetW = max(1, (frameW * ratio).roundToInt())
            val targetH = max(1, (frameH * ratio).roundToInt())
            val strength = PanelBlurHelper.blurStrength()

            while (isActive) {
                val frame = withContext(Dispatchers.Default) {
                    binding.vvCustomBackground.captureFrame(targetW, targetH)
                }
                if (frame != null) {
                    PanelBlurHelper.ensureBackdropFromFrame(
                        frame,
                        strength
                    )
                    // The helper owns its own copies, so this capture is ours to release now.
                    if (!frame.isRecycled) frame.recycle()
                }
                delay(PanelBlurHelper.LIVE_INTERVAL_MS)
            }
        }
    }

    /** Stops feeding video frames to the panels. */
    private fun stopLiveVideoBlur() {
        liveVideoBlurJob?.cancel()
        liveVideoBlurJob = null
    }

    /**
     * Turns the translucent, frosted panels on.
     *
     * The picture path: the background is a file, so the backdrop is built from it once.
     *
     * @param displayPath the picture actually being displayed, used when the sharp original is not
     *        available (legacy content URIs)
     */
    private suspend fun applyPanelBlur(displayPath: String) {
        if (!PanelBlurHelper.isEnabled()) {
            PanelBlurHelper.stop()
            return
        }
        // The background container must be measured before the wallpaper can be mapped onto it.
        // On a cold start the first onResume can run before the first layout pass; waiting here is
        // what prevents the panels from staying translucent forever with no backdrop behind them.
        val frame = binding.backgroundContainer
        var waited = 0L
        while (frame.width <= 0 || frame.height <= 0) {
            if (waited >= 2000L) {
                PanelBlurHelper.stop()
                return
            }
            delay(50L)
            waited += 50L
        }

        val backdropPath = wallpaperSourcePath() ?: displayPath
        // start() must run before ensureBackdrop(): the latter installs the finished bitmap into
        // the registered views, and before start() those references do not exist yet. The old order
        // made every fresh launch fail to prepare the backdrop and left the panels translucent with
        // the sharp wallpaper behind them.
        ensureBlurPanelsRegistered()
        PanelBlurHelper.start(
            this,
            binding.root,
            binding.panelBlurView,
            binding.backgroundContainer,
            binding.ivCustomBackground,
            binding.panelContentBlurView
        )
        val prepared = withContext(Dispatchers.IO) {
            PanelBlurHelper.ensureBackdrop(this@MainActivity, backdropPath)
        }
        if (!prepared) {
            // Nothing to reveal behind the panels: keep them opaque instead of showing holes.
            PanelBlurHelper.stop()
            return
        }
        // A drawer that was already open while the backdrop was being rebuilt must get the new
        // image immediately; onDrawerSlide will not fire again until the user touches it.
        binding.root.post {
            PanelBlurHelper.setDrawerReveal(
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) 1f else 0f
            )
        }
    }

    /** Turns the effect off and restores opaque panels. */
    private fun stopPanelBlur() {
        stopLiveVideoBlur()
        PanelBlurHelper.stop()
        binding.panelBlurView.release()
        binding.panelContentBlurView.release()
    }

    /**
     * Source image of the custom background, used to render the panel backdrop.
     * Returns null for video backgrounds, which stay sharp behind the panels.
     */
    private fun wallpaperSourcePath(): String? {
        val original = BackgroundBlurHelper.originalFile(this)
        if (original.exists() && original.length() > 0L) return original.absolutePath
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI)
        if (stored.isNullOrBlank() || stored.startsWith("content://")) return null
        return stored
    }

    /**
     * Debug helper: a long press on the connect button walks through its animation states
     * (idle → connecting → connected → idle). Only compiled into debug builds, so it cannot be
     * triggered in a release APK.
     */
    private fun setupConnectButtonPreview() {
        if (!BuildConfig.DEBUG) return
        binding.connectButton.setOnLongClickListener {
            when {
                binding.connectButton.isConnected -> binding.connectButton.showConnecting()
                else -> binding.connectButton.showConnected()
            }
            true
        }
    }

    /** Registers the chrome panels that should float over the blurred background. */
    private fun registerBlurPanels() {
        if (!PanelBlurHelper.isEnabled()) return
        ensureBlurPanelsRegistered()
    }

    /**
     * Adds the chrome views to the blur helper exactly once. Re-registering would save the already
     * translucent background as the "original" and restore the wrong colour later.
     */
    private fun ensureBlurPanelsRegistered() {
        if (blurPanelsRegistered) return
        PanelBlurHelper.registerPanelView(binding.toolbar)
        PanelBlurHelper.registerPanelView(binding.tabGroup)
        PanelBlurHelper.registerPanelView(binding.byedpiSplitBar)
        PanelBlurHelper.registerPanelView(binding.layoutTest)
        PanelBlurHelper.registerPanelView(binding.navView)
        blurPanelsRegistered = true
    }

    /**
     * Sends the shock wave out from the connect button.
     *
     * Two layers move together: the glass inside the panels clears up, and a ring of light sweeps
     * over the whole app. Both take their timing from `ShockWaveSpec`, so they stay in step even
     * though they are drawn by different views.
     *
     * Cheap and safe to call on every press: it only starts animators, and the panel layer is simply
     * skipped when the blur effect is off.
     *
     * [anchor] defaults to the connect button; the quick-action pills pass themselves so the wave
     * leaves from the chip that was actually touched.
     */
    private fun triggerShockWave(anchor: View = binding.connectButton) {
        PanelBlurHelper.triggerWave(anchor)

        val overlay = binding.shockWaveOverlay
        val buttonPos = IntArray(2)
        val overlayPos = IntArray(2)
        anchor.getLocationOnScreen(buttonPos)
        overlay.getLocationOnScreen(overlayPos)
        overlay.trigger(
            (buttonPos[0] - overlayPos[0]) + anchor.width / 2f,
            (buttonPos[1] - overlayPos[1]) + anchor.height / 2f
        )
    }

    private fun setupViewModel() {
        mainViewModel.updateTestResultAction.observe(this) { message ->
            val status = when (message.status) {
                // A finished check reuses the "connected" tick, so success looks the same in the
                // bar as it does after connecting; a failure gets its own warning triangle.
                MainViewModel.TestStatus.Success -> Status.Connected
                MainViewModel.TestStatus.Failure -> Status.Warning
                MainViewModel.TestStatus.Progress -> Status.Testing
            }
            if (!groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)) {
                val text = if (message.status == MainViewModel.TestStatus.Progress &&
                    mainViewModel.isTestingRealPing.value == true
                ) {
                    getString(R.string.profile_test_remaining, mainViewModel.realPingRemaining)
                } else {
                    message.text
                }
                renderStatus(status, text, animate = true)
            }
        }
        // A finished batch leaves its last progress line ("Проверка 0/0") in the bar; the bar goes
        // back to the connection status instead, which is what the user is actually looking at.
        mainViewModel.isTestingRealPing.observe(this) { testing ->
            if (testing) {
                refreshStatusForPage()
                return@observe
            }
            // Let the filled ring remain visible with the last progress message until the status resets.
            if (mainViewModel.realPingRemaining != 0) updateProfileTestProgress(Status.Pending)
            bottomStatusJob?.cancel()
            bottomStatusJob = lifecycleScope.launch {
                delay(STATUS_LINGER_MS)
                refreshStatusForPage()
            }
        }
        mainViewModel.isRunning.observe(this) { isRunning ->
            if (mainViewModel.connectionTransition.value == null) {
                applyRunningState(false, isRunning)
            }
        }
        mainViewModel.connectionTransition.observe(this) { transition ->
            if (transition != null) applyRunningState(true, mainViewModel.isRunning.value == true)
            else applyRunningState(false, mainViewModel.isRunning.value == true)
        }
        mainViewModel.connectionTimeout.observe(this) { stopping ->
            if (stopping != null) {
                val message = getString(if (stopping) R.string.connection_stop_timeout else R.string.connection_start_timeout)
                // Timeout means unknown, not a confirmed disconnect.
                renderStatus(Status.Testing, message)
                toast(message)
            }
        }
        // Batch geo lookups finish one by one; this is the "done" summary.
        mainViewModel.updateGeoDoneAction.observe(this) { (ok, failed) ->
            toast(getString(R.string.toast_geo_done, ok, failed))
        }
        mainViewModel.startListenBroadcast()
        mainViewModel.initAssets(assets)
    }

    private fun setupGroupTab() {
        val wasPrime = initialPageApplied && groupPagerAdapter.isPrimePage(binding.viewPager.currentItem)
        val previousGroupId = groupPagerAdapter.groupAt(binding.viewPager.currentItem)?.id
        val allGroups = mainViewModel.getSubscriptions(this)
        val primeId = allGroups.firstOrNull { group ->
            MmkvManager.decodeSubscription(group.id)?.url?.let(com.v2ray.ang.handler.PrimeSubscription::matches) == true
        }?.id
        // Keep the real Prime subscription in the same last slot as the promotional page.
        val groups = if (primeId == null) allGroups else allGroups.filter { it.id != primeId } + allGroups.first { it.id == primeId }
        val byeDpiIndex = if (primeId == null) storedByeDpiPageIndex() else storedByeDpiPageIndex().coerceAtMost(groups.size - 1)
        groupPagerAdapter.update(groups, byeDpiIndex, showPrimeAd = primeId == null)

        val showCount = MmkvManager.decodeSettingsBool(AppConfig.PREF_GROUP_COUNT_DISPLAY, false)

        tabMediator?.detach()
        tabMediator = TabLayoutMediator(binding.tabGroup, binding.viewPager) { tab, position ->
            if (groupPagerAdapter.isPrimePage(position)) {
                tab.text = getString(R.string.prime_tab)
                tab.tag = null
                return@TabLayoutMediator
            }
            if (groupPagerAdapter.isByeDpiPage(position)) {
                // Same "name (count)" rule as a subscription tab, counted in strategies.
                val count = try { com.v2ray.ang.handler.ByeDpiStrategyStore.count() } catch (_: Exception) { 0 }
                tab.text = if (showCount) "${getString(R.string.bye_dpi_title)} ($count)"
                else getString(R.string.bye_dpi_title)
                tab.tag = null
                tab.view.setOnLongClickListener { false }
                return@TabLayoutMediator
            }
            groupPagerAdapter.groupAt(position)?.let { group ->
                tab.text = if (showCount) {
                    val count = if (group.id.isEmpty()) {
                        MmkvManager.decodeAllServerList().size
                    } else {
                        MmkvManager.decodeServerList(group.id).size
                    }
                    "${group.remarks} ($count)"
                } else {
                    group.remarks
                }
                tab.tag = group.id

                // Long-press on a group tab opens that subscription's settings. The system group
                // ("all servers", no id) has nothing to edit, and the permanent groups are not
                // user-editable, so both are answered without leaving the screen.
                tab.view.setOnLongClickListener {
                    if (group.id.isEmpty()) {
                        return@setOnLongClickListener false
                    }
                    if (group.isPermanent) {
                        toast("No.")
                        return@setOnLongClickListener true
                    }
                    startActivity(
                        Intent(this@MainActivity, SubEditActivity::class.java)
                            .putExtra("subId", group.id)
                    )
                    true
                }
            }
        }.also { it.attach() }

        // The ByeDPI page is the target only on the first build of the strip; a later refresh (a
        // subscription update, for instance) must not yank the user off the page they are reading.
        val targetIndex = when {
            wasPrime -> primeId?.let(groupPagerAdapter::pageOfSubscription)?.takeIf { it >= 0 } ?: (groupPagerAdapter.itemCount - 1)
            previousGroupId != null && previousGroupId == shownPrimeId && primeId == null -> groupPagerAdapter.itemCount - 1
            !initialPageApplied && MmkvManager.decodeSettingsString(AppConfig.PREF_DEFAULT_SUBSCRIPTION_ID) ==
                AppConfig.PREF_VALUE_BYEDPI -> groupPagerAdapter.byeDpiIndex

            else -> groupPagerAdapter.pageOfSubscription(mainViewModel.subscriptionId)
                .takeIf { it >= 0 } ?: (groups.size - 1).coerceAtLeast(0)
        }
        initialPageApplied = true
        binding.viewPager.setCurrentItem(targetIndex, false)

        binding.tabGroup.isVisible = groupPagerAdapter.itemCount > 1
        shownGroups = allGroups
        shownPrimeId = primeId
        updateByeDpiChrome(groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem))
    }

    private fun refreshByeDpiSplitSwitch(
        onByeDpiPage: Boolean = groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem),
    ) {
        val expanded = android.os.Build.VERSION.SDK_INT >= 29 && onByeDpiPage &&
            runCatching { ByeDpiStrategyStore.count() > 0 }.getOrDefault(false)
        binding.byedpiSplitSwitch.isChecked = MmkvManager.decodeSettingsBool(ByeDpiSplitRouting.ENABLED)
        binding.byedpiSplitSwitch.isEnabled = expanded && !connectionTransition
        if (splitBarExpanded == expanded) return
        splitBarExpanded = expanded
        splitBarAnimator?.cancel()

        val bar = binding.byedpiSplitBar
        val fullHeight = resources.getDimensionPixelSize(R.dimen.view_height_dp64)
        val startHeight = if (bar.isVisible) bar.layoutParams.height.coerceIn(0, fullHeight) else 0
        val endHeight = if (expanded) fullHeight else 0
        fun applyHeight(height: Int) {
            bar.layoutParams = bar.layoutParams.apply { this.height = height }
            bar.alpha = height.toFloat() / fullHeight
            bar.isVisible = height > 0 || splitBarExpanded
        }
        if (startHeight == endHeight ||
            (android.os.Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled())
        ) {
            applyHeight(endHeight)
            return
        }
        applyHeight(startHeight)
        splitBarAnimator = ValueAnimator.ofInt(startHeight, endHeight).apply {
            duration = 280L
            interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { applyHeight(it.animatedValue as Int) }
            start()
        }
    }

    /**
     * Stored position of the ByeDPI page.
     *
     * Deliberately independent of the adapter: it is called while the adapter is being constructed,
     * so clamping to the current group count happens in [GroupPagerAdapter], which knows them.
     */
    private fun storedByeDpiPageIndex(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_BYEDPI_PAGE_INDEX, Int.MAX_VALUE)

    private fun updateByeDpiChrome(byeDpiPage: Boolean) {
        refreshByeDpiSplitSwitch(byeDpiPage)
        val primePage = groupPagerAdapter.isPrimePage(binding.viewPager.currentItem)
        binding.btnPingAll.isVisible = !primePage
        val reload = binding.btnReloadSubscription
        reload.animate().cancel()
        if (byeDpiPage || primePage) {
            reload.isClickable = false
            reload.isFocusable = false
            reload.animate().alpha(0f).translationY(-reload.resources.displayMetrics.density * 8)
                .setDuration(180).withEndAction { reload.visibility = View.GONE }.start()
        } else {
            reload.visibility = View.VISIBLE
            reload.isClickable = true
            reload.isFocusable = true
            reload.animate().alpha(1f).translationY(0f).setDuration(180).withEndAction(null).start()
        }
        setPingPillLabel(byeDpiPage)
        val canTest = !byeDpiPage && !primePage && mainViewModel.runningEngine != "byedpi" && mainViewModel.isRunning.value == true
        binding.layoutTest.isClickable = canTest
        binding.layoutTest.isFocusable = canTest
        refreshStatusForPage()
    }

    /**
     * Switches the quick-action pill between "profiles" and "strategies".
     *
     * The wording has to follow the page: the same tap measures ByeDPI strategies on this tab, so a
     * label promising profiles would be describing a different action. The change is cross-faded so
     * a swipe does not snap the text mid-gesture.
     */
    private fun setPingPillLabel(byeDpiPage: Boolean) {
        val label = binding.tvPingAll
        val wanted = getString(if (byeDpiPage) R.string.bye_dpi_ping_pill else R.string.title_real_ping_all_server)
        if (label.text.toString() == wanted) return
        label.animate().cancel()
        label.animate().alpha(0f).setDuration(120).withEndAction {
            // A fast double swipe can retarget the pill while the fade-out is still running, so the
            // text is re-decided here rather than captured from the call that started the animation.
            label.text = getString(
                if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)) R.string.bye_dpi_ping_pill
                else R.string.title_real_ping_all_server
            )
            label.animate().alpha(1f).setDuration(160).start()
        }.start()
    }

    /**
     * Chooses the bottom-bar text for the page currently shown.
     *
     * The ByeDPI progress text must not survive a swipe to another tab, and the other tabs must
     * not inherit it either, so both transitions go through one place.
     */
    private fun refreshStatusForPage(animate: Boolean = false) {
        if (connectionTransition) return
        val state = ByeDpiProbeRunner.state.value
        if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)) {
            when {
                state.running -> renderStatus(getString(R.string.bye_dpi_ping_running, state.done + 1, state.total))
                mainViewModel.isRunning.value == true -> renderStatus(Status.Connected, animate = animate)
                else -> renderStatus(Status.NotConnected, animate = animate)
            }
        } else if (mainViewModel.isTestingRealPing.value == true) {
            renderStatus(getString(R.string.profile_test_remaining, mainViewModel.realPingRemaining))
        } else {
            // Any subscription page: the ByeDPI progress text never belongs here.
            renderStatus(
                if (mainViewModel.isRunning.value == true) Status.Connected else Status.NotConnected,
                animate = animate
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pending_byedpi_permission", pendingByeDpi)
        super.onSaveInstanceState(outState)
    }

    private fun handleFabAction() {
        if (connectionTransition) return
        val byeDpiPage = groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)
        if (byeDpiPage && mainViewModel.isRunning.value != true) {
            val strategy = try { com.v2ray.ang.handler.ByeDpiStrategyStore.selected() } catch (_: Exception) { null }
            if (strategy == null) {
                toast(R.string.bye_dpi_empty)
                return
            }
            pendingByeDpi = true
            val permission = VpnService.prepare(this)
            if (permission == null) {
                pendingByeDpi = false
                startByeDpi()
            } else requestVpnPermission.launch(permission)
            return
        }
        if (mainViewModel.isRunning.value == true) {
            mainViewModel.beginConnectionTransition(stopping = true)
            V2RayServiceManager.stopVService(this)
        } else if (SettingsManager.isVpnMode()) {
            val intent = VpnService.prepare(this)
            if (intent == null) {
                startV2Ray()
            } else {
                requestVpnPermission.launch(intent)
            }
        } else {
            startV2Ray()
        }
    }

    private fun handleLayoutTestClick() {
        if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem) || mainViewModel.runningEngine == "byedpi") return
        if (mainViewModel.isRunning.value == true) {
            renderStatus(Status.Testing)
            mainViewModel.testCurrentServerRealPing()
        } else {
            // service not running: keep existing no-op (could show a message if desired)
        }
    }

    private fun startByeDpi() {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            toast(R.string.bye_dpi_unavailable)
            mainViewModel.finishConnectionTransition()
            return
        }
        val strategy = try { com.v2ray.ang.handler.ByeDpiStrategyStore.selected() } catch (_: Exception) { null }
        if (strategy == null) {
            toast(R.string.bye_dpi_empty)
            mainViewModel.finishConnectionTransition()
            applyRunningState(isLoading = false, isRunning = mainViewModel.isRunning.value == true)
            return
        }
        mainViewModel.beginConnectionTransition(stopping = false)
        try {
            val intent = Intent(this, com.v2ray.ang.service.ByeDpiVpnService::class.java)
                .setAction(com.v2ray.ang.service.ByeDpiVpnService.ACTION_START)
                .putStringArrayListExtra(com.v2ray.ang.service.ByeDpiVpnService.EXTRA_ARGUMENTS, ArrayList(strategy.arguments))
                .putExtra(com.v2ray.ang.service.ByeDpiVpnService.EXTRA_NAME, strategy.name)
            androidx.core.content.ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            com.v2ray.ang.util.LogUtil.e(AppConfig.TAG, "Unable to start ByeDPI", e)
            toast(R.string.toast_services_failure)
            mainViewModel.finishConnectionTransition()
            applyRunningState(isLoading = false, isRunning = mainViewModel.isRunning.value == true)
        }
    }

    private fun startV2Ray() {
        if (MmkvManager.getSelectServer().isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        mainViewModel.beginConnectionTransition(stopping = false)
        V2RayServiceManager.startVService(this)
    }

    fun restartV2Ray() {
        if (mainViewModel.isRunning.value == true && mainViewModel.runningEngine == "byedpi") {
            toast(R.string.bye_dpi_restart_unavailable)
            return
        }
        if (mainViewModel.isRunning.value == true) {
            MessageUtil.sendMsg2Service(this, AppConfig.MSG_STATE_RESTART, "")
        } else {
            startV2Ray()
        }
    }

    /**
     * Look of the bottom status bar: the icon and its tint. The label is resolved from the
     * status string resources, so one entry covers every locale.
     */
    private data class Status(
        @DrawableRes val icon: Int,
        @ColorRes val tint: Int,
        val dimIcon: Boolean = false
    ) {
        companion object {
            val Pending = Status(R.drawable.ic_check_update_24dp, R.color.colorWhite, dimIcon = true)
            val Testing = Status(R.drawable.ic_refresh_24dp, R.color.colorWhite)
            val Connected = Status(R.drawable.ic_connected_24dp, R.color.colorStatusConnected)
            val NotConnected = Status(R.drawable.ic_not_connected_24dp, R.color.colorStatusDisconnected)
            /** A check that ran but did not succeed: a yellow triangle, not a disconnect. */
            val Warning = Status(R.drawable.ic_warning_24dp, R.color.colorStatusWarning)
        }
    }

    /**
     * Renders the bottom status bar. Progress updates from the ping service arrive as text and
     * are shown as-is, which is why [textOverride] exists.
     */
    private fun renderStatus(status: Status, textOverride: String? = null, animate: Boolean = false) {
        val text = textOverride ?: when (status) {
            Status.Testing -> getString(R.string.connection_test_testing)
            Status.Connected -> getString(if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem) || mainViewModel.runningEngine == "byedpi") R.string.bye_dpi_connected_status else R.string.connection_connected)
            Status.NotConnected -> getString(R.string.connection_not_connected)
            else -> getString(R.string.connection_test_pending)
        }
        val tint = ContextCompat.getColor(this, status.tint)
        val iconAlpha = if (status.dimIcon) 0.45f else 1f
        // A different icon means a different state; a different text on the same icon is progress.
        val stateChanged = animate || statusIconRes != status.icon
        statusIconRes = status.icon

        fadeStatusText(text, stateChanged)
        updateProfileTestProgress(status)
        if (!binding.profileTestProgress.isVisible) {
            animateStatusIcon(status.icon, tint, iconAlpha, stateChanged)
        }
    }

    private fun updateProfileTestProgress(status: Status) {
        val byeDpi = ByeDpiProbeRunner.state.value
        val onByeDpi = groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)
        val total = when {
            status != Status.Testing || connectionTransition -> 0
            onByeDpi && byeDpi.running -> byeDpi.total
            !onByeDpi && mainViewModel.isTestingRealPing.value == true -> mainViewModel.realPingTotal
            else -> 0
        }
        val ring = binding.profileTestProgress
        val wasVisible = ring.isVisible
        ring.isVisible = total > 0
        binding.ivTestState.isVisible = total == 0
        if (total > 0) {
            val completed = if (onByeDpi) byeDpi.done else total - mainViewModel.realPingRemaining
            ring.max = total
            val progress = completed.coerceIn(0, total)
            ring.setProgressCompat(progress, wasVisible && progress in ring.progress until total)
        }
    }

    /**
     * Cross-fades the status line.
     *
     * Every change fades, including the progress counter: a bare number flipping from 7 to 6 reads
     * as a glitch, while a short fade makes the update legible. The fade is short enough that
     * results arriving a second apart never overlap.
     */
    private fun fadeStatusText(text: String, stateChanged: Boolean) {
        val view = binding.tvTestState
        if (view.text.toString() == text && view.alpha == 1f) return
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(STATUS_FADE_OUT_MS).withEndAction {
            // The line can change again while the fade is running; the final text is re-read rather
            // than captured, so the view never comes back showing a stale status.
            view.text = text
            view.animate().alpha(1f).setDuration(STATUS_FADE_IN_MS).start()
        }.start()
    }

    /**
     * Recolours the state icon and pulses it when the state changes.
     *
     * The tint is animated rather than assigned so the colour travels between green, red and amber
     * instead of snapping, and the short scale dip gives the change a beat the text alone cannot.
     */
    private fun animateStatusIcon(icon: Int, tint: Int, iconAlpha: Float, stateChanged: Boolean) {
        val view = binding.ivTestState
        view.alpha = iconAlpha
        // The drawable on screen is compared with the one the status wants, not with the previous
        // status value: an animated render can leave a warning triangle behind while the text has
        // already moved on, and that mismatch was visible during a run.
        if (view.tag != icon) {
            view.setImageResource(icon)
            view.tag = icon
        }
        if (!stateChanged) {
            // The colour still has to be correct even when it is not being animated.
            statusTintAnimator?.cancel()
            statusTint = tint
            view.imageTintList = ColorStateList.valueOf(tint)
            return
        }
        statusTintAnimator?.cancel()
        val from = statusTint ?: tint
        statusTint = tint
        statusTintAnimator = ValueAnimator.ofArgb(from, tint).apply {
            duration = STATUS_ICON_MS
            addUpdateListener { animation ->
                view.imageTintList = ColorStateList.valueOf(animation.animatedValue as Int)
            }
            start()
        }
        view.animate().cancel()
        view.scaleX = STATUS_ICON_DIP
        view.scaleY = STATUS_ICON_DIP
        view.alpha = iconAlpha
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(STATUS_ICON_MS)
            .setInterpolator(android.view.animation.OvershootInterpolator())
            .start()
    }

    private fun renderStatus(content: String?) {
        renderStatus(Status.Testing, content)
    }

    private fun applyRunningState(isLoading: Boolean, isRunning: Boolean) {
        connectionTransition = isLoading
        binding.byedpiSplitSwitch.isEnabled = splitBarExpanded && !isLoading
        if (isLoading) {
            binding.connectButton.showConnecting()
            renderStatus(Status.Testing)
            return
        }

        if (isRunning) {
            binding.connectButton.showConnected()
            binding.connectButton.contentDescription = getString(R.string.action_stop_service)
            refreshStatusForPage()
            val canTest = !groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem) && mainViewModel.runningEngine != "byedpi"
            binding.layoutTest.isClickable = canTest
            binding.layoutTest.isFocusable = canTest
        } else {
            binding.connectButton.showIdle()
            binding.connectButton.contentDescription = getString(R.string.tasker_start_service)
            refreshStatusForPage()
            binding.layoutTest.isClickable = false
            binding.layoutTest.isFocusable = false
        }
    }

    /**
     * Quick action: pulls every subscription again.
     */
    private fun handleReloadSubscriptionClick() {
        importConfigViaSub()
    }

    /**
     * Quick action: real-pings every profile of the current group.
     *
     * Deliberately identical to the "Проверить пинг профилей" menu entry - the pill is a shortcut
     * for it, so it must not impose extra conditions the menu item does not. It used to demand an
     * active connection, which made the same action behave two different ways depending on where it
     * was invoked from.
     */
    private fun handlePingAllClick() {
        if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)) {
            showByeDpiPingSites()
            return
        }
        if (AngConfigManager.isAmneziaGatewaySubscription(mainViewModel.subscriptionId)) {
            toast(R.string.toast_amnezia_no_ping)
            return
        }
        // The same quick action can stop a batch; a late native result cannot revive it.
        if (mainViewModel.isTestingRealPing.value == true) {
            mainViewModel.cancelRealPing()
            toast(android.R.string.cancel)
            return
        }
        val count = mainViewModel.serversCache.count()
        if (count == 0) {
            toast(R.string.title_file_chooser)
            return
        }
        toast(getString(R.string.connection_test_testing_count, count))
        mainViewModel.testAllRealPing()
    }

    /** Site presets carry a label and the host that is actually requested. */
    private data class ByeDpiSite(val label: String, val host: String)

    private fun showByeDpiPingSites() {
        val key = "byedpi.ping.custom_sites"
        val custom = MmkvManager.decodeSettingsStringSet(key)?.sorted().orEmpty()
        val sites = listOf(
            ByeDpiSite("YouTube", "youtube.com"),
            ByeDpiSite("Telegram", "telegram.org"),
            ByeDpiSite("Discord", "discord.com"),
            ByeDpiSite("Google", "google.com"),
            ByeDpiSite("Cloudflare", "cloudflare.com")
        ) + custom.map { ByeDpiSite(it, it) }
        val choices = sites.map { "${it.label} — ${it.host}" } + getString(R.string.bye_dpi_ping_add_site)
        AlertDialog.Builder(this).setTitle(R.string.bye_dpi_ping_choose_site)
            .setItems(choices.toTypedArray()) { _, index ->
                if (index == sites.size) {
                    val input = android.widget.EditText(this).apply {
                        hint = getString(R.string.bye_dpi_ping_site_hint)
                        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                        setSingleLine()
                    }
                    val dialog = AlertDialog.Builder(this).setTitle(R.string.bye_dpi_ping_add_site)
                        .setView(input).setNegativeButton(android.R.string.cancel) { _, _ -> showByeDpiPingSites() }
                        .setPositiveButton(android.R.string.ok, null).create()
                    dialog.setOnShowListener {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            val host = try { java.net.IDN.toASCII(input.text.toString().trim().lowercase(java.util.Locale.ROOT)) } catch (_: IllegalArgumentException) { "" }
                            val valid = host.length in 1..253 && host.contains('.') && host.split('.').all {
                                it.length in 1..63 && it.first().isLetterOrDigit() && it.last().isLetterOrDigit() && it.all { c -> c.isLetterOrDigit() || c == '-' }
                            }
                            if (!valid) input.error = getString(R.string.bye_dpi_ping_invalid_site)
                            else {
                                val updated = (custom + host).toMutableSet()
                                MmkvManager.encodeSettings(key, updated)
                                dialog.dismiss()
                                showByeDpiPingSites()
                            }
                        }
                    }
                    dialog.show()
                } else startByeDpiProbe(sites[index].host)
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    /**
     * Runs every saved strategy against one site inside a dedicated probe process.
     *
     * Numbers are only published for connections that survived a real TLS handshake through that
     * strategy, so a failure to reach the site is reported per strategy instead of being averaged
     * away or shown as a plausible-looking latency.
     */
    private fun startByeDpiProbe(host: String) {
        if (ByeDpiProbeRunner.isRunning()) return
        val strategies = try { com.v2ray.ang.handler.ByeDpiStrategyStore.list() } catch (_: Exception) { emptyList() }
        if (strategies.isEmpty()) {
            toast(R.string.bye_dpi_ping_no_strategies)
            return
        }
        val manager = getSystemService(android.net.ConnectivityManager::class.java)
        val online = try {
            manager?.activeNetwork?.let {
                manager.getNetworkCapabilities(it)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        } catch (_: Exception) {
            false
        }
        if (!online) {
            toast(R.string.bye_dpi_ping_need_network)
            return
        }
        ByeDpiProbeRunner.reset()
        lifecycleScope.launch {
            ByeDpiProbeRunner.run(this@MainActivity, host, strategies)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshByeDpiSplitSwitch()
        // Picks up changes to the transparency / blur preferences made in settings.
        PanelBlurHelper.refreshAppearance()
        // Buttons/menu items are managed in settings; apply the new selection without a restart.
        invalidateOptionsMenu()
        supportFragmentManager.fragments.forEach { fragment ->
            (fragment as? GroupServerFragment)?.onButtonsChanged()
        }
        PanelBlurHelper.setDrawerReveal(
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) 1f else 0f
        )
        // With the frosted drawer layer visible, the stock black scrim would only darken it.
        binding.drawerLayout.setScrimColor(
            if (PanelBlurHelper.isEnabled()) android.graphics.Color.TRANSPARENT else 0x99000000.toInt()
        )
        // Background first, then the chrome: the background decides whether a picture is showing and
        // the palette has to reflect that.
        applyCustomBackground()
        applyAppColors()
        // ViewPager2 restores its position without dispatching onPageSelected, so a process that
        // died on the ByeDPI tab came back with the subscription-only chrome: the "update
        // subscription" pill reappeared over a page it cannot update, and the ping pill kept the
        // profile wording. Re-applying the state here covers that restore; the posted pass covers
        // the same restore when it lands after this callback rather than before it.
        refreshByeDpiChrome()
        binding.viewPager.post { if (!isFinishing) refreshByeDpiChrome() }
        // Profiles can be added or removed from several places (manual entry, clipboard, QR, file,
        // an external link, or deleting the last one). Whatever the path, the strip of tabs must end
        // up matching the groups that actually exist - including the "Default" tab appearing with
        // the first ungrouped profile and disappearing with the last one.
        rebuildTabsIfGroupsChanged()
    }

    /**
     * Reports how a strategy run ended, in the bottom bar, then restores the connection status.
     *
     * A card is narrow, so a reason like a refused VPN was cut off there; the bar is the one place
     * with room for it. The line is temporary: leaving "проверка" text in the bar after the run
     * makes a finished check look like it is still going.
     */
    private fun showProbeOutcome(state: ByeDpiProbeRunner.State) {
        val total = state.results.size
        val passed = state.results.values.count { it is com.v2ray.ang.service.ByeDpiProbeResult.Latency }
        val reason = state.results.values.filterIsInstance<com.v2ray.ang.service.ByeDpiProbeResult.Failure>()
            .firstOrNull()?.code
        val text = if (passed == 0 && reason != null) {
            // Nothing worked, so the reason matters more than the tally.
            probeFailureText(reason)
        } else {
            getString(R.string.bye_dpi_ping_done, passed, total)
        }
        // The tally is reported with the icon of the outcome, not the running spinner: "Готово"
        // under a spinner looked like the check was still going, and it also made the switch from
        // "Проверка N из M" a pure text swap with nothing to animate. A run where nothing worked is
        // a warning - the check itself completed, it is the connection that failed.
        renderStatus(if (passed > 0) Status.Connected else Status.Warning, text, animate = true)
        bottomStatusJob?.cancel()
        bottomStatusJob = lifecycleScope.launch {
            delay(STATUS_LINGER_MS)
            // Only the bar goes back to the connection status; the per-strategy results stay on the
            // cards until the next run, because they are the answer the user asked for.
            refreshStatusForPage(animate = true)
        }
    }

    /** Short wording for a probe failure, shared with the cards. */
    private fun probeFailureText(code: String): String = getString(
        when (code) {
            "timeout" -> R.string.bye_dpi_ping_fail_timeout
            "tls" -> R.string.bye_dpi_ping_fail_tls
            "socks" -> R.string.bye_dpi_ping_fail_socks
            "domain" -> R.string.bye_dpi_ping_fail_domain
            "list" -> R.string.bye_dpi_ping_fail_list
            "host" -> R.string.bye_dpi_ping_fail_host
            "start" -> R.string.bye_dpi_ping_fail_start
            "vpn" -> R.string.bye_dpi_ping_fail_vpn
            "busy" -> R.string.bye_dpi_ping_fail_busy
            "unavailable" -> R.string.bye_dpi_ping_fail_unavailable
            else -> R.string.bye_dpi_ping_fail_internal
        }
    )

    /** Rebuilds the tab strip when the set of groups changed while this screen was away. */
    private fun rebuildTabsIfGroupsChanged() {
        val groups = mainViewModel.getSubscriptions(this)
        val primeId = groups.firstOrNull { group ->
            MmkvManager.decodeSubscription(group.id)?.url?.let(com.v2ray.ang.handler.PrimeSubscription::matches) == true
        }?.id
        if (groups != shownGroups || primeId != shownPrimeId) setupGroupTab()
    }

    /** Rebuilds the tab strip now, e.g. right after the last profile of a group was deleted. */
    fun rebuildGroupTabs() {
        setupGroupTab()
    }

    /** Re-applies the page-dependent chrome and the ByeDPI tab title. */
    private fun refreshByeDpiChrome() {
        updateByeDpiChrome(groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem))
        refreshByeDpiTabTitle()
    }

    /**
     * Explains what ByeDPI does on this device.
     *
     * Lives in the toolbar, not in the strategy list: the list is scrolled away while reading, and
     * the explanation is most useful exactly when the empty space above the cards is visible.
     */
    private fun showByeDpiInfo() {
        AlertDialog.Builder(this)
            .setTitle(R.string.bye_dpi_title)
            .setMessage(R.string.bye_dpi_info_text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Redraws the ByeDPI tab title, whose count changes whenever a strategy is saved or deleted.
     *
     * The page cannot rebuild the whole strip for that: it would recreate every tab (and every
     * fragment behind them) just to change one number.
     */
    fun refreshByeDpiTabTitle() {
        refreshByeDpiSplitSwitch()
        val index = groupPagerAdapter.byeDpiIndex
        val tab = binding.tabGroup.getTabAt(index) ?: return
        val count = try { com.v2ray.ang.handler.ByeDpiStrategyStore.count() } catch (_: Exception) { 0 }
        tab.text = if (MmkvManager.decodeSettingsBool(AppConfig.PREF_GROUP_COUNT_DISPLAY, false)) {
            "${getString(R.string.bye_dpi_title)} ($count)"
        } else {
            getString(R.string.bye_dpi_title)
        }
    }

    override fun onPause() {
        super.onPause()
        // A background video must not keep decoding (and feeding frames to the blur) while the
        // screen is not in front: it would burn battery invisibly and keep a decoder alive.
        binding.vvCustomBackground.stopPlayback()
        stopLiveVideoBlur()
    }

    /**
     * Tells the group tabs that the window is finally on screen.
     *
     * This is the earliest moment a frame can actually be seen: on a cold start the views are
     * measured, laid out and drawn while the window is still being composed, so an entrance
     * animation started earlier would finish before the first visible frame and the rows would
     * simply appear. `onWindowFocusChanged` fires once the window is really shown.
     *
     * Delivered on every focus gain, not just the first one: a tab that was created while another
     * activity (settings, for example) covered this one has never seen the window focused, and it
     * still needs its pass. The fragments' entry point is guarded and the adapter's pass is
     * idempotent, so repeat deliveries cost nothing.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        supportFragmentManager.fragments.forEach { fragment ->
            (fragment as? GroupServerFragment)?.onWindowReady()
        }
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        applyMenuVisibility(menu)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        applyMenuVisibility(menu)
        val searchItem = menu.findItem(R.id.search_view)
        if (searchItem != null) {
            val searchView = searchItem.actionView as SearchView
            searchView.queryHint = getString(R.string.search_hint)
            searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String?): Boolean = false

                override fun onQueryTextChange(newText: String?): Boolean {
                    mainViewModel.filterConfig(newText.orEmpty())
                    return false
                }
            })

            searchView.setOnCloseListener {
                mainViewModel.filterConfig("")
                false
            }
        }
        return super.onCreateOptionsMenu(menu)
    }

    /**
     * Shows and hides the three-dot menu entries according to the "Управление кнопками" setting.
     *
     * On the ByeDPI page the profile-only entries are hidden outright. ByeDPI stores strategies, not
     * servers, so offering "add profile", "delete all", "ping all profiles" or "resolve IP" there
     * would target a subscription the user is not looking at - the one way a VPN profile could look
     * like it belongs to ByeDPI.
     */
    private fun applyMenuVisibility(menu: Menu) {
        val enabled = UiButtonsManager.menuItems()
        val onByeDpiPage = groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)
        val onPrimePage = groupPagerAdapter.isPrimePage(binding.viewPager.currentItem)
        fun set(id: Int, key: String) {
            menu.findItem(id)?.isVisible = !onByeDpiPage && !onPrimePage && enabled.contains(key)
        }
        set(R.id.search_view, AppConfig.MENU_ITEM_SEARCH)
        set(R.id.add_config, AppConfig.MENU_ITEM_ADD)
        set(R.id.service_restart, AppConfig.MENU_ITEM_SERVICE_RESTART)
        set(R.id.del_all_config, AppConfig.MENU_ITEM_DEL_ALL)
        set(R.id.del_duplicate_config, AppConfig.MENU_ITEM_DEL_DUPLICATE)
        set(R.id.del_invalid_config, AppConfig.MENU_ITEM_DEL_INVALID)
        set(R.id.export_all, AppConfig.MENU_ITEM_EXPORT_ALL)
        set(R.id.real_ping_all, AppConfig.MENU_ITEM_REAL_PING_ALL)
        set(R.id.real_ping_all_x5, AppConfig.MENU_ITEM_REAL_PING_X5)
        set(R.id.real_ping_all_x10, AppConfig.MENU_ITEM_REAL_PING_X10)
        set(R.id.real_ping_all_x30, AppConfig.MENU_ITEM_REAL_PING_X30)
        set(R.id.sort_by_test_results, AppConfig.MENU_ITEM_SORT_RESULTS)
        set(R.id.locate_selected_config, AppConfig.MENU_ITEM_LOCATE)
        set(R.id.sub_update, AppConfig.MENU_ITEM_SUB_UPDATE)
        set(R.id.check_locations, AppConfig.MENU_ITEM_CHECK_LOCATIONS)
        set(R.id.resolve_ip, AppConfig.MENU_ITEM_RESOLVE_IP)
        set(R.id.multi_whois, AppConfig.MENU_ITEM_MULTI_WHOIS)
        // The reverse of the rest: the ByeDPI page hides the profile actions and shows this one.
        menu.findItem(R.id.bye_dpi_info)?.isVisible = onByeDpiPage
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        R.id.bye_dpi_info -> {
            showByeDpiInfo()
            true
        }

        R.id.import_qrcode -> {
            importQRcode()
            true
        }

        R.id.import_clipboard -> {
            importClipboard()
            true
        }

        R.id.import_local -> {
            importConfigLocal()
            true
        }

        R.id.import_manually_policy_group -> {
            importManually(EConfigType.POLICYGROUP.value)
            true
        }

        R.id.import_manually_vmess -> {
            importManually(EConfigType.VMESS.value)
            true
        }

        R.id.import_manually_vless -> {
            importManually(EConfigType.VLESS.value)
            true
        }

        R.id.import_manually_ss -> {
            importManually(EConfigType.SHADOWSOCKS.value)
            true
        }

        R.id.import_manually_socks -> {
            importManually(EConfigType.SOCKS.value)
            true
        }

        R.id.import_manually_http -> {
            importManually(EConfigType.HTTP.value)
            true
        }

        R.id.import_manually_trojan -> {
            importManually(EConfigType.TROJAN.value)
            true
        }

        R.id.import_manually_wireguard -> {
            importManually(EConfigType.WIREGUARD.value)
            true
        }

        R.id.import_manually_hysteria2 -> {
            importManually(EConfigType.HYSTERIA2.value)
            true
        }

        R.id.import_manually_amneziawg -> {
            importManually(EConfigType.AMNEZIAWG.value)
            true
        }

        R.id.import_amnezia_subscription -> {
            importAmneziaSubscription()
            true
        }

        R.id.import_manually_warp -> {
            importManually(EConfigType.WARP.value)
            true
        }

        R.id.export_all -> {
            exportAll()
            true
        }

        // R.id.ping_all -> {
        //    toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
        //    mainViewModel.testAllTcping()
        //    true
        // }

        R.id.real_ping_all -> {
            handlePingAllClick()
            true
        }

        R.id.real_ping_all_x5 -> {
            repeatRealPing(5)
            true
        }
        R.id.real_ping_all_x10 -> {
            repeatRealPing(10)
            true
        }
        R.id.real_ping_all_x30 -> {
            repeatRealPing(30)
            true
        }

        R.id.service_restart -> {
            restartV2Ray()
            true
        }

        R.id.del_all_config -> {
            delAllConfig()
            true
        }

        R.id.del_duplicate_config -> {
            delDuplicateConfig()
            true
        }

        R.id.del_invalid_config -> {
            delInvalidConfig()
            true
        }

        R.id.sort_by_test_results -> {
            sortByTestResults()
            true
        }

        R.id.sub_update -> {
            importConfigViaSub()
            true
        }

        R.id.locate_selected_config -> {
            locateSelectedServer()
            true
        }

        R.id.check_locations -> {
            checkLocations()
            true
        }

        R.id.resolve_ip -> {
            resolveServerIps()
            true
        }

        R.id.multi_whois -> {
            multiWhois()
            true
        }

        // R.id.format_with_emoji -> {
        //     formatAllProfilesWithEmoji()
        //     true
        //  }

        else -> super.onOptionsItemSelected(item)
    }

    /**
     * Target for every profile the user adds by hand.
     *
     * A profile is never a part of a subscription: a subscription is replaced wholesale on refresh,
     * so a hand-made profile stored inside one would silently disappear. Everything the user creates
     * therefore goes to "Default", which exists exactly as long as such profiles do.
     */
    private fun profileImportTarget(): String = AppConfig.DEFAULT_SUBSCRIPTION_ID

    private fun importManually(createConfigType: Int) {
        if (createConfigType == EConfigType.POLICYGROUP.value) {
            startActivity(
                Intent()
                    .putExtra("subscriptionId", profileImportTarget())
                    .setClass(this, ServerGroupActivity::class.java)
            )
        } else {
            startActivity(
                Intent()
                    .putExtra("createConfigType", createConfigType)
                    .putExtra("subscriptionId", profileImportTarget())
                    .setClass(this, ServerActivity::class.java)
            )
        }
    }

    /**
     * Imports an Amnezia subscription: a `vpn://` key or an HTTP(S) URL whose
     * body contains Amnezia keys.
     */
    private fun importAmneziaSubscription() {
        val input = EditText(this).apply {
            hint = getString(R.string.menu_item_import_amnezia_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 10
            setPadding(48, 24, 48, 24)
            try {
                val clipboard = Utils.getClipboard(this@MainActivity)
                if (AmneziaFmt.isVpnKey(clipboard)) setText(clipboard)
            } catch (_: Exception) {
                // Clipboard is optional.
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.menu_item_import_amnezia_key)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) importBatchConfig(text)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * import config from qrcode
     */
    private fun importQRcode(): Boolean {
        launchQRCodeScanner { scanResult ->
            if (scanResult != null) {
                importBatchConfig(scanResult)
            }
        }
        return true
    }

    /**
     * import config from clipboard
     */
    private fun importClipboard()
            : Boolean {
        try {
            val clipboard = Utils.getClipboard(this)
            importBatchConfig(clipboard)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from clipboard", e)
            return false
        }
        return true
    }

    private fun repeatRealPing(times: Int) {
        if (groupPagerAdapter.isByeDpiPage(binding.viewPager.currentItem)) {
            showByeDpiPingSites()
            return
        }
        toast(getString(R.string.connection_test_testing_count, mainViewModel.serversCache.count()))
        lifecycleScope.launch {
            repeat(times) {
                mainViewModel.testAllRealPing()
                // testAllRealPing is asynchronous and cancels the previous
                // batch, so wait for this one to finish before starting the next.
                var waitedMs = 0
                while (mainViewModel.isTestingRealPing.value == true && waitedMs < 60_000) {
                    delay(200)
                    waitedMs += 200
                }
                if (mainViewModel.isTestingRealPing.value == true) {
                    // Do not pile up runs that would cancel each other.
                    return@launch
                }
            }
        }
    }

    private fun importBatchConfig(server: String?) {
        showLoading()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Profiles land in "Default"; a subscription link in the same text still creates its
                // own subscription, which is what parseBatchSubscription does regardless of this id.
                val (count, countSub) = AngConfigManager.importBatchConfig(server, profileImportTarget(), true)
                delay(500L)
                withContext(Dispatchers.Main) {
                    when {
                        count > 0 || countSub > 0 -> {
                            if (count > 0) {
                                toast(getString(R.string.title_import_config_count, count))
                                mainViewModel.reloadServerList()
                            } else {
                                toast(R.string.import_subscription_success)
                            }
                            if (countSub > 0) setupGroupTab()
                        }

                        else -> {
                            if (AmneziaFmt.isPremiumKey(server)) {
                                toast(R.string.toast_amnezia_premium_key)
                            } else {
                                toastError(R.string.toast_failure)
                            }
                        }
                    }
                    hideLoading()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    toastError(R.string.toast_failure)
                    hideLoading()
                }
                LogUtil.e(AppConfig.TAG, "Failed to import batch config", e)
            }
        }
    }

    /**
     * import config from local config file
     */
    private fun importConfigLocal(): Boolean {
        try {
            showFileChooser()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from local file", e)
            return false
        }
        return true
    }


    /**
     * import config from sub
     */
    fun importConfigViaSub(): Boolean {
        SubscriptionUpdateDialog.show(this, { cancellation ->
            mainViewModel.updateConfigViaSubAll(cancellation)
        }, onCancelled = { mainViewModel.reloadServerList() }) { result ->
            if (result.successCount + result.failureCount + result.skipCount == 0) {
                toast(R.string.title_update_subscription_no_subscription)
            } else if (result.successCount > 0 && result.failureCount + result.skipCount == 0) {
                toast(getString(R.string.title_update_config_count, result.configCount))
            } else {
                toast(getString(R.string.title_update_subscription_result,
                    result.configCount, result.successCount, result.failureCount, result.skipCount))
            }
            if (result.configCount > 0) mainViewModel.reloadServerList()
        }
        return true
    }

    private fun exportAll() {
        // Fake export for permanent/community groups: flash an image briefly, no clipboard export
        val currentSub = MmkvManager.decodeSubscription(mainViewModel.subscriptionId)
        if (currentSub?.isPermanent == true) {
            val root = binding.root as? android.view.ViewGroup ?: return
            val overlay = android.widget.ImageView(this).apply {
                setImageResource(R.drawable.nav_header_bg)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                layoutParams = android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(overlay)
            lifecycleScope.launch {
                delay(10L)
                root.removeView(overlay)
            }
            return
        }

        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val ret = mainViewModel.exportAllServer()
            launch(Dispatchers.Main) {
                if (ret > 0)
                    toast(getString(R.string.title_export_config_count, ret))
                else
                    toastError(R.string.toast_failure)
                hideLoading()
            }
        }
    }

    private fun delAllConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeAllServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                //do noting
            }
            .show()
    }

    private fun delDuplicateConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeDuplicateServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_duplicate_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                //do noting
            }
            .show()
    }

    private fun delInvalidConfig() {
        AlertDialog.Builder(this).setMessage(R.string.del_invalid_config_comfirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ret = mainViewModel.removeInvalidServer()
                    launch(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        toast(getString(R.string.title_del_config_count, ret))
                        hideLoading()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                //do noting
            }
            .show()
    }

    private fun sortByTestResults() {
        showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            mainViewModel.sortByTestResults()
            launch(Dispatchers.Main) {
                mainViewModel.reloadServerList()
                hideLoading()
            }
        }
    }

    /**
     * "Проверить локации": resolves the country of every visible profile's server through the
     * configured geo API; the rows show the flag + two-letter code left of the ping.
     */
    private fun checkLocations() {
        val count = mainViewModel.checkAllLocations()
        if (count == 0) {
            toast(R.string.toast_no_profiles)
            return
        }
        if (GeoManager.isClientOnlyApi()) {
            toast(R.string.toast_geo_api_client_only)
        }
        toast(getString(R.string.toast_checking_locations, count))
    }

    /** Резолвит домены всех конфигов и подставляет IP прямо в конфиг. */
    private fun resolveServerIps() {
        AlertDialog.Builder(this)
            .setTitle(R.string.title_resolve_ip)
            .setMessage(R.string.message_resolve_ip)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                showLoading()
                lifecycleScope.launch {
                    val replaced = mainViewModel.resolveAllServerIps()
                    withContext(Dispatchers.Main) {
                        mainViewModel.reloadServerList()
                        hideLoading()
                        if (replaced == 0) {
                            toast(R.string.toast_no_domains)
                        } else {
                            toast(getString(R.string.toast_resolve_ip_done, replaced))
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Мульти-whois: whois по всем видимым конфигам с показом сводки. */
    private fun multiWhois() {
        if (mainViewModel.profileCount() == 0) {
            toast(R.string.toast_no_profiles)
            return
        }
        showLoading()
        lifecycleScope.launch {
            val results = mainViewModel.whoisAll()
            withContext(Dispatchers.Main) {
                hideLoading()
                if (results.isEmpty()) {
                    toast(R.string.toast_failure)
                } else {
                    showMultiWhoisResults(results)
                }
            }
        }
    }

    /** Summary list of the multi-whois batch; a tap opens the full cached text. */
    private fun showMultiWhoisResults(results: List<Triple<String, String, WhoisManager.WhoisResult>>) {
        val sorted = results.sortedBy { it.second.lowercase() }
        val items = sorted.map { (_, remarks, result) ->
            val summary = WhoisManager.summarize(result.text).ifBlank { result.query }
            "$remarks\n${result.query} · $summary"
        }
        val queryByIndex = sorted.map { it.third.query }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.title_multi_whois_done, results.size))
            .setItems(items.toTypedArray()) { _, which ->
                val cached = WhoisManager.getCached(queryByIndex[which])
                if (cached != null) {
                    showWhoisText(cached)
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Full whois text dialog (monospace, scrollable), shared with the per-profile button. */
    private fun showWhoisText(result: WhoisManager.WhoisResult) {
        val scroll = android.widget.ScrollView(this)
        val text = android.widget.TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(32, 24, 32, 24)
            setTextIsSelectable(true)
            this.text = result.text
        }
        scroll.addView(text)
        AlertDialog.Builder(this)
            .setTitle("whois ${result.query}" + if (result.fromCache) "  ·  ${getString(R.string.toast_whois_cached)}" else "")
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * show file chooser
     */
    private fun showFileChooser() {
        launchFileChooser { uri ->
            if (uri == null) {
                return@launchFileChooser
            }

            readContentFromUri(uri)
        }
    }

    /**
     * read content from uri
     */
    private fun readContentFromUri(uri: Uri) {
        try {
            contentResolver.openInputStream(uri).use { input ->
                importBatchConfig(input?.bufferedReader()?.readText())
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
        }
    }

    /**
     * Locates and scrolls to the currently selected server.
     * If the selected server is in a different group, automatically switches to that group first.
     */
    private fun locateSelectedServer() {
        val targetSubscriptionId = mainViewModel.findSubscriptionIdBySelect()
        if (targetSubscriptionId.isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }

        val targetGroupIndex = groupPagerAdapter.pageOfSubscription(targetSubscriptionId)
        if (targetGroupIndex < 0) {
            toast(R.string.toast_server_not_found_in_group)
            return
        }

        // Switch to target group if needed, then scroll to the server
        if (binding.viewPager.currentItem != targetGroupIndex) {
            binding.viewPager.setCurrentItem(targetGroupIndex, true)
            binding.viewPager.postDelayed({ scrollToSelectedServer(targetGroupIndex) }, 1000)
        } else {
            scrollToSelectedServer(targetGroupIndex)
        }
    }

private fun formatAllProfilesWithEmoji() {
    AlertDialog.Builder(this)
        .setTitle("Format Profiles")
        .setMessage("Add country emoji to all profiles based on server IP?")
        .setPositiveButton(android.R.string.ok) { _, _ ->
            showLoading()
            lifecycleScope.launch(Dispatchers.IO) {
                val formattedCount = mainViewModel.formatAllProfilesWithEmoji()
                withContext(Dispatchers.Main) {
                    if (formattedCount > 0) {
                        mainViewModel.reloadServerList()
                        toast("Formatted $formattedCount profiles")
                    } else {
                        toast("No profiles needed formatting")
                    }
                    hideLoading()
                }
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

    /**
     * Scrolls to the selected server in the specified fragment.
     * @param groupIndex The index of the group/fragment to scroll in
     */
    private fun scrollToSelectedServer(groupIndex: Int) {
        val itemId = groupPagerAdapter.getItemId(groupIndex)
        val fragment = supportFragmentManager.findFragmentByTag("f$itemId") as? GroupServerFragment

        if (fragment?.isAdded == true && fragment.view != null) {
            fragment.scrollToSelectedServer()
        } else {
            toast(R.string.toast_fragment_not_available)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }


    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        // Handle navigation view item clicks here.
        when (item.itemId) {
            R.id.sub_setting -> requestActivityLauncher.launch(Intent(this, SubSettingActivity::class.java))
            R.id.per_app_proxy_settings -> requestActivityLauncher.launch(Intent(this, PerAppProxyActivity::class.java))
            R.id.routing_setting -> requestActivityLauncher.launch(Intent(this, RoutingSettingActivity::class.java))
            R.id.user_asset_setting -> requestActivityLauncher.launch(Intent(this, UserAssetActivity::class.java))
            R.id.settings -> requestActivityLauncher.launch(Intent(this, SettingsActivity::class.java))
            // R.id.promotion -> Utils.openUri(this, "${Utils.decode(AppConfig.APP_PROMOTION_URL)}?t=${System.currentTimeMillis()}")
            R.id.logcat -> startActivity(Intent(this, LogcatActivity::class.java))
            R.id.check_for_update -> startActivity(Intent(this, CheckUpdateActivity::class.java))
            R.id.backup_restore -> requestActivityLauncher.launch(Intent(this, BackupActivity::class.java))
            R.id.about -> startActivity(Intent(this, AboutActivity::class.java))
            else -> return false
        }

        binding.drawerLayout.closeDrawer(GravityCompat.START)
        return true
    }

override fun onDestroy() {
    splitBarAnimator?.cancel()
    // Отписываемся от обновлений
    AngApplication.removeSubscriptionListener(this)
    tabMediator?.detach()
    // Release the blurred panel backdrop before the activity goes away.
    PanelBlurHelper.attachDrawerBlurView(null)
    PanelBlurHelper.stop()
    PanelBlurHelper.unregisterAllPanels()
    PanelBlurHelper.releaseBitmap()
    super.onDestroy()
}
override fun onSubscriptionUpdated() {
    // Обновляем UI в UI-потоке
    runOnUiThread {
        setupGroupTab()
        mainViewModel.reloadServerList()
    }
}

    companion object {
        /**
         * Delay between video frames fed to the panel blur.
         *
         * The panels show a soft, evenly blurred wash, so refreshing it a few times a second is
         * indistinguishable from every frame - while capturing and blurring 60 frames a second would
         * cost real battery for no visible gain. 150 ms is ~6-7 updates a second.
         */
        private const val LIVE_BLUR_INTERVAL_MS = 150L

        /** How long a run summary stays in the bottom bar before the connection status returns. */
        private const val STATUS_LINGER_MS = 2600L

        /** Status line cross-fade: out then in, ~300 ms together. */
        private const val STATUS_FADE_OUT_MS = 140L
        private const val STATUS_FADE_IN_MS = 160L

        /** Icon recolour and pulse when the state itself changes. */
        private const val STATUS_ICON_MS = 300L

        /** Scale the icon dips to before springing back. */
        private const val STATUS_ICON_DIP = 0.86f
    }
}
