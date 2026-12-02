package com.v2ray.ang.util

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.widget.PanelBlurBackdropView
import com.v2ray.ang.ui.widget.PanelContentBlurView
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Makes the translucent panels of the main screen reveal a blurred copy of the app background.
 *
 * How it works:
 *  - [BackgroundBlurHelper] already renders a blurred copy of the wallpaper into app storage.
 *    This helper additionally loads a small, extra-soft copy of it ([prepare]) and keeps it in
 *    memory only while the main screen is visible.
 *  - [PanelBlurBackdropView] performs no realtime blur: it reveals the matching crop of that bitmap behind
 *    every registered panel, aligned with the wallpaper itself. Visually that is the same as
 *    blurring whatever the panel covers, at a fraction of the cost.
 *  - [registerPanelView] covers panels at fixed positions (toolbar, tabs, bottom bar, navigation
 *    drawer) and [registerRecyclerView] covers the scrolling list of server keys, whose cards are
 *    re-measured on every frame so the crop follows the scroll.
 */
object PanelBlurHelper {

    /** Longest edge of the backdrop bitmap at minimum blur strength. */
    private const val TARGET_LONG_EDGE = 900

    /**
     * Longest edge of the backdrop bitmap at maximum blur strength.
     *
     * Deliberately not smaller. The backdrop is magnified by `max(screenW / w, screenH / h)` on
     * screen - roughly 4.3x at this edge on a 1080x2269 display - which is heavy frosted glass while
     * still leaving the large shapes of the wallpaper recognisable. A much smaller bitmap would
     * average the picture into one colour, which reads as a flat tint rather than frosted glass.
     */
    private const val MIN_LONG_EDGE = 250

    /**
     * Resolution of the layer the shock wave reveals. Kept well above [MIN_LONG_EDGE] so the ring
     * shows a picture that is clearly sharper than the frosted glass around it, which is what sells
     * the "the wave clears the glass" illusion.
     */
    private const val CLEAR_LONG_EDGE = 700

    /** Barely any blur on the clear layer: just enough to avoid raw pixel edges. */
    private const val CLEAR_RADIUS = 2

    /** One panel crop; coordinates are relative to the wallpaper frame (background container). */
    typealias PanelRegion = PanelBlurBackdropView.Region

    private class Panel(val view: View, val colorRes: Int, val radiusDp: Float) {
        /** Background the panel had before it was registered, restored when the effect is off. */
        var originalBackground: android.graphics.drawable.Drawable? = null
    }

    private val panels = ArrayList<Panel>()
    private val recyclerViews = ArrayList<RecyclerView>()

    // Region objects are pooled and reused: updateRegions() runs on every frame while visible.
    private val regionPool = ArrayList<PanelRegion>()
    private var regionCount = 0
    private val activeRegions = ArrayList<PanelRegion>()

    /** Region count for the content layer; kept apart because that list is built in parallel. */
    private var contentRegionCount = 0

    private var activity: Activity? = null
    private var root: View? = null
    private var blurView: PanelBlurBackdropView? = null

    /**
     * Layer above the list that frosts the rows sliding under the panels and behind the drawer.
     *
     * Kept separate from [blurView] because the two cover different areas: the background layer also
     * paints the card rectangles (the cards are transparent, so they reveal the frosted wallpaper),
     * while this one must *not* - blurring the card bodies would blur the row text the user is
     * reading in the open list.
     */
    private var contentBlurView: PanelContentBlurView? = null

    private var frameView: View? = null

    /** Regions for [contentBlurView]; pooled for the same reason as [regionPool]. */
    private val contentRegionPool = ArrayList<PanelContentBlurView.Region>()
    private val activeContentRegions = ArrayList<PanelContentBlurView.Region>()

    /**
     * The ImageView that paints the wallpaper. The backdrop copies its `scaleType`, which is what
     * guarantees the panels and the background expand the picture identically.
     */
    private var wallpaperView: android.widget.ImageView? = null

    /**
     * Full-screen frosted layer shown while the navigation drawer is open.
     *
     * The drawer used to be handled by the same region-matching machinery as the fixed panels,
     * which kept drifting out of register with the sliding drawer. Instead the drawer now gets its
     * own full-screen copy of the blurred backdrop, shown and faded as a whole - nothing to align.
     */
    private var drawerBlurView: android.widget.ImageView? = null

