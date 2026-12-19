package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * On-demand screen capturer using MediaProjection + ImageReader.
 * Captures compressed JPEG frames only when requested (e.g. user command or post-action settle)
 * to minimize Gemini API Free Tier token/image quota usage.
 */
internal class ScreenCapturer(
    context: Context,
    projectionResultData: Intent,
    private var screenBounds: Rect,
    private val onProjectionStopped: () -> Unit,
) : AutoCloseable {

    data class Frame(val jpeg: ByteArray, val width: Int, val height: Int)

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(MediaProjectionManager::class.java)!!
    private val projection: MediaProjection =
        manager.getMediaProjection(android.app.Activity.RESULT_OK, projectionResultData)
            ?: error("MediaProjection unavailable")

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var capWidth = 0
    private var capHeight = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            main.post(onProjectionStopped)
        }
    }

    init {
        projection.registerCallback(projectionCallback, main)
        setupDisplay(screenBounds)
    }

    private fun computeSize(bounds: Rect): Pair<Int, Int> {
        val w = bounds.width().coerceAtLeast(1)
        val h = bounds.height().coerceAtLeast(1)
        val longEdge = (270 * maxOf(w, h) / minOf(w, h)) * 2
        return if (w > h) longEdge to 540 else 540 to longEdge
    }

    @Synchronized
    private fun setupDisplay(bounds: Rect) {
        val (w, h) = computeSize(bounds)
        if (w == capWidth && h == capHeight && display != null) return
        capWidth = w
        capHeight = h

        display?.release()
        reader?.close()

        val imgReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = imgReader
        display = projection.createVirtualDisplay(
            "Joyride-Gemini-Screen",
            w,
            h,
            240,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imgReader.surface,
            null,
            main
        )
    }

    fun resize(newBounds: Rect) {
        screenBounds = Rect(newBounds)
        setupDisplay(screenBounds)
    }

    @Synchronized
    fun captureJpeg(quality: Int = 65): Frame? {
        val r = reader ?: return null
        val image = r.acquireLatestImage() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capWidth
            val rawBitmap = Bitmap.createBitmap(
                capWidth + rowPadding / pixelStride,
                capHeight,
                Bitmap.Config.ARGB_8888
            )
            rawBitmap.copyPixelsFromBuffer(buffer)
            val cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(rawBitmap, 0, 0, capWidth, capHeight).also { rawBitmap.recycle() }
            } else {
                rawBitmap
            }
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, quality, out)
            cropped.recycle()
            Frame(out.toByteArray(), capWidth, capHeight)
        } catch (e: Exception) {
            Log.w("Joyride", "Screen capture frame failed", e)
            null
        } finally {
            image.close()
        }
    }

    override fun close() {
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching { projection.stop() }
        display = null
        reader = null
    }
}
