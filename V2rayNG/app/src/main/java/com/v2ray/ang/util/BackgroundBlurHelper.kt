package com.v2ray.ang.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pre-renders a blurred copy of the custom background image into app-private storage.
 * The main UI then just loads the cached file - no realtime RenderEffect.
 */
object BackgroundBlurHelper {

    private const val DIR = "backgrounds"
    private const val ORIGINAL = "custom_bg_original.jpg"
    private const val BLURRED = "custom_bg_blurred.jpg"
    private const val MAX_EDGE = 1600

    fun originalFile(context: Context): File =
        File(File(context.filesDir, DIR).apply { mkdirs() }, ORIGINAL)

    fun blurredFile(context: Context): File =
        File(File(context.filesDir, DIR).apply { mkdirs() }, BLURRED)

    /**
     * Copies the picked image into app storage as the source original.
     * Returns absolute path or null on failure.
     */
    fun importOriginalImage(context: Context, uri: Uri): String? {
        return try {
            val out = originalFile(context)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            } ?: return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(out.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                out.delete()
                return null
            }

            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_URI, out.absolutePath)
            // Invalidate previous blur cache
            blurredFile(context).delete()
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLURRED_PATH, "")
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR_KEY, "")
            out.absolutePath
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import background image", e)
            null
        }
    }

    /**
     * Builds (or reuses) a blurred JPEG for the current original + blur level.
     * @return absolute path of image to display (blurred or original), or null
     */
    fun ensureDisplayImage(context: Context, blurLevel: Int): String? {
        val level = blurLevel.coerceIn(0, 100)
        val original = originalFile(context)
        val storedPath = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_URI).orEmpty()

        val sourceFile = resolveSourceFile(context, original, storedPath)
            ?: return storedPath.takeIf { it.isNotBlank() }

        if (level <= 0) {
            return sourceFile.absolutePath
        }

        val cacheKey = "${sourceFile.absolutePath}|${sourceFile.lastModified()}|$level"
        val prevKey = MmkvManager.decodeSettingsString(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR_KEY).orEmpty()
        val blurred = blurredFile(context)
        if (prevKey == cacheKey && blurred.exists() && blurred.length() > 0L) {
            return blurred.absolutePath
        }

        return try {
            val bmp = decodeDownsampled(sourceFile) ?: return sourceFile.absolutePath
            val blurredBmp = StackBlur.apply(bmp, levelToRadius(level))
            FileOutputStream(blurred).use { fos ->
                blurredBmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            }
            if (blurredBmp !== bmp && !bmp.isRecycled) bmp.recycle()
            if (!blurredBmp.isRecycled) blurredBmp.recycle()
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLURRED_PATH, blurred.absolutePath)
            MmkvManager.encodeSettings(AppConfig.PREF_CUSTOM_BACKGROUND_BLUR_KEY, cacheKey)
            blurred.absolutePath
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to build blurred background", e)
            sourceFile.absolutePath
        }
    }

    private fun resolveSourceFile(context: Context, original: File, storedPath: String): File? {
        if (original.exists() && original.length() > 0L) return original
        if (storedPath.isNotBlank()) {
            val asFile = File(storedPath)
            if (asFile.exists() && asFile.length() > 0L) return asFile
            if (storedPath.startsWith("content://") || storedPath.startsWith("file:")) {
                return try {
                    val uri = Uri.parse(storedPath)
                    importOriginalImage(context, uri)
                    original.takeIf { it.exists() && it.length() > 0L }
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    /** 0..100 в†’ blur radius 1..40. */
    private fun levelToRadius(level: Int): Int {
        val t = level / 100f
        return (t * t * 40f).roundToInt().coerceIn(1, 40)
    }

    /** Downsampled bitmap for the main background view (prevents OOM on large photos). */
    fun decodeForDisplay(file: File): Bitmap? = decodeDownsampled(file)

    private fun decodeDownsampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        while (maxDim / sample > MAX_EDGE) {
            sample *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return if (decoded.config == Bitmap.Config.ARGB_8888 && decoded.isMutable) {
            decoded
        } else {
            val copy = decoded.copy(Bitmap.Config.ARGB_8888, true)
            decoded.recycle()
            copy
        }
    }
}
