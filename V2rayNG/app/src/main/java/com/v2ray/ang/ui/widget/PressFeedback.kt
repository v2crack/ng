package com.v2ray.ang.ui.widget

import android.animation.TimeInterpolator
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator

/**
 * Press feedback shared by the small floating action chips ("Обновить подписку" / "Проверить пинг").
 *
 * The chips sit above the status bar and, unlike the connect button, have no state of their own:
 * before this they only changed colour after the action had already finished, so a tap that landed
 * on a chip and a tap that missed it looked the same. Three signals are stacked here, so at least
 * one of them is felt even on a device where another one is switched off:
 *
 *  1. **Ripple + overlay** - the drawable on the view's foreground (`fg_pill_press`), which travels
 *     out from the exact touch point and keeps a highlight while the finger is down.
 *  2. **A short scale dip** - the chip shrinks to [PRESSED_SCALE] while held and springs back on
 *     release, which is visible even where ripples are disabled.
 *  3. **Haptic tick** - a light click on press-down. [View.performHapticFeedback] already honours
 *     the system haptics setting and needs no VIBRATE permission.
 *
 * The touch listener returns `false`: it observes presses and leaves the click and the ripple to the
 * framework rather than consuming the gesture.
 */
class PressFeedback private constructor(
    private val view: View,
    private val haptics: Boolean
) : View.OnTouchListener {

    /** Runs on press-down, before the click arrives - used to send the shock wave out of the chip. */
    var onPressed: (() -> Unit)? = null

    private var downAt = 0L

    /**
     * Bumped on every press. A release that was waiting out [MIN_PRESS_MS] checks it before
     * springing back, so a second press starting in the meantime keeps the chip shrunken instead of
     * having the older release restore it under the finger.
     */
    private var pressGeneration = 0

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressGeneration++
                downAt = System.currentTimeMillis()
                scaleTo(PRESSED_SCALE, PRESS_DURATION_MS, null)
                if (haptics) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onPressed?.invoke()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val generation = pressGeneration
                // A quick flick can end within a few milliseconds; holding the shrunken state a
                // little longer makes the dip readable instead of an invisible blink.
                val delay = (MIN_PRESS_MS - (System.currentTimeMillis() - downAt)).coerceAtLeast(0L)
                v.postDelayed({
                    if (generation == pressGeneration) {
                        scaleTo(1f, RELEASE_DURATION_MS, RELEASE_INTERPOLATOR)
                    }
                }, delay)
            }
        }
        return false
    }

    private fun scaleTo(scale: Float, duration: Long, interpolator: TimeInterpolator?) {
        view.animate().cancel()
        view.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(duration)
            .apply { if (interpolator != null) setInterpolator(interpolator) }
            .start()
    }

    companion object {
        /** How far the chip shrinks while held. */
        private const val PRESSED_SCALE = 0.92f

        private const val PRESS_DURATION_MS = 80L
        private const val RELEASE_DURATION_MS = 240L

        /** Shortest time the shrunken state is kept, so even the quickest tap is visible. */
        private const val MIN_PRESS_MS = 90L

        private val RELEASE_INTERPOLATOR = OvershootInterpolator(1.6f)

        /**
         * Attaches the feedback to [view].
         *
         * [onPressed] fires on press-down, which is where the shock wave has to start: reacting only
         * on click would read as lag.
         */
        @JvmOverloads
        fun attach(view: View, haptics: Boolean = true, onPressed: (() -> Unit)? = null): PressFeedback {
            val feedback = PressFeedback(view, haptics)
            feedback.onPressed = onPressed
            view.setOnTouchListener(feedback)
            return feedback
        }
    }
}
