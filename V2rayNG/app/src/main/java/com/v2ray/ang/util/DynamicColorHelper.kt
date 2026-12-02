package com.v2ray.ang.util

import android.app.Activity
import android.app.WallpaperManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.View
import androidx.annotation.ColorInt
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The colours the app paints itself: the background behind the profile list, the chrome panels
 * (toolbar, tabs, bottom bar, drawer) and the cards on top of them.
 */
data class AppPalette(
    @ColorInt val background: Int,
    @ColorInt val panel: Int,
    @ColorInt val card: Int,
    @ColorInt val onSurface: Int,
    @ColorInt val accent: Int,
    val isDark: Boolean
) {
    companion object {

        /**
         * Builds the ramp from a single [seed] colour.
         *
         * A plain tint of the seed would make the background, the panels and the cards the same
         * shade and the UI would read as one flat block, so the seed contributes only its *hue* and
         * a fraction of its saturation while each surface gets a fixed lightness. That separation is
         * what keeps the three layers legible no matter how dark, bright or washed out the seed is -
         * deriving lightness from the source as well would let a dark wallpaper collapse them.
         */
        fun fromSeed(@ColorInt seed: Int, isDark: Boolean): AppPalette {
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(seed, hsl)
            val hue = hsl[0]
            val chroma = hsl[1].coerceIn(0f, 1f)

            fun tone(lightness: Float, saturation: Float): Int = ColorUtils.HSLToColor(
                floatArrayOf(hue, (chroma * saturation).coerceIn(0f, 0.85f), lightness)
            )

            return if (isDark) {
                AppPalette(
                    background = tone(0.055f, 0.55f),
                    panel = tone(0.115f, 0.75f),
                    card = tone(0.150f, 0.80f),
                    onSurface = tone(0.930f, 0.18f),
                    accent = tone(0.780f, 1.00f),
                    isDark = true
                )
            } else {
                AppPalette(
                    background = tone(0.985f, 0.45f),
                    panel = tone(0.945f, 0.70f),
                    card = tone(0.965f, 0.60f),
                    onSurface = tone(0.110f, 0.18f),
                    accent = tone(0.420f, 1.00f),
                    isDark = false
                )
            }
        }
    }
}

/**
 * Dynamic colours (Material You): the background and the chrome follow the phone's wallpaper and
 * theme, and the panels can instead follow the user's custom background picture.
 *
 * Two sources feed one palette:
 *
 *  - **The device theme.** From API 31 Android publishes the very colours its own theme is built
 *    from as `android:color/system_*` resources. Reading those makes the app match the phone exactly
 *    rather than merely approximating it, and costs nothing. On older releases the wallpaper bitmap
 *    is sampled instead.
 *  - **The custom background picture.** When a custom background is switched on the panels take
 *    their tint from that picture while the picture itself stays the background, so only the panels
 *    change - which is what the feature is for.
 *
 * Colours are applied to the views directly instead of through a theme overlay, because the palette
 * is computed at runtime from the user's own wallpaper: a static style resource cannot express it.
 * Everything degrades to the built-in palette when the feature is off or no seed can be obtained,
 * so a failure here can never leave the UI unstyled.
 */
object DynamicColorHelper {

    /** Wallpaper pixels sampled when the system palette is unavailable. */
    private const val SAMPLE_EDGE = 256

    /** Longest edge used when averaging the background for contrast decisions. */
    private const val AVERAGE_EDGE = 32

    /** Ink for a card sitting on a bright backdrop, and for one on a dark backdrop. */
    private const val CARD_INK_DARK = 0xFF15161A.toInt()
    private const val CARD_INK_LIGHT = 0xFFFFFFFF.toInt()

    /** Hue histogram resolution when sampling a picture; 10 degrees per bin. */
    private const val HUE_BINS = 36

    /** Palette cache keys, so a wallpaper or picture change is picked up on the next screen. */
    private var systemCacheKey: String? = null
    private var systemCache: AppPalette? = null

