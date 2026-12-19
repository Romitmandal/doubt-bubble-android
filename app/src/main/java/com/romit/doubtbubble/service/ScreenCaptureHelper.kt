package com.romit.doubtbubble.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureHelper(
    context: Context,
    private val onProjectionStopped: () -> Unit
) {

    sealed class CaptureResult {
        data class Success(val filePath: String) : CaptureResult()
        data class Error(val message: String, val needsPermission: Boolean = false) : CaptureResult()
    }

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val projectionManager =
        appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val captureDir = File(appContext.filesDir, DoubtRepository.CAPTURES_DIR_NAME)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDensityDpi = 0

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    private var isCapturing: Boolean = false

    private var activeCancelDeliver: ((CaptureResult) -> Unit)? = null

    fun setProjection(resultCode: Int, data: Intent): Boolean {
        release()
        return try {
            val projection = projectionManager.getMediaProjection(resultCode, data)
                ?: return false

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        if (mediaProjection === projection) {
                            releaseInternal(stopProjection = false)
                            onProjectionStopped()
                        }
                    }
                }
            }

            // Required on Android 14+ BEFORE createVirtualDisplay()
            projection.registerCallback(callback, mainHandler)

            val (w, h, dpi) = queryDisplaySize()
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            val display = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )

            mediaProjection = projection
            projectionCallback = callback
            imageReader = reader
            virtualDisplay = display
            currentWidth = w
            currentHeight = h
            currentDensityDpi = dpi
            isReady = true
            true
        } catch (_: Exception) {
            release()
            false
        }
    }

    fun updateDisplaySize() {
        if (!isReady || isCapturing) return
        val display = virtualDisplay ?: return
        val (w, h, dpi) = queryDisplaySize()
        if (w == currentWidth && h == currentHeight && dpi == currentDensityDpi) return

        val oldReader = imageReader
        try {
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            display.resize(w, h, dpi)
            display.setSurface(newReader.surface)
            imageReader = newReader
            currentWidth = w
            currentHeight = h
            currentDensityDpi = dpi
            oldReader?.close()
        } catch (_: Exception) {
            release()
            onProjectionStopped()
        }
    }

    fun captureScreenshot(
        categoryTag: String,
        filePrefix: String,
        sequenceNumber: Int,
        onBeforeCapture: () -> Unit,
        onAfterHideComplete: () -> Unit,
        onResult: (CaptureResult) -> Unit
    ) {
        if (isCapturing) {
            return
        }
        // Keep virtual display synced with current rotation/window size before grabbing a frame
        updateDisplaySize()

        val reader = imageReader
        if (!isReady || mediaProjection == null || reader == null) {
            onResult(CaptureResult.Error("Enable screenshot capture in DoubtBubble first", needsPermission = true))
            return
        }
        isCapturing = true

        val restored = AtomicBoolean(false)
        val finished = AtomicBoolean(false)

        val restoreUi: () -> Unit = {
            if (restored.compareAndSet(false, true)) {
                mainHandler.post { onAfterHideComplete() }
            }
        }

        val deliver: (CaptureResult) -> Unit = { result ->
            restoreUi()
            if (finished.compareAndSet(false, true)) {
                activeCancelDeliver = null
                isCapturing = false
                mainHandler.post { onResult(result) }
            }
        }

        activeCancelDeliver = deliver

        // Hide floating overlay immediately before capturing
        try {
            onBeforeCapture()
        } catch (_: Exception) {
        }

        // Drain any stale frame that may still contain the visible bubble
        try {
            reader.acquireLatestImage()?.close()
        } catch (_: Exception) {
        }

        val deadlineMs = System.currentTimeMillis() + HIDE_DELAY_MS + MAX_WAIT_MS

        val attemptAcquire = object : Runnable {
            override fun run() {
                val activeReader = imageReader
                if (!isReady || activeReader == null) {
                    deliver(CaptureResult.Error("Screen capture stopped", needsPermission = true))
                    return
                }

                var oomOccurred = false
                val bitmap = try {
                    val image = activeReader.acquireLatestImage()
                    if (image != null) {
                        try {
                            imageToBitmap(image)
                        } finally {
                            image.close()
                        }
                    } else {
                        null
                    }
                } catch (_: OutOfMemoryError) {
                    oomOccurred = true
                    null
                } catch (_: Throwable) {
                    null
                }

                when {
                    oomOccurred -> {
                        deliver(CaptureResult.Error("Not enough memory for screenshot"))
                    }
                    bitmap != null -> {
                        // Restore bubble right away once pixels are safely copied
                        restoreUi()
                        saveBitmapAsync(bitmap, categoryTag, filePrefix, sequenceNumber, deliver)
                    }
                    System.currentTimeMillis() < deadlineMs -> {
                        mainHandler.postDelayed(this, RETRY_INTERVAL_MS)
                    }
                    else -> {
                        deliver(CaptureResult.Error("No screen frame received — try again"))
                    }
                }
            }
        }

        mainHandler.postDelayed(attemptAcquire, HIDE_DELAY_MS)
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || pixelStride <= 0) return null

        buffer.rewind()
        val rowBytes = width * pixelStride
        val rowPadding = (rowStride - rowBytes).coerceAtLeast(0)
        val rawWidth = width + rowPadding / pixelStride
        val requiredFullBytes = rawWidth.toLong() * height.toLong() * 4L

        return if (
            rowPadding % pixelStride == 0 &&
            pixelStride == 4 &&
            buffer.remaining().toLong() >= requiredFullBytes
        ) {
            val fullBitmap = Bitmap.createBitmap(rawWidth, height, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)
            if (rawWidth != width) {
                try {
                    Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
                } finally {
                    fullBitmap.recycle()
                }
            } else {
                fullBitmap
            }
        } else {
            // Safe row-by-row copy for hardware buffers with tight last row or irregular stride
            val packed = ByteArray(width * height * 4)
            val rowScratch = ByteArray(minOf(rowStride, buffer.remaining().coerceAtLeast(0)))
            for (y in 0 until height) {
                val srcPos = y * rowStride
                if (srcPos >= buffer.limit()) break
                buffer.position(srcPos)
                val toRead = minOf(rowBytes, buffer.remaining())
                if (toRead > 0) {
                    buffer.get(rowScratch, 0, minOf(toRead, rowScratch.size))
                    val destPos = y * width * 4
                    val copyLen = minOf(width * 4, toRead, rowScratch.size)
                    System.arraycopy(rowScratch, 0, packed, destPos, copyLen)
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            bitmap
        }
    }

    private fun saveBitmapAsync(
        bitmap: Bitmap,
        categoryTag: String,
        filePrefix: String,
        sequenceNumber: Int,
        deliver: (CaptureResult) -> Unit
    ) {
        try {
            ioExecutor.execute {
                try {
                    if (!captureDir.exists()) {
                        captureDir.mkdirs()
                    }
                    val cleanPrefix = filePrefix
                        .replace(Regex("[^A-Za-z0-9_-]+"), "_")
                        .trim('_')
                        .take(20)
                        .ifBlank { "Paper" }
                    val catTag = if (categoryTag == DoubtItem.CATEGORY_SKIPPED_OR) "OR" else "DOUBT"
                    val numStr = sequenceNumber.toString().padStart(2, '0')
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                    val outFile = File(captureDir, "${cleanPrefix}_${numStr}_${catTag}_${ts}.jpg")

                    FileOutputStream(outFile).use { fos ->
                        val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
                        fos.flush()
                        if (!ok) {
                            outFile.delete()
                            deliver(CaptureResult.Error("Failed to encode screenshot"))
                            return@execute
                        }
                    }
                    deliver(CaptureResult.Success(outFile.absolutePath))
                } catch (_: Throwable) {
                    deliver(CaptureResult.Error("Failed to save screenshot"))
                } finally {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
            }
        } catch (_: Exception) {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
            deliver(CaptureResult.Error("Screenshot service shutting down"))
        }
    }

    private fun queryDisplaySize(): Triple<Int, Int, Int> {
        val densityDpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(1)
        val rawW: Int
        val rawH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels
            rawH = dm.heightPixels
        }
        val evenW = (rawW.coerceAtLeast(2) / 2) * 2
        val evenH = (rawH.coerceAtLeast(2) / 2) * 2
        return Triple(evenW, evenH, densityDpi)
    }

    fun release() {
        releaseInternal(stopProjection = true)
    }

    private fun releaseInternal(stopProjection: Boolean) {
        isReady = false
        mainHandler.removeCallbacksAndMessages(null)

        // Guarantee any in-flight capture restores bubble visibility & clears isCapturing
        val pendingCancel = activeCancelDeliver
        activeCancelDeliver = null
        isCapturing = false
        pendingCancel?.invoke(
            CaptureResult.Error("Screen capture stopped", needsPermission = !stopProjection)
        )

        val display = virtualDisplay
        virtualDisplay = null
        try {
            display?.release()
        } catch (_: Exception) {
        }

        val reader = imageReader
        imageReader = null
        try {
            reader?.close()
        } catch (_: Exception) {
        }

        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                try {
                    proj.unregisterCallback(cb)
                } catch (_: Exception) {
                }
            }
            if (stopProjection) {
                try {
                    proj.stop()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun shutdown() {
        release()
        ioExecutor.shutdown()
    }

    companion object {
        private const val VIRTUAL_DISPLAY_NAME = "DoubtBubbleCapture"
        private const val HIDE_DELAY_MS = 140L
        private const val RETRY_INTERVAL_MS = 35L
        private const val MAX_WAIT_MS = 520L
        private const val JPEG_QUALITY = 80
    }
}
