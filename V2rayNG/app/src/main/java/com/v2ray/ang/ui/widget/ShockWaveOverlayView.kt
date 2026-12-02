package com.v2ray.ang.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.max
import kotlin.math.sin

/**
 * Draws the shock wave over the whole app, not just over the panels.
 *
 * This is a sibling of the backdrop view rather than part of it, because the wave has to sweep
 * across the toolbar, the tabs, the list and the buttons - everything - while the backdrop is
 * clipped to the panel shapes by design.
 *
 * The ring is a [RadialGradient] with a transparent middle, so it reads as a soft band of light
 * travelling outwards instead of a hard outline. It is drawn with the accent colour at low opacity,
 * which keeps it visible over both the dark cards and a photo background without drowning either.
 *
 * The view is transparent everywhere except the ring and never takes focus or touches.
 */
class ShockWaveOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.DITHER_FLAG).apply { isAntiAlias = true }
    private val ringPath = Path()
    private val gradientColors = IntArray(6)
    private val gradientStops = floatArrayOf(0f, 0.35f, 0.5f, 0.68f, 0.86f, 1f)

    private var animator: ValueAnimator? = null
    private var progress = -1f
    private var centerX = 0f
    private var centerY = 0f
    private var maxRadius = 1f
    private var shader: RadialGradient? = null

    private val density = resources.displayMetrics.density
    private val accent = Color.WHITE

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Purely decorative: nothing is painted until a wave runs.
        setWillNotDraw(false)
    }

    /** True while a wave is travelling. */
    val isRunning: Boolean get() = progress >= 0f

    /**
     * Starts a wave from the given point, in this view's coordinates.
     *
     * Re-entrant on purpose: pressing again restarts the ripple from the new point instead of
     * stacking animators, which is what makes rapid taps feel responsive rather than laggy.
     */
    fun trigger(centerX: Float, centerY: Float) {
        if (width <= 0 || height <= 0) return

        animator?.cancel()
        this.centerX = centerX
        this.centerY = centerY
        maxRadius = ShockWaveSpec.maxRadius(centerX, centerY, width, height)
        progress = 0f

        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ShockWaveSpec.DURATION_MS
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) {
                        animator = null
                        progress = -1f
                        invalidate()
                    }
                }
            })
            start()
        }
        invalidate()
    }

    fun cancel() {
        animator?.cancel()
        animator = null
        progress = -1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = progress
        if (p < 0f || width <= 0 || height <= 0) return

        val outer = p * maxRadius
        if (outer <= 0f) return
        val band = max(ShockWaveSpec.MIN_BAND_DP * density, outer * ShockWaveSpec.BAND_FRACTION)
        val inner = max(0f, outer - band)

        // Fades in as the ring leaves the button, out as it reaches the edges - so it never pops
        // into existence and never disappears abruptly.
        val fade = sin(p * Math.PI).toFloat().coerceIn(0f, 1f)
        val alpha = (ShockWaveSpec.OVERLAY_ALPHA * fade).toInt().coerceIn(0, 255)
        if (alpha <= 0) return

        // A soft band: transparent core, bright middle, fading outer edge.
        gradientColors[0] = Color.TRANSPARENT
        gradientColors[1] = Color.TRANSPARENT
        gradientColors[2] = withAlpha(alpha / 2)
        gradientColors[3] = withAlpha(alpha)
        gradientColors[4] = withAlpha(alpha / 3)
        gradientColors[5] = Color.TRANSPARENT
        shader = RadialGradient(
            centerX, centerY, outer,
            gradientColors, gradientStops, Shader.TileMode.CLAMP
        )
        paint.shader = shader

        // Filled circle carrying the gradient; the gradient itself makes the middle hollow.
        ringPath.reset()
        ringPath.addCircle(centerX, centerY, outer, Path.Direction.CW)
        canvas.drawPath(ringPath, paint)
    }

    private fun withAlpha(a: Int): Int = (accent and 0x00FFFFFF) or ((a.coerceIn(0, 255)) shl 24)
}