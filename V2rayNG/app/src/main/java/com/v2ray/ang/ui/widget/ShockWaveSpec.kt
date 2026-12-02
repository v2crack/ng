package com.v2ray.ang.ui.widget

/**
 * Shared description of the shock wave that runs when the connect button is pressed.
 *
 * The wave is drawn in two places at once - the glass of the panels clears, and a ring of light
 * sweeps across the whole app - so both parts have to agree on timing and shape. Keeping the numbers
 * here is what stops the two halves from drifting apart.
 */
internal object ShockWaveSpec {

    /** How long one wave takes to cross the screen, in milliseconds. */
    const val DURATION_MS = 560L

    /** Thickness of the ring as a fraction of its current radius. */
    const val BAND_FRACTION = 0.22f

    /** Lower bound for the ring thickness, so it stays visible close to the button. */
    const val MIN_BAND_DP = 64f

    /** Peak opacity of the clearing layer inside the panels. */
    const val PANEL_ALPHA = 235f

    /** Peak opacity of the light ring drawn over the whole app. */
    const val OVERLAY_ALPHA = 92

    /** Distance to the farthest corner, so the ring always covers the screen. */
    fun maxRadius(centerX: Float, centerY: Float, width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return 1f
        val dx = maxOf(centerX, width - centerX).coerceAtLeast(0f)
        val dy = maxOf(centerY, height - centerY).coerceAtLeast(0f)
        return kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
    }
}