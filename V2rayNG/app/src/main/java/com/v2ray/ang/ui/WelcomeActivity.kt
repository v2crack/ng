package com.v2ray.ang.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.button.MaterialButton
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.AppFontHelper
import com.v2ray.ang.util.BackgroundBlurHelper
import com.v2ray.ang.util.DynamicColorHelper
import com.v2ray.ang.util.UiButtonsManager

/** First-run setup; choices are committed only when the user finishes. */
class WelcomeActivity : BaseActivity() {
    companion object {
        const val DONE = "welcome_completed_v1"
        const val THEMES_ONLY = "themes_only"
    }
    private var page = 0
    private var language = "auto"
    private var font = AppFontHelper.FONT_RUSSO_ONE
    private var columns = true
    private var theme = "classic"
    private var themesOnly = false
    private lateinit var pageScroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var next: MaterialButton
    private lateinit var back: TextView
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val white = Color.rgb(242, 242, 245)
    private val muted = Color.rgb(170, 171, 180)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themesOnly = intent.getBooleanExtra(THEMES_ONLY, false)
        page = savedInstanceState?.getInt("page") ?: if (themesOnly) 2 else 0
        language = savedInstanceState?.getString("language") ?: (MmkvManager.decodeSettingsString(AppConfig.PREF_LANGUAGE) ?: "auto")
        font = savedInstanceState?.getString("font") ?: AppFontHelper.currentFontKey().takeUnless { it == AppFontHelper.FONT_CUSTOM }.orEmpty().ifBlank { AppFontHelper.FONT_SYSTEM }
        columns = savedInstanceState?.getBoolean("columns") ?: MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, true)
        theme = savedInstanceState?.getString("theme") ?: (MmkvManager.decodeSettingsString("pref_ready_theme") ?: "classic")
        render(entering = savedInstanceState == null)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page", page); outState.putString("language", language); outState.putString("font", font)
        outState.putBoolean("columns", columns); outState.putString("theme", theme)
        super.onSaveInstanceState(outState)
    }
    private fun bg(color: Int, stroke: Int = Color.TRANSPARENT, radius: Int = 14) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(1), stroke)
    }
    private fun text(value: String, size: Float, color: Int = white, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun margin(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun tr(id: Int): String {
        val selected = if (language == "auto") java.util.Locale.getDefault() else java.util.Locale.forLanguageTag(language.replace("-r", "-"))
        val config = android.content.res.Configuration(resources.configuration).apply { setLocale(selected) }
        return createConfigurationContext(config).getString(id)
    }
    private fun render(direction: Int = 0, entering: Boolean = false, keepScroll: Boolean = false) {
        val scrollPosition = if (keepScroll) pageScroll.scrollY else 0
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(16, 17, 20)); setPadding(dp(24), dp(20), dp(24), dp(20)) }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            view.setPadding(dp(24), dp(20) + bars.top, dp(24), dp(20) + bars.bottom)
            insets
        }
        val scroll = ScrollView(this).apply { isFillViewport = false; clipToPadding = false }
        pageScroll = scroll
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        next = MaterialButton(this).apply { isAllCaps = false; cornerRadius = dp(12); textSize = 16f; backgroundTintList = ColorStateList.valueOf(white); setTextColor(Color.rgb(20,20,22)) }
        footer.addView(next, LinearLayout.LayoutParams(-1, dp(56)))
        back = text(tr(R.string.welcome_back), 14f, muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(4)); setOnClickListener { if (page > 0 && !themesOnly) { page--; render(direction = -1) } else finish() } }
        footer.addView(back, margin()); root.addView(footer); setContentView(root)
        content.addView(text(if (themesOnly) "V2CRACKNG  /  THEMES" else "V2CRACKNG  /  0${page + 1}", 12f, muted, true), margin(4, 24))
        when (page) { 0 -> languagePage(); 1 -> layoutPage(); else -> themesPage() }
        back.visibility = if (page == 0 && !themesOnly) View.INVISIBLE else View.VISIBLE
        next.text = tr(if (page == 2) R.string.welcome_finish else R.string.welcome_next)
        next.setOnClickListener { if (page < 2) { page++; render(direction = 1) } else applyChoices() }
        if (scrollPosition != 0) scroll.post { scroll.scrollTo(0, scrollPosition) }
        val animatedView = if (entering || keepScroll) root else content
        animateAppearance(
            animatedView,
            x = dp(28) * direction.toFloat(),
            y = if (entering) dp(18).toFloat() else 0f,
            duration = if (keepScroll) 160L else 280L,
        )
    }

    private fun animateAppearance(view: View, x: Float = 0f, y: Float = 0f, duration: Long = 220L) {
        if (android.os.Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return
        view.alpha = 0f
        view.translationX = x
        view.translationY = y
        view.animate().alpha(1f).translationX(0f).translationY(0f)
            .setDuration(duration).setInterpolator(DecelerateInterpolator()).start()
    }
    private fun heading(title: Int, description: Int) {
        content.addView(text(tr(title), 28f, white, true), margin(0, 8))
        content.addView(text(tr(description), 15f, muted), margin(0, 24))
    }
    private fun choice(label: String, detail: String, selected: Boolean, previewFont: Typeface? = null, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = bg(Color.rgb(30,31,35), if (selected) white else Color.rgb(62,63,70))
            isClickable = true; isFocusable = true; setOnClickListener { onClick(); render(keepScroll = true) }
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(text(label, 17f, white, true).apply { if (previewFont != null) typeface = previewFont })
        if (detail.isNotBlank()) labels.addView(text(detail, 13f, muted), margin(3))
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(text(if (selected) "●" else "○", 20f, if (selected) white else muted))
        content.addView(row, margin(0, 10))
    }
    private fun languagePage() {
        heading(R.string.welcome_title, R.string.welcome_language_desc)
        listOf("auto" to tr(R.string.welcome_system), "ru" to "Русский", "en" to "English", "zh-rCN" to "简体中文", "zh-rTW" to "繁體中文", "vi" to "Tiếng Việt", "fa" to "فارسی", "ar" to "العربية", "bn" to "বাংলা", "bqi-rIR" to "بختیاری").forEach { (id, label) ->
            choice(label, "", language == id) { language = id }
        }
    }
    private fun layoutPage() {
        heading(R.string.welcome_layout_title, R.string.welcome_layout_desc)
        content.addView(text(tr(R.string.welcome_font), 13f, muted, true), margin(0, 8))
        listOf(Triple(AppFontHelper.FONT_RUSSO_ONE, "Russo One", R.font.russoone), Triple(AppFontHelper.FONT_GOOGLE_SANS, "Google Sans", R.font.google_sans), Triple(AppFontHelper.FONT_SYSTEM, tr(R.string.welcome_system), 0)).forEach { (id, label, res) ->
            choice(label, tr(R.string.welcome_font_sample), font == id, if (res == 0) Typeface.create("sans-serif", Typeface.NORMAL) else ResourcesCompat.getFont(this, res)) { font = id }
        }
        content.addView(text(tr(R.string.welcome_columns), 13f, muted, true), margin(14, 8))
        choice(tr(R.string.welcome_two_columns), tr(R.string.welcome_compact), columns) { columns = true }
        choice(tr(R.string.welcome_one_column), tr(R.string.welcome_roomy), !columns) { columns = false }
    }
    private fun themesPage() {
        heading(R.string.welcome_themes_title, R.string.welcome_themes_desc)
        val selectors = mutableMapOf<String, ImageView>()
        listOf(Triple("classic", R.string.welcome_theme_classic, ""), Triple("forest", R.string.welcome_theme_forest, "forest.jpg"), Triple("sunset", R.string.welcome_theme_sunset, "sunset.jpg"), Triple("anime", R.string.welcome_theme_anime, "anime.jpg")).forEach { (id, label, image) ->
            val card = FrameLayout(this).apply { background = bg(Color.rgb(35,36,42)); clipToOutline = true; isClickable = true; isFocusable = true; contentDescription = tr(label); isSelected = theme == id }
            if (image.isNotEmpty()) {
                val bitmap = assets.open("themes/$image").use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 }) }
                card.addView(ImageView(this).apply { setImageBitmap(bitmap); scaleType = ImageView.ScaleType.CENTER_CROP; imageAlpha = 150 }, FrameLayout.LayoutParams(-1, -1))
            }
            card.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, 0xDD000000.toInt())) }, FrameLayout.LayoutParams(-1,-1))
            card.addView(text(tr(label), 19f, white, true), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                marginStart = dp(16)
                bottomMargin = dp(14)
            })
            val selector = ImageView(this).apply {
                setImageResource(R.drawable.ic_theme_check_circle)
                imageTintList = ColorStateList.valueOf(white)
                visibility = if (theme == id) View.VISIBLE else View.INVISIBLE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            card.addView(selector, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12)
                marginEnd = dp(12)
            })
            selectors[id] = selector
            card.setOnClickListener {
                if (theme != id) {
                    selectors[theme]?.let { previous ->
                        previous.animate().cancel()
                        previous.visibility = View.INVISIBLE
                        (previous.parent as View).isSelected = false
                    }
                    theme = id
                    card.isSelected = true
                    selector.visibility = View.VISIBLE
                    animateAppearance(selector, y = dp(6).toFloat())
                }
            }
            content.addView(card, LinearLayout.LayoutParams(-1, dp(125)).apply { bottomMargin = dp(12) })
        }
    }
    private fun applyChoices() {
        if (!themesOnly) {
            MmkvManager.encodeSettings(AppConfig.PREF_LANGUAGE, language)
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_FONT, font)
            MmkvManager.encodeSettings(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, columns)
            AppFontHelper.invalidateCache(); AppFontHelper.applyAppWide(this)
        }
        if (theme == "classic") {
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, false)
            MmkvManager.encodeSettings(AppConfig.PREF_PANEL_BLUR_ENABLED, false)
            UiButtonsManager.saveProfileTitleTextSize(16); UiButtonsManager.saveProfileDetailsTextSize(11); UiButtonsManager.saveProfileCardHeight(8)
        } else {
            val target = BackgroundBlurHelper.originalFile(this)
            assets.open("themes/$theme.jpg").use { input -> target.outputStream().use { input.copyTo(it) } }
            BackgroundBlurHelper.blurredFile(this).delete()
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_URI, target.absolutePath)
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLURRED_PATH, "")
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR_KEY, "")
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_ENABLED, true)
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR, 0)
            MmkvManager.encodeSettings(AppConfig.PREF_PANEL_BLUR_ENABLED, true)
            MmkvManager.encodeSettings(AppConfig.PREF_PANEL_BLUR_STRENGTH, when (theme) { "forest" -> 70; "sunset" -> 55; else -> 65 })
            MmkvManager.encodeSettings(AppConfig.PREF_DYNAMIC_COLORS_FROM_BACKGROUND, true)
            UiButtonsManager.saveProfileTitleTextSize(if (theme == "anime") 15 else 16)
            UiButtonsManager.saveProfileDetailsTextSize(11); UiButtonsManager.saveProfileCardHeight(if (theme == "forest") 10 else 8)
        }
        DynamicColorHelper.invalidate()
        MmkvManager.encodeSettings("pref_ready_theme", theme)
        MmkvManager.encodeSettings(DONE, true)
        if (themesOnly) {
            com.v2ray.ang.handler.SettingsChangeManager.makeSetupGroupTab()
            finish()
        } else {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
    }
}