    private var transparency = 0
    private var cardCornerRadiusPx = 0f

    private var bitmap: Bitmap? = null

    /**
     * A sharper copy of [bitmap] with identical dimensions. The shock wave reveals it inside its
     * ring; because the geometry matches, the ring lines up with the panel behind it for free.
     */
    private var clearBackdrop: Bitmap? = null
    private var bitmapScale = 1f
    private var preparedPath: String? = null

    // Reused per-frame scratch buffers: updateRegions() runs on every frame while visible.
    private val hostLocation = IntArray(2)
    private val frameLocation = IntArray(2)
    private val scratchLocation = IntArray(2)
    private val recyclerLocation = IntArray(2)
    private val recyclerVisibleBounds = android.graphics.Rect()

    /** Window offset of the wallpaper frame relative to the host view. */
    private var frameOriginX = 0
    private var frameOriginY = 0

    private val drawListener = ViewTreeObserver.OnPreDrawListener { updateRegions() }

    // ---------------------------------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------------------------------

    /** True when the user asked for translucent, blurred panels. */
    fun isEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_PANEL_BLUR_ENABLED, false)

    /** Panel transparency in percent: 0 = opaque, 100 = fully transparent. */
    fun transparencyLevel(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_PANEL_TRANSPARENCY, 40).coerceIn(0, 100)

    /** Panel backdrop blur strength in percent, independent of the wallpaper blur. */
    fun blurStrength(): Int =
        MmkvManager.decodeSettingsInt(AppConfig.PREF_PANEL_BLUR_STRENGTH, 70).coerceIn(0, 100)

    /**
     * Longest edge of the bitmap the backdrop is blurred at, for the requested strength.
     *
     * This is what actually controls how soft the panel looks. The picture is scaled down, blurred
     * at that small size, and the view then magnifies it over the panel - so the downscale itself
     * does most of the blurring, and a modest stack-blur radius on top turns it into an even,
     * glassy wash. Blurring at (nearly) full resolution, as an earlier revision did, can never look
     * frosted: the softened edges stay far too tight, which is exactly what "the blur is too weak"
     * looked like.
     *
     * At strength 0 the backdrop stays at [TARGET_LONG_EDGE] and is barely softened; at 100 it is
     * reduced to [MIN_LONG_EDGE].
     */
    fun backdropTargetEdge(strength: Int): Int {
        val t = strength.coerceIn(0, 100) / 100f
        return (TARGET_LONG_EDGE - t * (TARGET_LONG_EDGE - MIN_LONG_EDGE)).roundToInt()
    }

        /** Stack-blur radius applied at the downsampled size, for the requested strength. */
    private fun backdropRadius(strength: Int): Int {
        val t = strength.coerceIn(0, 100) / 100f
        // Even at 0 the backdrop gets a touch of softening so it never looks like a sharp copy.
        return (t * 18f).roundToInt() + 3
    }

    /**
     * Longest edge of a frame captured from a playing video, and the delay between captures.
     *
     * Deliberately much smaller than the photo path. Reading a frame back from a playing
     * `TextureView` forces a GPU-to-CPU sync, and doing that every 150 ms at panel resolution starves
     * the video decoder - the playback visibly drops to a few frames per second even though the UI
     * stays smooth. A small bitmap and a slow cadence are enough because the panels show a soft,
     * evenly blurred wash where scene changes are barely distinguishable anyway.
     */
    const val LIVE_LONG_EDGE = 220

    /** Delay between captures, in milliseconds. */
    const val LIVE_INTERVAL_MS = 220L

    /** Stack-blur radius for a live frame, scaled to the small capture size. */
    fun liveBlurRadius(strength: Int): Int {
        val t = strength.coerceIn(0, 100) / 100f
        return (t * 8f).roundToInt() + 2
    }

    /**
     * Panel background colour for the given transparency level.
     *
     * The base colour goes through [DynamicColorHelper] first, so the frosted panels are tinted with
     * the dynamic palette - from the wallpaper, or from the custom background picture - instead of
     * the fixed colour baked into the theme.
     */
    fun panelColor(context: Context, transparency: Int, baseColorRes: Int): Int {
        val base = DynamicColorHelper.panelBaseColor(context, baseColorRes)
        val alpha = (255 * (100 - transparency.coerceIn(0, 100)) / 100f).roundToInt()
        return ColorUtils.setAlphaComponent(base, alpha)
    }

    // ---------------------------------------------------------------------------------------------
    // Registration
    // ---------------------------------------------------------------------------------------------

    /**
     * Registers a panel at a fixed position. Its background is replaced by a translucent colour so
     * the blurred backdrop shows through it.
     */
    fun registerPanelView(
        view: View,
        colorRes: Int = R.color.md_theme_surface_real,
        radiusDp: Float = 0f
    ) {
        panels.removeAll { it.view === view }
        val panel = Panel(view, colorRes, radiusDp)
        panel.originalBackground = view.background
        panels.add(panel)
        view.background = ColorDrawable(panelColor(view.context, transparency, colorRes))
    }

    /** Registers a server list: every visible card is drawn over the blurred backdrop. */
    fun registerRecyclerView(recyclerView: RecyclerView) {
        if (recyclerViews.none { it === recyclerView }) recyclerViews.add(recyclerView)
    }

    fun unregisterRecyclerView(recyclerView: RecyclerView) {
        recyclerViews.removeAll { it === recyclerView }
    }

    fun unregisterAllPanels() {
        panels.clear()
        recyclerViews.clear()
    }

    /**
     * Registers the full-screen layer behind the navigation drawer.
     *
     * Passing null detaches it. Called from the main screen; the layer's visibility is driven by
     * the drawer's own slide offset through [setDrawerReveal].
     */
    fun attachDrawerBlurView(view: android.widget.ImageView?) {
        drawerBlurView = view
        view?.setImageDrawable(bitmap?.let { android.graphics.drawable.BitmapDrawable(view.resources, it) })
    }

    /**
     * Updates the drawer layer while the drawer slides: [fraction] 0..1, and the layer fades in
     * with it. Nothing is drawn when the effect is off or no backdrop is available.
     */
    fun setDrawerReveal(fraction: Float) {
        val view = drawerBlurView ?: return
        val show = isEnabled() && fraction > 0.01f && bitmap != null
        if (!show) {
            if (view.visibility != android.view.View.GONE) {
                view.visibility = android.view.View.GONE
            }
            return
        }
        if (view.visibility != android.view.View.VISIBLE) {
            view.visibility = android.view.View.VISIBLE
        }
        view.alpha = fraction.coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    /**
     * Attaches the helper to the main screen. Safe to call repeatedly (for example from onResume).
     *
     * @param frameView the view the wallpaper is stretched over (the custom background container)
     * @param wallpaperView the ImageView that paints the wallpaper; the backdrop copies its
     *        `scaleType` so both expand the picture identically
     */
    fun start(
        activity: Activity,
        root: View,
        blurView: PanelBlurBackdropView,
        frameView: View,
        wallpaperView: android.widget.ImageView? = null,
        contentView: PanelContentBlurView? = null
    ) {
        if (this.activity !== activity) {
            stop()
            this.activity = activity
        }
        this.root = root
        this.blurView = blurView
        this.contentBlurView = contentView
        this.frameView = frameView
        this.wallpaperView = wallpaperView
        this.transparency = transparencyLevel()
        this.cardCornerRadiusPx = 10f * activity.resources.displayMetrics.density

        applyPanelColors()
        // Matching scaleType is what keeps the panels in step with the background; the mapping is
        // then produced by the ImageView itself rather than by hand-rolled matrix maths.
        if (wallpaperView != null) {
            blurView.scaleType = wallpaperView.scaleType
        }
        blurView.setBackdrop(bitmap, clearBackdrop)
        contentView?.setBackdropSource(blurView)
        contentView?.setSources(recyclerViews)
        contentView?.setBlurRadius(contentBlurRadius())
        root.viewTreeObserver.removeOnPreDrawListener(drawListener)
        root.viewTreeObserver.addOnPreDrawListener(drawListener)
        updateRegions()
    }

    /** Detaches from the screen and restores opaque panels. */
    fun stop() {
        val host = root
        if (host != null) {
            val observer = host.viewTreeObserver
            if (observer.isAlive) observer.removeOnPreDrawListener(drawListener)
        }
        // Registered lists are owned by their fragments and unregister themselves in onDestroyView.
        regionCount = 0
        activeRegions.clear()
        activeContentRegions.clear()
        blurView?.release()
        blurView = null
        contentBlurView?.release()
        contentBlurView = null
        applyOpaquePanelColors()
        root = null
        frameView = null
        wallpaperView = null
        activity = null
    }

    /**
     * Radius used for the frozen row copy, derived from the wallpaper blur strength.
     *
     * Row text is far finer than a wallpaper, so it needs much less radius to read as frosted: at
     * the value the wallpaper needs, glyphs smear into unreadable blocks. The downscale inside
     * [PanelContentBlurView] supplies most of the softening anyway.
     */
    private fun contentBlurRadius(): Int {
        val t = blurStrength().coerceIn(0, 100) / 100f
        return (t * 6f).roundToInt() + 1
    }

    /** Re-applies colours and geometry after the transparency preference changed. */
    fun refreshAppearance() {
        transparency = transparencyLevel()
        if (!isEnabled()) {
            // The effect was just switched off: restore the solid panel backgrounds instead of
            // leaving the translucent colours from the previous run.
            applyOpaquePanelColors()
            setDrawerReveal(0f)
            updateRegions()
            return
        }
        applyPanelColors()
        // The row-blur radius follows the strength setting, so it has to be re-pushed as well.
        contentBlurView?.setBlurRadius(contentBlurRadius())
        updateRegions()
    }

    /**
     * Sends a shock wave through the panels, starting at [anchor].
     *
     * The anchor is any view on screen - normally the connect button. Its centre is converted into
     * the backdrop view's coordinates here, so callers do not have to know about the two different
     * coordinate spaces. Does nothing when the effect is off, which keeps the call site free of
     * conditionals.
     */
    fun triggerWave(anchor: View?) {
        val view = blurView
        val source = anchor
        if (view == null || source == null) return
        if (!view.canWave()) return

        val target = IntArray(2)
        val origin = IntArray(2)
        source.getLocationOnScreen(target)
        view.getLocationOnScreen(origin)
        val cx = (target[0] - origin[0]) + source.width / 2f
        val cy = (target[1] - origin[1]) + source.height / 2f
        view.triggerWave(cx, cy)
    }

    private fun applyPanelColors() {
        for (panel in panels) {
            panel.view.background =
                ColorDrawable(panelColor(panel.view.context, transparency, panel.colorRes))
        }
    }

    private fun applyOpaquePanelColors() {
        for (panel in panels) {
            val original = panel.originalBackground
            panel.view.background = original
                ?: ColorDrawable(DynamicColorHelper.panelBaseColor(panel.view.context, panel.colorRes))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Bitmap preparation (call from a background thread)
    // ---------------------------------------------------------------------------------------------

    /**
     * Builds the panel backdrop from the sharp wallpaper original.
     *
     * The result is deliberately *not* the file the background displays: the panel needs its own,
     * much softer version, otherwise there would be no visible blur at all. [strength] controls how
     * far it is taken (see [backdropTargetEdge]) and is a separate setting from the wallpaper blur
     * so the panels can be frosted heavily while the background stays sharp.
     *
     * Blocking: call from a background thread.
     *
     * @return true when a usable bitmap is available
     */
    @Synchronized
    fun ensureBackdrop(
        context: Context,
        sourcePath: String?,
        strength: Int = blurStrength()
    ): Boolean {
        if (sourcePath.isNullOrBlank()) {
            recycleBitmap()
            return false
        }

        val file = File(sourcePath)
        if (!file.exists() || file.length() <= 0L) {
            recycleBitmap()
            return false
        }

        // The wallpaper is always written to the same path, so the key has to include the file's
        // size and timestamp - otherwise a replaced picture would keep serving the old backdrop.
        val key = "$sourcePath|${file.length()}|${file.lastModified()}|$strength"
        if (key == preparedPath && bitmap?.isRecycled == false) return true

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val longest = max(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) {
                recycleBitmap()
                return false
            }

            val targetEdge = backdropTargetEdge(strength)
            // Decoded at a resolution fine enough for the clear layer; the frosted layer is derived
            // from it by downscaling, so both stay crops of the very same picture and line up.
            val clearEdge = max(targetEdge, CLEAR_LONG_EDGE)
            var sample = 1
            while (longest / (sample * 2) >= clearEdge) {
                sample *= 2
            }

            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
                ?: run {
                    recycleBitmap()
                    return false
                }

            // The clear layer is copied first: buildBackdrop() may downscale and blur its input in
            // place, and the wave needs a visibly sharper picture to reveal.
            val clearSource = decoded.copy(Bitmap.Config.ARGB_8888, true) ?: decoded
            val clear = StackBlur.apply(clearSource, CLEAR_RADIUS)

            val prepared = buildBackdrop(decoded, targetEdge, backdropRadius(strength))
            if (prepared !== decoded && !decoded.isRecycled) decoded.recycle()

            val scale = bounds.outWidth.toFloat() / prepared.width.toFloat()

            // The old bitmaps may only be released once the view has been moved off them, otherwise
            // the renderer can be left drawing a recycled bitmap ("Canvas: trying to use a recycled
            // bitmap"). So the swap and the recycle both happen on the main thread, after setBackdrop.
            val view = blurView
            val host = root
            if (view == null || host == null) {
                if (!prepared.isRecycled) prepared.recycle()
                if (!clear.isRecycled) clear.recycle()
                return false
            }

            host.post {
                if (blurView !== view) {
                    if (!prepared.isRecycled) prepared.recycle()
                    if (!clear.isRecycled) clear.recycle()
                    return@post
                }
                val previous = bitmap
                val previousClear = clearBackdrop
                bitmap = prepared
                clearBackdrop = clear
                bitmapScale = scale
                preparedPath = key
                view.setBackdrop(prepared, clear)
                drawerBlurView?.setImageDrawable(
                    android.graphics.drawable.BitmapDrawable(drawerBlurView?.resources, prepared)
                )
                updateRegions()
                if (previous != null && previous !== prepared && !previous.isRecycled) previous.recycle()
                if (previousClear != null && previousClear !== clear && !previousClear.isRecycled) {
                    previousClear.recycle()
                }
            }
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to build panel blur backdrop", e)
            recycleBitmap()
            false
        }
    }

    /** Forgets the cached bitmaps, for example when the user changes the background. */
    fun releaseBitmap() {
        recycleBitmap()
        preparedPath = null
    }

    /**
     * Builds the panel backdrop from a single video frame, for a live (video) background.
     *
     * A video cannot be pre-blurred into a file the way a picture is, so the caller hands over
     * frames as they play and this turns each one into the same frosted-and-sharp pair the picture
     * path produces. Everything downstream is shared with [ensureBackdrop], which is what keeps a
     * video background looking exactly like a photo one.
     *
     * Blocking: call from a background thread.
     *
     * @param frame a frame captured at the displayed size; may be null, which just clears everything
     * @return true when a usable backdrop is in place
     */
    @Synchronized
    fun ensureBackdropFromFrame(frame: Bitmap?, strength: Int = blurStrength()): Boolean {
        if (frame == null || frame.isRecycled || frame.width <= 0 || frame.height <= 0) {
            recycleBitmap()
            preparedPath = null
            return false
        }

        return try {
            val targetEdge = backdropTargetEdge(strength)

            // Two copies, one per layer, because both are modified in place downstream and the
            // caller's frame must stay untouched.
            //
            // Sizes are kept identical on purpose. The view draws the clear layer through its own
            // `imageMatrix`, which maps *drawable* pixels to the view - that mapping is only valid
            // for a bitmap the same size as the frosted one. The frame already arrives at
            // [targetEdge], so both layers end up the same size here and the wave stays in register
            // with the glass it clears.
            val clearSource = frame.copy(Bitmap.Config.ARGB_8888, true)
            val clear: Bitmap = if (clearSource != null) {
                StackBlur.apply(clearSource, CLEAR_RADIUS)
            } else {
                // Extremely unlikely (allocation failure): fall back to the frame itself so the
                // wave still has something to reveal rather than the layer going missing.
                frame
            }

            val source = frame.copy(Bitmap.Config.ARGB_8888, true) ?: frame
            val prepared = buildBackdrop(source, targetEdge, backdropRadius(strength))

            // The key records that this backdrop came from video: without it a later photo load
            // would match on strength alone and keep serving a stale video frame.
            val key = "video|$strength|${frame.width}x${frame.height}"

            // Installing has to happen on the main thread, and the old bitmaps may only be released
            // *after* the view has moved off them. Doing the swap and the recycle on a background
            // thread raced with the posted draw: a previous frame's bitmap could be recycled while
            // the view was still drawing it, which crashes the renderer with "trying to use a
            // recycled bitmap".
            val view = blurView
            val host = root
            if (view == null || host == null) {
                // The screen went away while this frame was being prepared.
                if (!prepared.isRecycled) prepared.recycle()
                if (!clear.isRecycled) clear.recycle()
                return false
            }

            host.post {
                if (blurView !== view) {
                    // Rebuilt meanwhile; this frame no longer belongs to anyone.
                    if (!prepared.isRecycled) prepared.recycle()
                    if (!clear.isRecycled) clear.recycle()
                    return@post
                }
                val previous = bitmap
                val previousClear = clearBackdrop
                bitmap = prepared
                clearBackdrop = clear
                bitmapScale = 1f
                preparedPath = key
                view.setBackdrop(prepared, clear)
                drawerBlurView?.setImageDrawable(
                    android.graphics.drawable.BitmapDrawable(drawerBlurView?.resources, prepared)
                )
                updateRegions()
                // Only now is it safe: the view has already been switched to the new bitmaps.
                if (previous != null && previous !== prepared && !previous.isRecycled) previous.recycle()
                if (previousClear != null && previousClear !== clear && !previousClear.isRecycled) {
                    previousClear.recycle()
                }
            }
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to build panel backdrop from video frame", e)
            false
        }
    }

    private fun recycleBitmap() {
        val current = bitmap
        val clear = clearBackdrop
        bitmap = null
        clearBackdrop = null
        blurView?.setBackdrop(null, null)
        drawerBlurView?.setImageDrawable(null)
        if (current != null && !current.isRecycled) current.recycle()
        if (clear != null && !clear.isRecycled) clear.recycle()
    }

    /**
     * Produces the frosted backdrop: scale the picture down to [targetEdge] pixels and blur it
     * there.
     *
     * The downscale is what creates the wide, even blur - the view then stretches this small bitmap
     * over the panel with `centerCrop`, and that bilinear magnification smooths the remaining
     * pixelation away. Blurring the full-resolution picture instead would need a radius well over
     * 100 px to look like a panel: slow, and the original shapes would still show through.
     *
     * No upscale step afterwards: the ImageView scales the bitmap to the panel anyway, so doing it
     * here as well would only cost memory.
     */
    private fun buildBackdrop(decoded: Bitmap, targetEdge: Int, radius: Int): Bitmap {
        val longest = max(decoded.width, decoded.height)
        if (longest <= 0 || targetEdge <= 0) return decoded

        val ratio = targetEdge.toFloat() / longest
        val smallW = max(1, (decoded.width * ratio).roundToInt())
        val smallH = max(1, (decoded.height * ratio).roundToInt())

        val small = if (smallW == decoded.width && smallH == decoded.height) {
            if (decoded.isMutable) decoded
            else decoded.copy(Bitmap.Config.ARGB_8888, true) ?: return decoded
        } else {
            Bitmap.createScaledBitmap(decoded, smallW, smallH, true)
        }

        return StackBlur.apply(small, radius)
    }

    // ---------------------------------------------------------------------------------------------
    // Per-frame geometry
    // ---------------------------------------------------------------------------------------------

    private fun updateRegions(): Boolean {
        val host = root ?: return true
        val view = blurView ?: return true
        val frame = frameView ?: return true
        if (!host.isAttachedToWindow || host.width <= 0 || frame.width <= 0 || frame.height <= 0) {
            return true
        }

        // Panel regions are expressed relative to the wallpaper frame, while getLocationInWindow()
        // reports window coordinates. The frame is inset by the system bars (fitsSystemWindows),
        // so the host's own window offset has to be removed as well - otherwise the whole backdrop
        // would be shifted by the height of the status bar.
        host.getLocationInWindow(hostLocation)
        frame.getLocationInWindow(frameLocation)
        frameOriginX = frameLocation[0] - hostLocation[0]
        frameOriginY = frameLocation[1] - hostLocation[1]

        regionCount = 0
        contentRegionCount = 0
        for (panel in panels) {
            if (!panel.view.isShown || panel.view.width <= 0 || panel.view.height <= 0) continue
            panel.view.getLocationInWindow(scratchLocation)
            val region = regionAt(regionCount++)
            region.radius = panel.radiusDp * panel.view.resources.displayMetrics.density
            region.left = (scratchLocation[0] - frameLocation[0]).toFloat()
            region.top = (scratchLocation[1] - frameLocation[1]).toFloat()
            region.right = region.left + panel.view.width
            region.bottom = region.top + panel.view.height

            // The same strips are frosted a second time by the content layer, so the rows scrolling
            // underneath them - and the list behind an open drawer - are softened too. Built as a
            // parallel list because the two views take different region types.
            val contentRegion = contentRegionAt(contentRegionCount++)
            contentRegion.radius = region.radius
            contentRegion.left = region.left
            contentRegion.top = region.top
            contentRegion.right = region.right
            contentRegion.bottom = region.bottom
        }

        for (recyclerView in recyclerViews) {
            if (!recyclerView.isShown || recyclerView.childCount == 0) continue
            if (!recyclerView.getLocalVisibleRect(recyclerVisibleBounds)) continue
            if (recyclerView.clipToPadding && !recyclerVisibleBounds.intersect(
                    recyclerView.paddingLeft, recyclerView.paddingTop,
                    recyclerView.width - recyclerView.paddingRight, recyclerView.height - recyclerView.paddingBottom
                )
            ) continue
            recyclerView.getLocationInWindow(recyclerLocation)
            recyclerVisibleBounds.offset(recyclerLocation[0], recyclerLocation[1])
            for (index in 0 until recyclerView.childCount) {
                val child = recyclerView.getChildAt(index) ?: continue
                if (child.width <= 0 || child.height <= 0) continue
                child.getLocationInWindow(scratchLocation)
                val left = maxOf(scratchLocation[0], recyclerVisibleBounds.left)
                val top = maxOf(scratchLocation[1], recyclerVisibleBounds.top)
                val right = minOf(scratchLocation[0] + child.width, recyclerVisibleBounds.right)
                val bottom = minOf(scratchLocation[1] + child.height, recyclerVisibleBounds.bottom)
                if (left >= right || top >= bottom) continue
                val region = regionAt(regionCount++)
                region.radius = cardCornerRadiusPx
                region.left = (left - frameLocation[0]).toFloat()
                region.top = (top - frameLocation[1]).toFloat()
                region.right = (right - frameLocation[0]).toFloat()
                region.bottom = (bottom - frameLocation[1]).toFloat()
            }
        }

        activeRegions.clear()
        for (index in 0 until regionCount) {
            activeRegions.add(regionPool[index])
        }
        view.setRegions(activeRegions)

        // The content layer frosts the panel strips only. Handing it the card rectangles as well
        // would blur the text of the cards merely sitting in the list, which is not the point.
        val content = contentBlurView
        if (content != null) {
            content.setSources(recyclerViews)
            content.setBlurRadius(contentBlurRadius())
            activeContentRegions.clear()
            for (index in 0 until contentRegionCount) {
                activeContentRegions.add(contentRegionPool[index])
            }
            content.setRegions(activeContentRegions)
        }
        return true
    }

    /** Returns a pooled content region at [index], growing the pool on demand. */
    private fun contentRegionAt(index: Int): PanelContentBlurView.Region {
        while (contentRegionPool.size <= index) {
            contentRegionPool.add(PanelContentBlurView.Region())
        }
        return contentRegionPool[index]
    }

    /** Returns a pooled region at [index], growing the pool on demand. */
    private fun regionAt(index: Int): PanelRegion {
        while (regionPool.size <= index) {
            regionPool.add(PanelRegion())
        }
        return regionPool[index]
    }
}
