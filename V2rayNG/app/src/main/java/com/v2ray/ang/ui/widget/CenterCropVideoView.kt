package com.v2ray.ang.ui.widget

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlin.math.max

/**
 * Plays a background video the way an `ImageView` with `scaleType="centerCrop"` shows a picture.
 *
 * `VideoView` cannot do this: it always letterboxes the video inside its bounds, so a portrait video
 * on a taller screen leaves bars instead of filling it. A `TextureView` can be given an arbitrary
 * transform, so the video is scaled up until it covers the view and the overflow is cropped - which
 * is exactly what `centerCrop` means, and makes the video fill the screen the same way the photo
 * background does.
 *
 * A `TextureView` is used rather than a `SurfaceView` for a second reason: its content goes through
 * the normal rendering pipeline, so [captureFrame] can read frames back to build the live panel blur,
 * and a `RenderEffect` applied to an ancestor (the drawer-open blur) affects it too. A `SurfaceView`
 * would punch a hole through both.
 */
class CenterCropVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    private var player: MediaPlayer? = null
    private var surface: Surface? = null

    /** Set before the surface exists; played as soon as it is available. */
    private var pendingUri: Uri? = null
    private var looping = true

    private var videoWidth = 0
    private var videoHeight = 0

    /** Kept so a transform that arrives before the view is measured is not lost. */
    private val transformMatrix = Matrix()

    private val videoSizeListener = MediaPlayer.OnVideoSizeChangedListener { _, width, height ->
        videoWidth = width
        videoHeight = height
        applyCenterCropTransform()
    }

    init {
        surfaceTextureListener = this
        // The video fills the screen completely, so it can be treated as opaque: that lets the
        // compositor skip blending it with whatever is behind.
        isOpaque = true
    }

    // ---------------------------------------------------------------------------------------------
    // Playback
    // ---------------------------------------------------------------------------------------------

    /** Starts [uri], looping by default. Safe to call before the surface is ready. */
    fun setVideoUri(uri: Uri, loop: Boolean = true) {
        looping = loop
        pendingUri = uri
        if (isAvailable) {
            prepareAndStart(uri)
        }
    }

    fun start() {
        try {
            player?.takeIf { !it.isPlaying }?.start()
        } catch (e: IllegalStateException) {
            LogUtil.e(AppConfig.TAG, "Failed to resume background video", e)
        }
    }

    /** Stops playback and releases the player. The view can be reused by calling [setVideoUri] again. */
    fun stopPlayback() {
        pendingUri = null
        releasePlayer()
    }

    private fun releasePlayer() {
        try {
            player?.setOnVideoSizeChangedListener(null)
            player?.setOnPreparedListener(null)
            player?.setOnErrorListener(null)
            player?.stop()
        } catch (_: Exception) {
            // Already stopped or in an invalid state; releasing below is what matters.
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        videoWidth = 0
        videoHeight = 0
    }

    private fun prepareAndStart(uri: Uri) {
        releasePlayer()
        // Surface first: setSurface() only works once the TextureView actually has one.
        val target = surface ?: return

        try {
            val mp = MediaPlayer()
            mp.setSurface(target)
            mp.isLooping = looping
            // Video without sound: this is a background, and it must not fight the app's audio focus.
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener(videoSizeListener)
            mp.setOnPreparedListener { prepared ->
                // Looping is re-applied here: setting it before preparation is ignored on some builds.
                prepared.isLooping = looping
                prepared.start()
                applyCenterCropTransform()
            }
            mp.setOnErrorListener { _, what, extra ->
                LogUtil.e(AppConfig.TAG, "Background video error what=$what extra=$extra")
                true
            }
            mp.setDataSource(context, uri)
            mp.prepareAsync()
            player = mp
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to start background video", e)
            releasePlayer()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // SurfaceTextureListener
    // ---------------------------------------------------------------------------------------------

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture)
        pendingUri?.let { prepareAndStart(it) }
        applyCenterCropTransform()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        applyCenterCropTransform()
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        // The player holds the old surface, so it has to go before the texture does. The URI is
        // remembered, so a later surface (rotation, returning to the screen) resumes playback.
        val resumeUri = pendingUri
        releasePlayer()
        surface?.release()
        surface = null
        pendingUri = resumeUri
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    // ---------------------------------------------------------------------------------------------
    // Geometry
    // ---------------------------------------------------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCenterCropTransform()
    }

    /**
     * Scales the video so it covers the view, then centres it - `centerCrop`.
     *
     * The larger of the two ratios is used, which is what guarantees coverage: one axis matches
     * exactly and the other overflows and is cropped by the view bounds.
     */
    private fun applyCenterCropTransform() {
        val viewW = width
        val viewH = height
        if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val scale = max(
            viewW.toFloat() / videoWidth,
            viewH.toFloat() / videoHeight
        )
        transformMatrix.reset()
        transformMatrix.setScale(scale, scale)
        transformMatrix.postTranslate(
            (viewW - videoWidth * scale) / 2f,
            (viewH - videoHeight * scale) / 2f
        )
        setTransform(transformMatrix)
    }

    /**
     * Reads the current frame back at the requested size.
     *
     * Used to build the live panel blur while a video is playing. The returned bitmap is a fresh
     * allocation owned by the caller, or null when the surface is not ready yet - which is normal
     * for the first frames after a background switch.
     */
    fun captureFrame(targetWidth: Int, targetHeight: Int): android.graphics.Bitmap? {
        if (!isAvailable || targetWidth <= 0 || targetHeight <= 0) return null
        return try {
            getBitmap(targetWidth, targetHeight)
        } catch (e: Throwable) {
            // getBitmap can throw when the surface is torn down mid-call; a missed frame is fine.
            null
        }
    }
}