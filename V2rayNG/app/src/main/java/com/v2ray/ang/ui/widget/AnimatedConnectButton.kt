package com.v2ray.ang.ui.widget

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.AnimatedVectorDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.google.android.material.card.MaterialCardView
import com.v2ray.ang.R

/**
 * Connect button with a state animation instead of a plain icon swap.
 *
 * States:
 *  - **idle** – circle, neutral colour, power glyph.
 *  - **connecting** – body turns amber, a spinner replaces the glyph, an accent ring sweeps
 *    around the button and the shape starts squaring off.
 *  - **connected** – the shape settles into a rounded square, the colour becomes green and the
 *    check mark draws itself in (AnimatedVectorDrawable trim-path).
 *  - **error** – red, short shake, then back to idle.
 *
 * The body is a [MaterialCardView] rather than a FloatingActionButton: a FAB draws its own
 * elevation above its children, so icon layers placed inside it would be hidden behind the body.
 * With a card the content sits inside and always renders on top, and `cardCornerRadius` doubles as
 * the value to animate for the circle → rounded-square morph.
 *
 * Colours come from the theme (`colorConnect*`), so light and dark are covered by the
 * `values` / `values-night` pairs and can be restyled without touching this class.
 */
class AnimatedConnectButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val body: MaterialCardView
    private val iconLayer: ImageView
    private val checkLayer: ImageView
    private val accentRing: ImageView

    private var spinner: AnimatedVectorDrawable? = null

    private val colorIdle = ContextCompat.getColor(context, R.color.colorConnectIdle)
    private val colorBusy = ContextCompat.getColor(context, R.color.colorConnectBusy)
    private val colorActive = ContextCompat.getColor(context, R.color.colorConnectActive)
    private val colorError = ContextCompat.getColor(context, R.color.colorConnectError)

    private var colorAnimator: ValueAnimator? = null
    private var cornerAnimator: ValueAnimator? = null
    private var ringAnimator: ObjectAnimator? = null

    private var cornerRadiusDp = CORNER_CIRCLE_DP

    /** Colour currently painted on the body; the start point for the next colour animation. */
    private var bodyColor = colorIdle

    @Volatile
    private var state = STATE_IDLE

    init {
        LayoutInflater.from(context).inflate(R.layout.widget_animated_connect_button, this, true)
        body = findViewById(R.id.connect_body)
        iconLayer = findViewById(R.id.connect_icon)
        checkLayer = findViewById(R.id.connect_check)
        accentRing = findViewById(R.id.connect_ring)

        body.setCardBackgroundColor(colorIdle)
        body.setOnClickListener { performClick() }
        body.setOnTouchListener { _, event -> handleTouch(event) }
        applyCornerRadius(CORNER_CIRCLE_DP)
    }

    /** True while the button shows an active connection. */
    val isConnected: Boolean get() = state == STATE_CONNECTED

    /**
     * Called the moment the button is pressed down, before the click is delivered.
     *
     * The reaction has to start here rather than in a click listener: a press that reacts only on
     * release reads as lag, and this hook is also what lets the shock wave leave the button while
     * the finger is still down.
     */
    var onPressed: (() -> Unit)? = null

    private fun handleTouch(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                pressSpring(0.92f)
                onPressed?.invoke()
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> pressSpring(1f)
        }
        return false // let the card handle the click and its ripple
    }

    /** Short scale dip on press, springing back on release. */
    private fun pressSpring(scale: Float) {
        body.animate().cancel()
        body.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(if (scale < 1f) 90L else 260L)
            .setInterpolator(if (scale < 1f) FastOutSlowInInterpolator() else OVERSHOOT)
            .start()
    }

    // -----------------------------------------------------------------------------------------
    // Public state API
    // -----------------------------------------------------------------------------------------

    /** Neutral state: circle with the power glyph. */
    fun showIdle() {
        if (state == STATE_IDLE) return
        state = STATE_IDLE
        stopBusyEffects()
        resetIcon()
        showIcon(R.drawable.ic_connect_power)
        animateColor(colorIdle)
        animateCorner(CORNER_CIRCLE_DP)
    }

    /** Busy state: amber, spinner, sweeping ring, squared-off shape. */
    fun showConnecting() {
        state = STATE_CONNECTING
        stopBusyEffects()
        resetIcon()

        animateColor(colorBusy)
        showIcon(R.drawable.ic_connect_spinner)
        spinner = iconLayer.drawable as? AnimatedVectorDrawable
        spinner?.start()
        startRingSweep()
        animateCorner(CORNER_SQUARE_DP)
    }

    /** Success state: green rounded square with a check mark that draws itself. */
    fun showConnected() {
        state = STATE_CONNECTED
        stopBusyEffects()
        resetIcon()

        animateColor(colorActive)
        animateCorner(CORNER_SQUARE_DP)
        playCheck()
    }

    /** Failure state: red flash and a short shake, then back to [showIdle]. */
    fun showError() {
        state = STATE_ERROR
        stopBusyEffects()
        resetIcon()
        showIcon(R.drawable.ic_connect_power)
        animateColor(colorError)
        animateCorner(CORNER_CIRCLE_DP)
        shake()
        postDelayed({
            if (state == STATE_ERROR) showIdle()
        }, ERROR_HOLD_MS)
    }

    // -----------------------------------------------------------------------------------------
    // Icon layers
    // -----------------------------------------------------------------------------------------

    private fun showIcon(resId: Int) {
        val drawable = ContextCompat.getDrawable(context, resId)
        if (drawable is AnimatedVectorDrawable) drawable.reset()
        iconLayer.setImageDrawable(drawable)
    }

    private fun resetIcon() {
        iconLayer.animate().cancel()
        iconLayer.alpha = 1f
        iconLayer.scaleX = 1f
        iconLayer.scaleY = 1f
        checkLayer.animate().cancel()
        checkLayer.alpha = 0f
        checkLayer.scaleX = 1f
        checkLayer.scaleY = 1f
    }

    /**
     * Draws the check mark in. Animated vectors can only be started once attached, and the layer
     * may not be laid out yet right after a state change, hence the layout listener.
     */
    private fun playCheck() {
        checkLayer.setImageResource(R.drawable.avd_connect_check)
        iconLayer.animate().alpha(0f).setDuration(140L).start()

        checkLayer.doOnNextLayout {
            if (state != STATE_CONNECTED) return@doOnNextLayout
            (checkLayer.drawable as? AnimatedVectorDrawable)?.let { avd ->
                avd.reset()
                avd.start()
            }
            checkLayer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(40L)
                .setDuration(320L)
                .setInterpolator(OVERSHOOT)
                .start()
        }
        checkLayer.alpha = 0f
        checkLayer.scaleX = 0.55f
        checkLayer.scaleY = 0.55f
    }

    // -----------------------------------------------------------------------------------------
    // Busy effects
    // -----------------------------------------------------------------------------------------

    private fun startRingSweep() {
        ringAnimator?.cancel()
        accentRing.alpha = 1f
        accentRing.rotation = 0f
        ringAnimator = ObjectAnimator.ofFloat(accentRing, View.ROTATION, 0f, 360f).apply {
            duration = RING_PERIOD_MS
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            start()
        }
    }

    private fun stopBusyEffects() {
        ringAnimator?.cancel()
        ringAnimator = null
        accentRing.animate().cancel()
        accentRing.alpha = 0f
        accentRing.rotation = 0f
        spinner?.stop()
        spinner = null
    }

    // -----------------------------------------------------------------------------------------
    // Body animation
    // -----------------------------------------------------------------------------------------

    private fun animateColor(target: Int) {
        if (bodyColor == target) return
        colorAnimator?.cancel()
        colorAnimator = ValueAnimator.ofArgb(bodyColor, target).apply {
            duration = COLOR_MS
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener {
                bodyColor = it.animatedValue as Int
                body.setCardBackgroundColor(bodyColor)
            }
            start()
        }
    }

    private fun animateCorner(targetDp: Float) {
        if (cornerRadiusDp == targetDp) return
        cornerAnimator?.cancel()
        cornerAnimator = ValueAnimator.ofFloat(cornerRadiusDp, targetDp).apply {
            duration = SHAPE_MS
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener {
                cornerRadiusDp = it.animatedValue as Float
                applyCornerRadius(cornerRadiusDp)
            }
            start()
        }
    }

    private fun applyCornerRadius(radiusDp: Float) {
        body.radius = radiusDp * resources.displayMetrics.density
    }

    private fun shake() {
        val distance = 6f * resources.displayMetrics.density
        body.animate()
            .translationX(distance).setDuration(50L)
            .withEndAction {
                body.animate().translationX(-distance).setDuration(50L)
                    .withEndAction { body.animate().translationX(0f).setDuration(50L).start() }
                    .start()
            }
            .start()
    }

    private inline fun View.doOnNextLayout(crossinline action: () -> Unit) {
        if (isLaidOut) {
            action()
        } else {
            addOnLayoutChangeListener(object : OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
                ) {
                    v.removeOnLayoutChangeListener(this)
                    action()
                }
            })
        }
    }

    companion object {
        private const val STATE_IDLE = 0
        private const val STATE_CONNECTING = 1
        private const val STATE_CONNECTED = 2
        private const val STATE_ERROR = 3

        /** Half of the 56dp button: a full circle. */
        private const val CORNER_CIRCLE_DP = 28f

        /** ~16dp corners on a 56dp button: a rounded square. */
        private const val CORNER_SQUARE_DP = 17f

        private const val SHAPE_MS = 380L
        private const val COLOR_MS = 280L
        private const val RING_PERIOD_MS = 1100L
        private const val ERROR_HOLD_MS = 1200L

        private val OVERSHOOT = PathInterpolator(0.2f, 1.6f, 0.4f, 1f)
    }
}