    private var imageCacheKey: String? = null
    private var imageCache: AppPalette? = null

    /** Average colour of the custom background picture, cached next to the palette. */
    private var averageCacheKey: String? = null
    private var averageCache: Int? = null

    // ---------------------------------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------------------------------

    /** True when the user wants wallpaper-driven colours. On by default. */
    fun isEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLORS_ENABLED, true)

    /**
     * True when panel colours should follow the custom background picture instead of the wallpaper.
     * On by default, and only meaningful while a custom background is set.
     */
    fun isBackgroundTintEnabled(): Boolean =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLORS_FROM_BACKGROUND, true)

    /** True when a custom background picture is configured and switched on. */
    fun isCustomBackgroundOn(): Boolean {
        if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)) {
            return false
        }
        return !MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI).isNullOrBlank()
    }

    private fun isNightMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    // ---------------------------------------------------------------------------------------------
    // Palette resolution
    // ---------------------------------------------------------------------------------------------

    /**
     * Palette taken from the device theme, or null when the feature is off.
     *
     * This is what makes the app background follow the phone: with it on, the background and the
     * panels are the colours the system derived from the current wallpaper.
     */
    fun systemPalette(context: Context): AppPalette? {
        if (!isEnabled()) return null

        val isDark = isNightMode(context)
        val key = "${if (isDark) 1 else 0}|${wallpaperId(context)}|${localeKey(context)}"
        if (key == systemCacheKey) return systemCache

        // Preferred: the exact colours the system theme is using. From API 31 these exist and the app
        // then matches the phone rather than approximating it.
        val palette = systemThemePalette(context, isDark)
            ?: wallpaperSeed(context)?.let { AppPalette.fromSeed(it, isDark) }
            ?: return null

        systemCacheKey = key
        systemCache = palette
        return palette
    }

    /**
     * Palette the chrome panels should use.
     *
     * With a custom background switched on and its own tinting enabled this comes from the picture;
     * otherwise it follows the device theme. Returns null when dynamic colours are off, and the
     * caller then keeps the colours declared in the layout.
     */
    fun panelPalette(context: Context): AppPalette? {
        if (!isEnabled()) return null
        if (isBackgroundTintEnabled() && isCustomBackgroundOn()) {
            imagePalette(context)?.let { return it }
        }
        return systemPalette(context)
    }

    /** App background, which the profile list is painted on. */
    @ColorInt
    fun backgroundColor(context: Context, fallbackRes: Int): Int =
        systemPalette(context)?.background ?: ContextCompat.getColor(context, fallbackRes)

    /** Chrome panel colour: toolbar, tabs, bottom bar, drawer. */
    @ColorInt
    fun panelBaseColor(context: Context, fallbackRes: Int): Int =
        panelPalette(context)?.panel ?: ContextCompat.getColor(context, fallbackRes)

    /**
     * Colour a card's text must use to stay readable on what is actually behind it.
     *
     * With panel blur the card is transparent and the background picture shows through, so the text
     * has to follow the *picture*, not the theme. A bright wallpaper made the white labels nearly
     * invisible; this picks dark ink case by case instead of guessing from the night mode.
     */
    @ColorInt
    fun cardTextColor(context: Context): Int {
        val behind = if (PanelBlurHelper.isEnabled()) {
            backgroundAverageColor(context)
                ?: backgroundColor(context, R.color.md_theme_background_real)
        } else {
            cardColor(context, R.color.md_theme_surface_real)
        }
        return if (isLightColor(behind)) CARD_INK_DARK else CARD_INK_LIGHT
    }

    /** True when the surface behind a card is bright, so card ink has to be dark. */
    fun cardBackgroundIsLight(context: Context): Boolean {
        val behind = if (PanelBlurHelper.isEnabled()) {
            backgroundAverageColor(context)
                ?: backgroundColor(context, R.color.md_theme_background_real)
        } else {
            cardColor(context, R.color.md_theme_surface_real)
        }
        return isLightColor(behind)
    }

    /**
     * Rim thickness for card text, in pixels: zero unless the backdrop is bright.
     *
     * A rim rather than a colour change, because the palette should stay the same on every normal
     * background and only the few unreadable cases need help.
     */
    fun cardOutlineWidthPx(context: Context, dp: Float = 1.1f): Float =
        if (cardBackgroundIsLight(context)) dp * context.resources.displayMetrics.density else 0f

    /**
     * Keeps a semantic colour (type, ping) recognisable while making it readable.
     *
     * The hue carries the meaning - green for a good ping, red for a bad one - so on a bright
     * backdrop the colour is darkened rather than replaced with plain ink.
     */
    @ColorInt
    fun readableAccent(context: Context, @ColorInt color: Int): Int =
        if (cardBackgroundIsLight(context)) {
            ColorUtils.blendARGB(color, CARD_INK_DARK, 0.62f)
        } else {
            color
        }

    /**
     * True when white text would not reach a comfortable contrast on [color].
     *
     * Uses the WCAG relative luminance rather than HSL lightness: white text needs a contrast of at
     * least 4.5:1, which stops being true once the surface passes roughly 0.18 luminance. Saturated
     * pale wallpapers sit exactly there - they look bright but HSL calls them mid-tone.
     */
    fun isLightColor(@ColorInt color: Int): Boolean = relativeLuminance(color) > 0.18f

    /** WCAG relative luminance of an opaque colour. */
    private fun relativeLuminance(@ColorInt color: Int): Float {
        fun channel(value: Int): Float {
            val c = value / 255f
            return if (c <= 0.03928f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
        }
        return 0.2126f * channel(Color.red(color)) +
            0.7152f * channel(Color.green(color)) +
            0.0722f * channel(Color.blue(color))
    }

    /** Average colour of the custom background, cached per picture; null when there is none. */
    private fun backgroundAverageColor(context: Context): Int? {
        val original = BackgroundBlurHelper.originalFile(context)
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI)
        val file = when {
            original.exists() && original.length() > 0L -> original
            stored.isNullOrBlank() -> return null
            stored.startsWith("content://") -> return null
            else -> File(stored)
        }
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        if (key == averageCacheKey) return averageCache
        val average = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val longest = max(bounds.outWidth, bounds.outHeight)
            if (longest <= 0) null else {
                var sample = 1
                while (longest / (sample * 2) >= AVERAGE_EDGE) sample *= 2
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
                val color = bitmap?.let { averageOf(it) }
                bitmap?.recycle()
                color
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Could not sample the custom background", e)
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        averageCacheKey = key
        averageCache = average
        return average
    }

    /** Mean RGB of a bitmap, ignoring fully transparent pixels. */
    private fun averageOf(bitmap: Bitmap): Int? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0L
        for (pixel in pixels) {
            if (Color.alpha(pixel) < 200) continue
            r += Color.red(pixel)
            g += Color.green(pixel)
            b += Color.blue(pixel)
            n++
        }
        if (n == 0L) return null
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    /** Server card colour, which sits on top of the background. */
    @ColorInt
    fun cardColor(context: Context, fallbackRes: Int): Int =
        panelPalette(context)?.card ?: ContextCompat.getColor(context, fallbackRes)

    /** Accent colour: tab indicator, progress bar, connect button. */
    @ColorInt
    fun accentColor(context: Context, fallbackRes: Int): Int =
        panelPalette(context)?.accent ?: ContextCompat.getColor(context, fallbackRes)

    /**
     * Builds the palettes up front, off the main thread.
     *
     * Sampling the custom picture decodes a bitmap, which must not happen while a list is binding.
     */
    fun prewarm(context: Context) {
        try {
            systemPalette(context)
            if (isEnabled() && isBackgroundTintEnabled() && isCustomBackgroundOn()) {
                imagePalette(context)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to prewarm dynamic colours", e)
        }
    }

    /** Drops the cached palettes; call after the wallpaper or a related setting changes. */
    fun invalidate() {
        systemCacheKey = null
        systemCache = null
        imageCacheKey = null
        imageCache = null
    }

    /** Drops only the picture-derived palette, which changes far more often. */
    fun invalidateImage() {
        imageCacheKey = null
        imageCache = null
    }

    // ---------------------------------------------------------------------------------------------
    // Seeds and system palette
    // ---------------------------------------------------------------------------------------------

    /**
     * The device theme's own colours, read one by one.
     *
     * `system_background_*`, `system_surface_container_*` and their companions are the semantic
     * entries Android's theme resolves to, so using them keeps the app in step with the phone
     * including its light/dark choice. Returns null if the device does not publish them, which is
     * every release below API 31 and the signal to fall back to sampling the wallpaper.
     */
    private fun systemThemePalette(context: Context, isDark: Boolean): AppPalette? {
        val suffix = if (isDark) "dark" else "light"

        // The two colours that carry the feature. Without them there is nothing to apply, so the
        // caller falls back rather than painting half a palette.
        val background = systemColor(context, "system_background_$suffix") ?: return null
        val panel = systemColor(context, "system_surface_container_$suffix") ?: return null

        val card = systemColor(context, "system_surface_container_high_$suffix")
            ?: systemColor(context, "system_surface_container_highest_$suffix")
            ?: panel
        val onSurface = systemColor(context, "system_on_surface_$suffix")
            ?: if (isDark) Color.WHITE else Color.BLACK
        val accent = systemColor(context, "system_primary_$suffix")
            ?: systemColor(context, "system_accent1_600")
            ?: onSurface

        return AppPalette(
            background = background,
            panel = panel,
            card = card,
            onSurface = onSurface,
            accent = accent,
            isDark = isDark
        )
    }

    /**
     * Reads an `android:color/system_*` entry by name.
     *
     * By name rather than through `android.R.color` on purpose: those fields only exist from API 31,
     * so a direct reference would have to be version-guarded all over this class. Resolving the name
     * at runtime keeps the code free of version branches and simply yields null where the entry is
     * absent.
     */
    @ColorInt
    private fun systemColor(context: Context, name: String): Int? {
        val id = try {
            context.resources.getIdentifier(name, "color", "android")
        } catch (_: Exception) {
            return null
        }
        if (id == 0) return null
        return try {
            ContextCompat.getColor(context, id)
        } catch (_: Exception) {
            null
        }
    }

    /** Seed sampled from the wallpaper bitmap; the path used when the system palette is missing. */
    private fun wallpaperSeed(context: Context): Int? = try {
        val drawable = WallpaperManager.getInstance(context).drawable
        if (drawable == null) {
            null
        } else {
            val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: SAMPLE_EDGE
            val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: SAMPLE_EDGE
            val ratio = SAMPLE_EDGE.toFloat() / max(width, height).toFloat()
            val w = (width * ratio).roundToInt().coerceAtLeast(1)
            val h = (height * ratio).roundToInt().coerceAtLeast(1)

            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(Canvas(bitmap))
            val seed = seedFromBitmap(bitmap)
            bitmap.recycle()
            seed
        }
    } catch (e: Exception) {
        // Some launchers refuse wallpaper access; the built-in palette then stays in place.
        LogUtil.e(AppConfig.TAG, "Could not read the wallpaper for dynamic colours", e)
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /**
     * Palette sampled from the custom background picture.
     *
     * The picture itself is the background, so this only ever feeds the panels. A video background is
     * sampled through a single decoded frame.
     */
    private fun imagePalette(context: Context): AppPalette? {
        val isDark = isNightMode(context)
        val nightFlag = if (isDark) 1 else 0

        val original = BackgroundBlurHelper.originalFile(context)
        val stored = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI)

        val key = if (original.exists() && original.length() > 0L) {
            "${original.absolutePath}|${original.length()}|${original.lastModified()}|$nightFlag"
        } else {
            "${stored.orEmpty()}|$nightFlag"
        }
        if (key == imageCacheKey) return imageCache

        val seed = when {
            original.exists() && original.length() > 0L -> seedFromFile(original)
            stored.isNullOrBlank() -> null
            stored.startsWith("content://") -> seedFromVideo(context, Uri.parse(stored))
            else -> seedFromFile(File(stored))
        } ?: return null

        val palette = AppPalette.fromSeed(seed, isDark)
        imageCacheKey = key
        imageCache = palette
        return palette
    }

    private fun seedFromFile(file: File): Int? = try {
        if (!file.exists() || file.length() <= 0L) {
            null
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            val longest = max(bounds.outWidth, bounds.outHeight)
            while (longest / (sample * 2) >= SAMPLE_EDGE) sample *= 2

            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
            val seed = seedFromBitmap(bitmap)
            bitmap.recycle()
            seed
        }
    } catch (e: Exception) {
        LogUtil.e(AppConfig.TAG, "Could not sample the custom background", e)
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /** Samples one frame of a video background. */
    private fun seedFromVideo(context: Context, uri: Uri): Int? {
        var retriever: MediaMetadataRetriever? = null
        return try {
            retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val seed = seedFromBitmap(frame)
            frame.recycle()
            seed
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Could not sample the background video", e)
            null
        } finally {
            try {
                retriever?.release()
            } catch (_: Exception) {
                // Nothing useful to do if the codec refuses to close.
            }
        }
    }

    /**
     * Picks the tint of a picture.
     *
     * A plain average drifts towards grey on any picture with mixed content, so the pixels vote into
     * a hue histogram and the winning bin is averaged within itself. Near-black, near-white and
     * near-grey pixels are skipped: they carry no hue at all, yet on a typical photo they outnumber
     * the colourful ones, and counting them would drag every picture towards the same grey.
     */
    @ColorInt
    private fun seedFromBitmap(source: Bitmap): Int? {
        val ratio = SAMPLE_EDGE.toFloat() / max(source.width, source.height).coerceAtLeast(1)
        val width = (source.width * ratio).roundToInt().coerceIn(1, SAMPLE_EDGE)
        val height = (source.height * ratio).roundToInt().coerceIn(1, SAMPLE_EDGE)

        val small = try {
            if (width == source.width && height == source.height) null
            else Bitmap.createScaledBitmap(source, width, height, true)
        } catch (_: Exception) {
            null
        }
        val bitmap = small ?: source
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        small?.recycle()

        val counts = IntArray(HUE_BINS)
        val saturationSum = FloatArray(HUE_BINS)
        val hsl = FloatArray(3)

        for (pixel in pixels) {
            if (Color.alpha(pixel) < 200) continue
            ColorUtils.colorToHSL(pixel, hsl)
            val lightness = hsl[2]
            if (lightness < 0.12f || lightness > 0.92f) continue
            val saturation = hsl[1]
            if (saturation < 0.06f) continue

            val bin = ((hsl[0] / 360f) * HUE_BINS).toInt().coerceIn(0, HUE_BINS - 1)
            counts[bin]++
            saturationSum[bin] += saturation
        }

        var bestBin = -1
        var bestScore = 0f
        for (i in counts.indices) {
            if (counts[i] == 0) continue
            // Rank by hue weight rather than pixel count alone, so a small vivid subject can still
            // win over a large dull background - which is what a viewer reads as "the colour" of a
            // picture.
            val score = saturationSum[i]
            if (score > bestScore) {
                bestScore = score
                bestBin = i
            }
        }
        if (bestBin < 0) return null

        val hue = (bestBin + 0.5f) / HUE_BINS * 360f
        val saturation = (saturationSum[bestBin] / counts[bestBin]).coerceIn(0.15f, 1f)
        return ColorUtils.HSLToColor(floatArrayOf(hue, saturation, 0.5f))
    }

    // ---------------------------------------------------------------------------------------------
    // Application
    // ---------------------------------------------------------------------------------------------

    /**
     * Applies the palette to an activity's chrome.
     *
     * Views are looked up by id because the same chrome is declared in two different layouts - the
     * shared `activity_base` and the main screen's own layout - and either may be absent.
     *
     * Passing a null [palette] *restores* the colours the theme declares rather than doing nothing.
     * That case is not hypothetical: the feature can be switched off in settings while the main
     * screen is already behind it, and the panels were painted with a plain colour at that point -
     * leaving them would keep the previous palette on screen until the app was restarted.
     *
     * @param palette palette to apply, or null to fall back to the theme's own colours
     * @param tintWindow when false the window keeps whatever is behind it, which is how the custom
     *        background picture stays visible on the main screen
     * @param paintPanels when false the panel backgrounds are left alone, because the frosted-panel
     *        effect owns them: it paints them translucent so the backdrop shows through, and opaque
     *        colours here would cover it up
     */
    fun applyChrome(
        activity: Activity,
        palette: AppPalette?,
        tintWindow: Boolean = true,
        paintPanels: Boolean = true
    ) {
        val panelColor = palette?.panel ?: themeColor(activity, R.attr.appPanelColor)
        // colorOnSurface is a Material attribute: with non-transitive R classes it lives in the
        // library's own R, not in the app's.
        val onSurface = palette?.onSurface
            ?: themeColor(activity, com.google.android.material.R.attr.colorOnSurface)
        val background = palette?.background ?: themeColor(activity, R.attr.appBackgroundColor)

        if (tintWindow) {
            try {
                activity.window?.setBackgroundDrawable(ColorDrawable(background))
                activity.window?.statusBarColor = background
                activity.window?.navigationBarColor = background
            } catch (_: Exception) {
                // A window that is already gone simply keeps its previous colours.
            }
        }

        if (!paintPanels) {
            // The frosted-panel effect owns the panel backgrounds here; it paints them translucent so
            // the blurred backdrop shows through, and an opaque colour would cover it up. The title
            // still follows the palette, because those panels are translucent.
            (activity.findViewById<View?>(R.id.toolbar) as? Toolbar)
                ?.setTitleTextColor(onSurface)
            return
        }

        activity.findViewById<View?>(R.id.toolbar)?.let { toolbar ->
            toolbar.setBackgroundColor(panelColor)
            (toolbar as? Toolbar)?.setTitleTextColor(onSurface)
        }
        activity.findViewById<View?>(R.id.tab_group)?.setBackgroundColor(panelColor)
        activity.findViewById<View?>(R.id.byedpi_split_bar)?.setBackgroundColor(panelColor)
        activity.findViewById<View?>(R.id.layout_test)?.setBackgroundColor(panelColor)
        activity.findViewById<View?>(R.id.nav_view)?.setBackgroundColor(panelColor)

        // The quick-action pills are shape drawables: replacing their background would flatten the
        // rounded corners and drop the outline, so they are tinted instead.
        val tint = ColorStateList.valueOf(panelColor)
        activity.findViewById<View?>(R.id.btn_reload_subscription)?.backgroundTintList = tint
        activity.findViewById<View?>(R.id.btn_ping_all)?.backgroundTintList = tint
    }

    /** Reads a colour attribute from the activity's theme, falling back to fully transparent. */
    @ColorInt
    private fun themeColor(context: Context, attr: Int): Int {
        val value = android.util.TypedValue()
        return if (context.theme.resolveAttribute(attr, value, true)) value.data else Color.TRANSPARENT
    }

    // ---------------------------------------------------------------------------------------------
    // Cache keys
    // ---------------------------------------------------------------------------------------------

    /** Identifies the current wallpaper, so changing it refreshes the palette. */
    private fun wallpaperId(context: Context): Int = try {
        WallpaperManager.getInstance(context).getWallpaperId(WallpaperManager.FLAG_SYSTEM)
    } catch (_: Exception) {
        0
    }

    /** A language change rebuilds the resources, so the palette is refreshed with them. */
    private fun localeKey(context: Context): String =
        context.resources.configuration.locales[0]?.toString().orEmpty()
}