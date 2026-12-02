package com.v2ray.ang.ui.widget

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * Text that can gain a dark rim around its letters.
 *
 * Needed because a card can be transparent over a bright wallpaper: the theme's ink is chosen for
 * the app palette, not for the picture, so white text on a pale photo disappears. The rim keeps the
 * theme colour - the layout looks the same on every normal background - and appears only where it
 * has to.
 *
 * Implemented as a zero-offset shadow rather than a stroked second pass: redrawing the same Layout
 * with a stroked paint produced a doubled, offset copy of the glyphs on the small chip texts.
 */
class OutlinedTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    /** Rim thickness in pixels; 0 removes the rim entirely. */
    var outlineWidth: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            applyOutline()
        }

    private fun applyOutline() {
        if (outlineWidth > 0f) {
            // A shadow with no offset grows evenly around every glyph, which reads as an outline.
            setShadowLayer(outlineWidth, 0f, 0f, Color.BLACK)
        } else {
            setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
        invalidate()
    }
}
