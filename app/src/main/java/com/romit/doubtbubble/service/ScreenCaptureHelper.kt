package com.romit.doubtbubble.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import android.util.Log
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
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, MAX_IMAGE_READER_BUFFERS)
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
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, MAX_IMAGE_READER_BUFFERS)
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
        var sawOnlyBlankFrames = false

        val attemptAcquire = object : Runnable {
            override fun run() {
                val activeReader = imageReader
                if (!isReady || activeReader == null) {
                    deliver(CaptureResult.Error("Screen capture stopped", needsPermission = true))
                    return
                }

                var oomOccurred = false
                var acquiredFrame = false
                var frameWasBlank = false
                val bitmap = try {
                    val image = activeReader.acquireLatestImage()
                    if (image != null) {
                        acquiredFrame = true
                        try {
                            val raw = imageToBitmap(image)
                            if (raw != null) {
                                val software = ensureSoftwareArgb8888(raw)
                                if (isFrameBlankOrBlack(software)) {
                                    frameWasBlank = true
                                    if (!software.isRecycled) software.recycle()
                                    null
                                } else {
                                    software
                                }
                            } else {
                                null
                            }
                        } finally {
                            image.close()
                        }
                    } else {
                        null
                    }
                } catch (_: OutOfMemoryError) {
                    oomOccurred = true
                    null
                } catch (t: Throwable) {
                    Log.w(TAG, "Frame acquisition failed", t)
                    null
                }

                if (acquiredFrame && frameWasBlank) {
                    sawOnlyBlankFrames = true
                }

                when {
                    oomOccurred -> {
                        deliver(CaptureResult.Error("Not enough memory for screenshot"))
                    }
                    bitmap != null -> {
                        // Restore bubble right away once valid pixels are safely copied
                        restoreUi()
                        saveBitmapAsync(bitmap, categoryTag, filePrefix, sequenceNumber, deliver)
                    }
                    System.currentTimeMillis() < deadlineMs -> {
                        mainHandler.postDelayed(this, RETRY_INTERVAL_MS)
                    }
                    sawOnlyBlankFrames -> {
                        deliver(
                            CaptureResult.Error(
                                "Cannot capture black or protected screen (FLAG_SECURE). Retry or import an image instead."
                            )
                        )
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
        if (width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0) return null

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
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
                if (cropped !== fullBitmap && !fullBitmap.isRecycled) {
                    fullBitmap.recycle()
                }
                cropped
            } else {
                fullBitmap
            }
        } else if (pixelStride == 4) {
            // Safe row-by-row copy for hardware buffers with tight last row or unaligned rowStride
            val packed = ByteArray(width * height * 4)
            val rowLen = width * 4
            val limit = buffer.limit()
            for (y in 0 until height) {
                val srcPosLong = y.toLong() * rowStride.toLong()
                if (srcPosLong >= limit.toLong()) break
                buffer.position(srcPosLong.toInt())
                val toRead = minOf(rowLen, buffer.remaining())
                if (toRead > 0) {
                    buffer.get(packed, y * rowLen, toRead)
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            bitmap
        } else {
            // General fallback for non-4-byte pixel stride buffers
            val packed = ByteArray(width * height * 4)
            val limit = buffer.limit()
            for (y in 0 until height) {
                val rowStart = y.toLong() * rowStride.toLong()
                if (rowStart >= limit.toLong()) break
                for (x in 0 until width) {
                    val pxPos = rowStart + x.toLong() * pixelStride.toLong()
                    if (pxPos + 3L >= limit.toLong()) break
                    val i = pxPos.toInt()
                    val dst = (y * width + x) * 4
                    packed[dst] = buffer.get(i)
                    packed[dst + 1] = buffer.get(i + 1)
                    packed[dst + 2] = buffer.get(i + 2)
                    packed[dst + 3] = buffer.get(i + 3)
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            bitmap
        }
    }

    private fun ensureSoftwareArgb8888(source: Bitmap): Bitmap {
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        if (!isHardware && source.config == Bitmap.Config.ARGB_8888) {
            return source
        }
        val copy = source.copy(Bitmap.Config.ARGB_8888, false)
        if (copy != null) {
            if (copy !== source && !source.isRecycled) source.recycle()
            return copy
        }
        val fallback = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(fallback).drawBitmap(source, 0f, 0f, null)
        if (!source.isRecycled) source.recycle()
        return fallback
    }

    /**
     * Checks 24 evenly spaced full scanlines across the main content region (12%..88% height)
     * to catch uninitialized all-zero buffers and FLAG_SECURE pure-black frames without
     * rejecting genuine dark-mode content that contains text, formulas, or icons.
     */
    private fun isFrameBlankOrBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || bitmap.isRecycled) return true
        val startY = (h * 0.12f).toInt().coerceIn(0, h - 1)
        val endY = (h * 0.88f).toInt().coerceIn(startY, h - 1)
        val span = (endY - startY).coerceAtLeast(1)
        val sampleRows = minOf(24, span + 1)
        val rowPixels = IntArray(w)
        var anyOpaqueNonBlack = false
        for (i in 0 until sampleRows) {
            val y = if (sampleRows == 1) startY else startY + (span * i) / (sampleRows - 1)
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            for (pixel in rowPixels) {
                val a = (pixel ushr 24) and 0xFF
                if (a == 0) continue
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                if (r > 2 || g > 2 || b > 2) {
                    anyOpaqueNonBlack = true
                    break
                }
            }
            if (anyOpaqueNonBlack) return false
        }
        return true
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
                var prepared = bitmap
                var tmpFile: File? = null
                try {
                    prepared = ensureSoftwareArgb8888(bitmap)
                    if (isFrameBlankOrBlack(prepared)) {
                        deliver(
                            CaptureResult.Error(
                                "Cannot capture black or protected screen (FLAG_SECURE). Retry or import an image instead."
                            )
                        )
                        return@execute
                    }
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
                    val temp = File(captureDir, "${outFile.name}.tmp")
                    tmpFile = temp

                    // Flatten onto opaque black only if alpha channel happens to be present with translucent pixels
                    val toEncode = if (prepared.hasAlpha()) {
                        val opaque = Bitmap.createBitmap(prepared.width, prepared.height, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(opaque)
                        canvas.drawColor(Color.BLACK)
                        canvas.drawBitmap(prepared, 0f, 0f, null)
                        opaque
                    } else {
                        prepared
                    }
                    try {
                        FileOutputStream(temp).use { fos ->
                            val ok = toEncode.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
                            fos.flush()
                            if (!ok) {
                                temp.delete()
                                deliver(CaptureResult.Error("Failed to encode screenshot"))
                                return@execute
                            }
                        }
                    } finally {
                        if (toEncode !== prepared && !toEncode.isRecycled) {
                            toEncode.recycle()
                        }
                    }

                    if (!temp.exists() || temp.length() <= 0L) {
                        temp.delete()
                        deliver(CaptureResult.Error("Screenshot file was empty — try again"))
                        return@execute
                    }
                    if (!temp.renameTo(outFile)) {
                        temp.copyTo(outFile, overwrite = true)
                        temp.delete()
                    }
                    deliver(CaptureResult.Success(outFile.absolutePath))
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to save screenshot", t)
                    tmpFile?.let { if (it.exists()) it.delete() }
                    deliver(CaptureResult.Error("Failed to save screenshot"))
                } finally {
                    if (!prepared.isRecycled) {
                        prepared.recycle()
                    }
                    if (prepared !== bitmap && !bitmap.isRecycled) {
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
            val bounds = try {
                windowManager.maximumWindowMetrics.bounds
            } catch (_: Exception) {
                windowManager.currentWindowMetrics.bounds
            }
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
        private const val TAG = "ScreenCaptureHelper"
        private const val VIRTUAL_DISPLAY_NAME = "DoubtBubbleCapture"
        private const val MAX_IMAGE_READER_BUFFERS = 3
        private const val HIDE_DELAY_MS = 140L
        private const val RETRY_INTERVAL_MS = 50L
        private const val MAX_WAIT_MS = 1200L
        private const val JPEG_QUALITY = 85
    }
}
