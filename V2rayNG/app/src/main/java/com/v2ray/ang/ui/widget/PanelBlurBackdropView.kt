package com.v2ray.ang.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws the frosted wallpaper inside the translucent panels, plus the shock wave that runs through
 * them when the connect button is pressed.
 *
 * It is a real [ImageView] on purpose. The panels have to show exactly the same picture, at exactly
 * the same scale and offset, as the background - and an ImageView's `ScaleType` handling (its own
 * `configureBounds` / `imageMatrix`) is what produces that mapping. Re-implementing the maths for a
 * shader is what kept the backdrop slightly off; by using an ImageView with the same `scaleType`
 * and the same content the two are guaranteed to agree.
 *
 * Two bitmaps are held: the blurred backdrop that is normally visible, and a sharper copy of the
 * same picture with identical dimensions. A press sends an expanding ring across the panels, and
 * inside that ring the sharper copy shows through - so the glass appears to clear as the wave passes
 * and then frost back over. Both bitmaps share one geometry, so the ring lines up with what is
 * underneath without any extra maths.
 *
 * Unlike the background this view is not drawn normally: [regions] lists the panel crops, and the
 * bitmap is painted once per crop with the canvas clipped to it. Keeping one bitmap for the whole
 * screen (rather than a copy per panel) is what keeps the memory cost flat.
 */
class PanelBlurBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    /** One panel crop, in this view's coordinate space. */
    class Region {
        var left = 0f
        var top = 0f
        var right = 0f
        var bottom = 0f
        var radius = 0f

        fun isEmpty(): Boolean = right <= left || bottom <= top
    }

    private val regions = ArrayList<Region>()
    private val clipPath = Path()
    private val ringPath = Path()
    private val rect = RectF()

    private var hasContent = false

    /** Sharper copy of the backdrop; the shock wave reveals it inside its ring. */
    private var clearBitmap: Bitmap? = null

    private val wavePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private var waveAnimator: ValueAnimator? = null

    /** 0..1 while the wave travels, negative when idle. */
    private var waveProgress = -1f
    private var waveCenterX = 0f
    private var waveCenterY = 0f
    private var waveMaxRadius = 1f

    private val density = resources.displayMetrics.density

    init {
        // The view must not intercept touches: it covers the whole content area.
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Stays VISIBLE: the backdrop is only painted inside the panel crops (see onDraw), so the
        // rest of the screen keeps showing the real background. An INVISIBLE view would never be
        // drawn at all, which is what silently disabled the effect.
    }

    /**
     * Sets the two layers to reveal.
     *
     * @param bitmap the blurred backdrop, drawn everywhere inside the panels
     * @param clear a sharper copy with identical dimensions, revealed by the wave; may be null, in
     *        which case waves are simply not drawn
     */
    fun setBackdrop(bitmap: Bitmap?, clear: Bitmap? = null) {
        clearBitmap = clear
        if (bitmap == null) {
            setImageDrawable(null)
        } else {
            setImageDrawable(BitmapDrawable(resources, bitmap))
        }
        refreshContentFlag()
    }

    /** Returns the bitmap currently used as the backdrop, if any. */
    fun backdropBitmap(): Bitmap? = (drawable as? BitmapDrawable)?.bitmap

    /** Replaces the crop list; regions are expected back-to-front. */
    fun setRegions(newRegions: List<Region>) {
        regions.clear()
        regions.addAll(newRegions)
        refreshContentFlag()
    }

    /** True when a wave can actually be drawn. */
    fun canWave(): Boolean = clearBitmap != null && hasContent

    /**
     * Sends a shock wave through the panels from the given point (in this view's coordinates).
     *
     * Safe to call repeatedly: a wave already in flight is replaced by the new one, so hammering the
     * button restarts the ripple instead of stacking animators.
     */
    fun triggerWave(centerX: Float, centerY: Float) {
        if (!canWave() || width <= 0 || height <= 0) return

        waveAnimator?.cancel()
        waveAnimator = null

        waveCenterX = centerX
        waveCenterY = centerY
        /** Longest distance to a corner, so the ring always clears the whole view. */
        waveMaxRadius = ShockWaveSpec.maxRadius(centerX, centerY, width, height)
        waveProgress = 0f

        waveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ShockWaveSpec.DURATION_MS
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener {
                waveProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (waveAnimator === animation) {
                        waveProgress = -1f
                        waveAnimator = null
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    /** Stops any wave in flight. */
    fun cancelWave() {
        waveAnimator?.cancel()
        waveAnimator = null
        waveProgress = -1f
        invalidate()
    }

    /** Clears everything. */
    fun release() {
        cancelWave()
        regions.clear()
        setImageDrawable(null)
        clearBitmap = null
        hasContent = false
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelWave()
        super.onDetachedFromWindow()
    }

    private fun refreshContentFlag() {
        hasContent = drawable != null && regions.any { !it.isEmpty() }
        invalidate()
    }

    /**
     * Paints every crop with the ImageView machinery, then the wave on top.
     *
     * [super.onDraw] is an ordinary ImageView draw, so each crop is painted with the configured
     * `ScaleType` and the view's own `imageMatrix` - the identical mapping the background uses. The
     * wave layer reuses that same `imageMatrix`, which is what keeps it in register with the layer
     * below it.
     */
    override fun onDraw(canvas: Canvas) {
        if (!hasContent) return
        // ImageView.onDraw() reaches for the parent's scroll offsets; without a parent it throws.
        if (parent == null || !isAttachedToWindow) return

        val clear = clearBitmap
        val progress = waveProgress

        for (region in regions) {
            if (region.isEmpty()) continue
            rect.set(region.left, region.top, region.right, region.bottom)
            // Nothing to do for a crop that is entirely off-screen (the drawer, mostly).
            if (!rect.intersects(0f, 0f, width.toFloat(), height.toFloat())) continue

            clipPath.reset()
            val r = min(region.radius, min(rect.width(), rect.height()) / 2f)
            if (r > 0f) {
                clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
            } else {
                clipPath.addRect(rect, Path.Direction.CW)
            }

            // Base layer: the frosted glass.
            canvas.save()
            canvas.clipPath(clipPath)
            super.onDraw(canvas)
            canvas.restore()

            if (clear == null || progress < 0f) continue

            // Wave layer: an expanding ring of clear glass. The two circles with an even-odd fill
            // leave the middle hollow, so only the band itself is painted.
            val outer = progress * waveMaxRadius
            val band = max(ShockWaveSpec.MIN_BAND_DP * density, outer * ShockWaveSpec.BAND_FRACTION)
            val inner = max(0f, outer - band)

            // Most panels are nowhere near the ring at any given moment; skipping them here saves
            // drawing the (much larger) clear layer for the whole list on every frame of the wave.
            if (!rect.intersects(
                    waveCenterX - outer, waveCenterY - outer,
                    waveCenterX + outer, waveCenterY + outer
                )
            ) {
                continue
            }

            ringPath.reset()
            ringPath.fillType = Path.FillType.EVEN_ODD
            ringPath.addCircle(waveCenterX, waveCenterY, outer, Path.Direction.CW)
            if (inner > 0f) {
                ringPath.addCircle(waveCenterX, waveCenterY, inner, Path.Direction.CW)
            }

            // Fades in as the ring leaves the button and out as it dies at the edges, so it never
            // pops into existence or vanishes abruptly.
            wavePaint.alpha = (sin(progress * Math.PI) * ShockWaveSpec.PANEL_ALPHA).toInt().coerceIn(0, 255)

            canvas.save()
            canvas.clipPath(clipPath)          // stay inside this panel
            canvas.clipPath(ringPath)          // and inside the travelling ring
            canvas.drawBitmap(clear, imageMatrix, wavePaint)
            canvas.restore()
        }
    }

    companion object {
        // Timing and shape live in ShockWaveSpec so this layer and the full-screen overlay stay in
        // step; only what is unique to the panel layer is kept here.
    }
}