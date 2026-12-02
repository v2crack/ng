package com.v2ray.ang.ui.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.v2ray.ang.util.StackBlur
import kotlin.math.max
import kotlin.math.min

/**
 * Frosts the list content that slides underneath the translucent panels.
 *
 * Why this view exists: [PanelBlurBackdropView] shows a blurred copy of the *background*, and it
 * sits below the list, so by itself it can only ever soften the wallpaper. The rows are drawn later
 * and used to shine through the translucent panels perfectly sharp - server names, ping badges,
 * buttons and addresses stayed crisp under the toolbar and the bottom bar, and were fully legible
 * behind the navigation drawer.
 *
 * This view fixes that from the other side of the list. It re-renders the visible rows into small
 * offscreen bitmaps, blurs them, and paints each one back inside its own panel rectangle. Placed
 * between the list and the panels, the result is what a frosted pane should show: the background
 * *and* the content behind it, both softened, with the panel tint on top.
 *
 * Rendering into a downscaled bitmap is what keeps it cheap. A crop is a few tens of thousands of
 * pixels at [DOWNSCALE], and that same downscale is what produces the wide, even blur once the
 * bitmap is stretched back over the panel - so the cost stays low even though it runs per frame.
 */
class PanelContentBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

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
    private var sources: List<RecyclerView> = emptyList()

    /** One reusable offscreen bitmap per region, indexed the same way as [regions]. */
    private val scratch = HashMap<Int, Bitmap>()

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val clipPath = Path()
    private val rect = RectF()
    private val srcRect = Rect()

    /**
     * The layer that paints the frosted background. This view borrows its bitmap *and* its
     * `imageMatrix`.
     *
     * It needs the background because the blurred row copy alone is not opaque: the cards become
     * transparent when panel blur is on, so a copy of them contains only text and button glyphs on
     * empty pixels. Painting that over the still-sharp list would leave the sharp rows visible
     * through the gaps, so the frosted background is drawn first - opaquely, covering the rows - and
     * the blurred content then sits on top of it.
     *
     * Reusing the other view's matrix is what guarantees the two agree pixel for pixel; deriving the
     * mapping again here would inevitably drift from it by a pixel or two.
     */
    private var backdropView: PanelBlurBackdropView? = null

    private var blurRadius = DEFAULT_RADIUS

    /** Fingerprint of what was rendered last, so an idle screen does not re-rasterise every frame. */
    private var lastKey: String? = null
    private var lastRenderAt = 0L

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Purely decorative: nothing is painted outside the panel strips, but onDraw still has to run.
        setWillNotDraw(false)
    }

    /** The layer whose frosted background is reused under the blurred rows. */
    fun setBackdropSource(view: PanelBlurBackdropView?) {
        backdropView = view
        lastKey = null
        invalidate()
    }

    /**
     * Replaces the panel strips to frost, in this view's coordinate space.
     *
     * Invalidate is unconditional, and that is deliberate: the caller fills these regions from a
     * pool, mutating the same objects every pass, so a comparison here would always report "equal"
     * and the view would never repaint. The caller runs this from its pre-draw pass, so the redraw
     * naturally continues while the screen is live - which is also what lets the frost follow a
     * scrolling list and a playing video.
     */
    fun setRegions(newRegions: List<Region>) {
        regions.clear()
        regions.addAll(newRegions)
        if (regions.isEmpty()) lastKey = null
        invalidate()
    }

    /** The lists whose visible rows are re-rendered into the strips. */
    fun setSources(views: List<RecyclerView>) {
        if (sameSources(views)) return
        sources = views.toList()
        lastKey = null
        invalidate()
    }

    /** Blur radius applied at the downscaled size. */
    fun setBlurRadius(radius: Int) {
        val value = radius.coerceIn(0, MAX_RADIUS)
        if (value != blurRadius) {
            blurRadius = value
            lastKey = null
            invalidate()
        }
    }

    fun release() {
        regions.clear()
        sources = emptyList()
        scratch.values.forEach { if (!it.isRecycled) it.recycle() }
        scratch.clear()
        lastKey = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (regions.isEmpty() || sources.isEmpty()) return
        if (parent == null || !isAttachedToWindow || width <= 0 || height <= 0) return

        // The strips only need refreshing while the list actually moves; when it is still, the last
        // render is reused and only re-done occasionally so live values (ping badges) catch up.
        val key = buildKey()
        val now = android.os.SystemClock.uptimeMillis()
        val needsRender = key != lastKey || now - lastRenderAt > IDLE_REFRESH_MS
        if (needsRender) {
            lastKey = key
            lastRenderAt = now
        }

        for ((index, region) in regions.withIndex()) {
            if (region.isEmpty()) continue
            rect.set(region.left, region.top, region.right, region.bottom)
            if (!rect.intersects(0f, 0f, width.toFloat(), height.toFloat())) continue

            val w = (region.right - region.left).toInt()
            val h = (region.bottom - region.top).toInt()
            if (w <= 0 || h <= 0) continue

                        val bitmap = obtainScratch(index, w, h) ?: continue
            if (needsRender) {
                renderStrip(bitmap, region, w, h)
                if (blurRadius > 0) StackBlur.apply(bitmap, blurRadius)
            }

            // The clip is NOT optional. Most panels are plain rectangles with a zero corner radius,
            // and without a clip the frosted background below would be painted across the whole
            // view instead of inside this strip - which is what made the whole screen look blurred
            // and the panels appear to vanish.
            clipPath.reset()
            val r = min(region.radius, min(rect.width(), rect.height()) / 2f)
            if (r > 0f) {
                clipPath.addRoundRect(rect, r, r, Path.Direction.CW)
            } else {
                clipPath.addRect(rect, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)

            // Frosted background first: it covers the still-sharp rows underneath, which the blurred
            // copy cannot hide on its own because the cards are transparent.
            drawBackdrop(canvas)

            srcRect.set(0, 0, bitmap.width, bitmap.height)
            canvas.drawBitmap(bitmap, srcRect, rect, paint)
            canvas.restore()
        }
    }

    /**
     * Paints the shared frosted background over the current clip.
     *
     * The bitmap is drawn with the backdrop view's own `imageMatrix`, so the picture lands exactly
     * where that layer puts it. This is what keeps the two layers aligned instead of showing the
     * wallpaper twice at slightly different offsets.
     */
    private fun drawBackdrop(canvas: Canvas) {
        val source = backdropView ?: return
        if (!source.isAttachedToWindow) return
        val backdrop = source.backdropBitmap() ?: return
        if (backdrop.isRecycled) return
        canvas.drawBitmap(backdrop, source.imageMatrix, paint)
    }

    override fun onDetachedFromWindow() {
        scratch.values.forEach { if (!it.isRecycled) it.recycle() }
        scratch.clear()
        super.onDetachedFromWindow()
    }

    /** Returns the offscreen buffer for [index], resized to the strip if needed. */
    private fun obtainScratch(index: Int, w: Int, h: Int): Bitmap? {
        val bw = max(1, w / DOWNSCALE)
        val bh = max(1, h / DOWNSCALE)
        val existing = scratch[index]
        if (existing != null && !existing.isRecycled && existing.width == bw && existing.height == bh) {
            return existing
        }
        existing?.let { if (!it.isRecycled) it.recycle() }
        return try {
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { scratch[index] = it }
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /**
     * Draws the visible rows into [bitmap] at [DOWNSCALE].
     *
     * The canvas is translated so the strip's top-left corner becomes the bitmap origin, which is
     * what makes the rendered content line up pixel-for-pixel with what the panel covers.
     */
    private fun renderStrip(bitmap: Bitmap, region: Region, w: Int, h: Int) {
        bitmap.eraseColor(0)
        val target = Canvas(bitmap)
        target.scale(1f / DOWNSCALE, 1f / DOWNSCALE)

        val viewLocation = IntArray(2)
        getLocationInWindow(viewLocation)
        val stripLeft = region.left + viewLocation[0]
        val stripTop = region.top + viewLocation[1]

        val sourceLocation = IntArray(2)
        val childLocation = IntArray(2)
        for (source in sources) {
            if (!source.isShown || source.width <= 0 || source.height <= 0) continue

            // Skip lists that cannot reach this strip at all.
            source.getLocationInWindow(sourceLocation)
            if (sourceLocation[1] > stripTop + h) continue
            if (sourceLocation[1] + source.height < stripTop) continue

            target.save()
            target.translate(
                (sourceLocation[0] - stripLeft).toFloat(),
                (sourceLocation[1] - stripTop).toFloat()
            )
            source.draw(target)
            target.restore()
        }
    }

    /** Cheap fingerprint of the list state: any scroll or content move changes it. */
    private fun buildKey(): String {
        val sb = StringBuilder(regions.size * 24 + sources.size * 24)
        for (region in regions) {
            sb.append(region.left).append(',').append(region.top)
                .append(',').append(region.right).append(',').append(region.bottom).append(';')
        }
        for (source in sources) {
            if (!source.isShown) continue
            sb.append(source.computeVerticalScrollOffset())
                .append(':').append(source.computeHorizontalScrollOffset())
                .append(':').append(source.childCount)
                .append(':').append(source.hashCode())
                .append(';')
        }
        return sb.toString()
    }

    private fun sameSources(views: List<RecyclerView>): Boolean {
        if (views.size != sources.size) return false
        for (i in views.indices) {
            if (views[i] !== sources[i]) return false
        }
        return true
    }

    companion object {
        /**
         * How much the strip is reduced before blurring. 5 keeps a 1080 px strip at 216 px, so only
         * a few thousand pixels are rasterised and blurred per crop per frame - and the upscale
         * supplies most of the softening for free.
         */
        private const val DOWNSCALE = 5

        private const val DEFAULT_RADIUS = 3
        private const val MAX_RADIUS = 14

        /** While the list is still, re-render at least this often so live badges keep up. */
        private const val IDLE_REFRESH_MS = 400L
    }
}