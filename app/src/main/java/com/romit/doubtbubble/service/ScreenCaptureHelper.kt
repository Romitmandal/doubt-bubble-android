package com.romit.doubtbubble.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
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

    @Volatile
    private var isCapturedContentVisible: Boolean = true

    @Volatile
    private var lastSurfaceResetMs: Long = 0L

    @Volatile
    private var hasContentResizeOverride: Boolean = false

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

                override fun onCapturedContentResize(width: Int, height: Int) {
                    mainHandler.post {
                        if (mediaProjection === projection && width >= 2 && height >= 2) {
                            hasContentResizeOverride = true
                            Log.i(TAG, "Captured content resized to ${width}x${height}")
                            resizeCaptureSurface(width, height, queryDisplaySize().third)
                        }
                    }
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    isCapturedContentVisible = isVisible
                    Log.i(TAG, "Captured content visibility changed: isVisible=$isVisible")
                }
            }

            // Required on Android 14+ BEFORE createVirtualDisplay()
            projection.registerCallback(callback, mainHandler)

            isCapturedContentVisible = true
            hasContentResizeOverride = false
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
            lastSurfaceResetMs = System.currentTimeMillis()
            isReady = true
            Log.i(TAG, "VirtualDisplay ready: ${w}x${h} @ ${dpi}dpi")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize MediaProjection", e)
            release()
            false
        }
    }

    fun updateDisplaySize() {
        if (!isReady || isCapturing || hasContentResizeOverride) return
        val (w, h, dpi) = queryDisplaySize()
        resizeCaptureSurface(w, h, dpi)
    }

    private fun resizeCaptureSurface(rawW: Int, rawH: Int, dpi: Int) {
        if (!isReady || isCapturing) return
        val display = virtualDisplay ?: return
        val w = (rawW.coerceAtLeast(2) / 2) * 2
        val h = (rawH.coerceAtLeast(2) / 2) * 2
        val safeDpi = dpi.coerceAtLeast(1)
        if (w == currentWidth && h == currentHeight && safeDpi == currentDensityDpi) return

        val oldReader = imageReader
        var newReader: ImageReader? = null
        try {
            newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, MAX_IMAGE_READER_BUFFERS)
            display.resize(w, h, safeDpi)
            display.setSurface(newReader.surface)
            imageReader = newReader
            currentWidth = w
            currentHeight = h
            currentDensityDpi = safeDpi
            lastSurfaceResetMs = System.currentTimeMillis()
            oldReader?.close()
            Log.i(TAG, "Resized capture surface: ${w}x${h} @ ${safeDpi}dpi")
        } catch (t: Exception) {
            Log.w(TAG, "Failed to resize capture surface", t)
            if (newReader != null && imageReader !== newReader) {
                runCatching { newReader.close() }
            }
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

        val now = System.currentTimeMillis()
        val waitMs = if (now - lastSurfaceResetMs < RECENT_SURFACE_RESET_WINDOW_MS) {
            MAX_WAIT_AFTER_RESIZE_MS
        } else {
            MAX_WAIT_MS
        }
        val deadlineMs = now + HIDE_DELAY_MS + waitMs
        var sawOnlyBlankFrames = false
        var attemptCount = 0

        val attemptAcquire = object : Runnable {
            override fun run() {
                attemptCount++
                val activeReader = imageReader
                if (!isReady || activeReader == null) {
                    deliver(CaptureResult.Error("Screen capture stopped", needsPermission = true))
                    return
                }

                var oomOccurred = false
                var acquiredFrame = false
                var frameWasBlank = false
                var frameStats: FrameStats? = null
                val bitmap = try {
                    val image = activeReader.acquireLatestImage()
                    if (image != null) {
                        acquiredFrame = true
                        try {
                            val raw = imageToBitmap(image)
                            if (raw != null) {
                                val software = ensureSoftwareArgb8888(raw)
                                val stats = analyzeFrame(software)
                                frameStats = stats
                                if (attemptCount == 1 || !stats.isBlank) {
                                    Log.i(
                                        TAG,
                                        "Frame #$attemptCount: ${software.width}x${software.height} " +
                                            "fmt=${image.format} crop=${image.cropRect} " +
                                            "interior=${stats.nonBlackSamples}/${stats.totalSamples} " +
                                            "activeRows=${stats.activeRows}/${stats.sampledRows} " +
                                            "interiorMaxRgb=${stats.maxChannel} " +
                                            "edgeNonBlack=${stats.edgeNonBlackSamples} " +
                                            "visible=$isCapturedContentVisible"
                                    )
                                }
                                if (stats.isBlank) {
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
                    !isCapturedContentVisible && sawOnlyBlankFrames && System.currentTimeMillis() >= now + HIDE_DELAY_MS + 350L -> {
                        deliver(
                            CaptureResult.Error(
                                "Screen content is hidden or protected (FLAG_SECURE). Retry or import an image instead."
                            )
                        )
                    }
                    System.currentTimeMillis() < deadlineMs -> {
                        mainHandler.postDelayed(this, RETRY_INTERVAL_MS)
                    }
                    sawOnlyBlankFrames || !isCapturedContentVisible -> {
                        val likelyProtectedWithOverlay =
                            frameStats != null && frameStats.edgeNonBlackSamples > 0 && frameStats.isBlank
                        Log.w(
                            TAG,
                            "Aborted black/protected capture after $attemptCount attempts: " +
                                "visible=$isCapturedContentVisible " +
                                "likelyProtectedWithOverlay=$likelyProtectedWithOverlay " +
                                "lastStats=$frameStats"
                        )
                        deliver(
                            CaptureResult.Error(
                                "Cannot capture black or protected screen (FLAG_SECURE). Retry or import an image instead."
                            )
                        )
                    }
                    else -> {
                        Log.w(TAG, "No screen frame received after $attemptCount attempts")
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

        if (image.format != PixelFormat.RGBA_8888 && image.format != PixelFormat.RGBX_8888) {
            Log.w(TAG, "Unexpected ImageReader format=${image.format} (${width}x${height})")
        }

        buffer.rewind()
        val initialRemaining = buffer.remaining()
        val rowBytes = width * pixelStride
        val rowPadding = (rowStride - rowBytes).coerceAtLeast(0)
        val rawWidth = width + rowPadding / pixelStride
        val requiredFullBytes = rawWidth.toLong() * height.toLong() * 4L

        val copyPath = when {
            rowPadding % pixelStride == 0 &&
                pixelStride == 4 &&
                initialRemaining.toLong() >= requiredFullBytes -> "fast"
            pixelStride == 4 -> "row4"
            else -> "general"
        }
        Log.d(
            TAG,
            "imageToBitmap: ${width}x${height} fmt=${image.format} " +
                "pxStride=$pixelStride rowStride=$rowStride rowPad=$rowPadding " +
                "remaining=$initialRemaining copyPath=$copyPath"
        )

        val uncropped = if (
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
            // General fallback for non-4-byte pixel stride buffers (force opaque alpha)
            val packed = ByteArray(width * height * 4)
            val limit = buffer.limit()
            for (y in 0 until height) {
                val rowStart = y.toLong() * rowStride.toLong()
                if (rowStart >= limit.toLong()) break
                for (x in 0 until width) {
                    val pxPos = rowStart + x.toLong() * pixelStride.toLong()
                    if (pxPos + 2L >= limit.toLong()) break
                    val i = pxPos.toInt()
                    val dst = (y * width + x) * 4
                    packed[dst] = buffer.get(i)
                    packed[dst + 1] = buffer.get(i + 1)
                    packed[dst + 2] = buffer.get(i + 2)
                    packed[dst + 3] = 0xFF.toByte()
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            bitmap
        }

        val crop: Rect = image.cropRect
        return if (
            !crop.isEmpty &&
            crop.left >= 0 &&
            crop.top >= 0 &&
            crop.right <= width &&
            crop.bottom <= height &&
            (crop.left != 0 || crop.top != 0 || crop.right != width || crop.bottom != height)
        ) {
            val cropped = Bitmap.createBitmap(uncropped, crop.left, crop.top, crop.width(), crop.height())
            if (cropped !== uncropped && !uncropped.isRecycled) {
                uncropped.recycle()
            }
            cropped
        } else {
            uncropped
        }
    }

    private fun ensureSoftwareArgb8888(source: Bitmap): Bitmap {
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        if (!isHardware && source.config == Bitmap.Config.ARGB_8888) {
            return source
        }
        val copy = source.copy(Bitmap.Config.ARGB_8888, true)
        if (copy != null) {
            if (copy !== source && !source.isRecycled) source.recycle()
            return copy
        }
        val fallback = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(fallback).drawBitmap(source, 0f, 0f, null)
        if (!source.isRecycled) source.recycle()
        return fallback
    }

    private data class FrameStats(
        val nonBlackSamples: Int,
        val totalSamples: Int,
        val activeRows: Int,
        val sampledRows: Int,
        val maxChannel: Int,
        val edgeNonBlackSamples: Int,
        val isBlank: Boolean
    )

    /**
     * Full-screen display captures are always opaque. Some OEM VirtualDisplay / RGBX_8888
     * drivers leave the alpha byte at 0 even when RGB contains valid screen content; normalizing
     * alpha to 0xFF and marking hasAlpha=false recovers real pixels instead of letting Skia/JPEG
     * flatten them to pure black, while truly all-zero uninitialized frames remain (0,0,0,255)
     * and are rejected by analyzeFrame().
     */
    private fun normalizeOpaqueAlpha(bitmap: Bitmap): Int {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || !bitmap.isMutable) {
            if (!bitmap.isRecycled) bitmap.setHasAlpha(false)
            return 0
        }
        val w = bitmap.width
        val h = bitmap.height
        val rowPixels = IntArray(w)
        var fixedRows = 0
        for (y in 0 until h) {
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var dirty = false
            for (x in 0 until w) {
                val px = rowPixels[x]
                if ((px ushr 24) != 0xFF) {
                    rowPixels[x] = px or OPAQUE_ALPHA_MASK
                    dirty = true
                }
            }
            if (dirty) {
                bitmap.setPixels(rowPixels, 0, w, 0, y, w, 1)
                fixedRows++
            }
        }
        bitmap.setHasAlpha(false)
        return fixedRows
    }

    /**
     * Samples 48 evenly spaced scanlines across the interior app-content region
     * (8%..92% width, 10%..88% height) so system UI chrome — status bar, bottom gesture
     * navigation pill, and left/right OEM Smart Sidebar / Edge Panel handles — cannot
     * falsely validate a FLAG_SECURE black frame. Edge strips are counted separately
     * strictly for diagnostic logging.
     *
     * Thresholds preserve legitimate dark-mode screens (including `#121212` backgrounds,
     * multi-line text on pure `#000000`, or a single wide formula across one row) while
     * rejecting blank/protected interiors and tiny stray overlay artifacts.
     */
    private fun analyzeFrame(bitmap: Bitmap): FrameStats {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || bitmap.isRecycled) {
            return FrameStats(
                nonBlackSamples = 0,
                totalSamples = 0,
                activeRows = 0,
                sampledRows = 0,
                maxChannel = 0,
                edgeNonBlackSamples = 0,
                isBlank = true
            )
        }
        val startX = (w * INTERIOR_LEFT_FRACTION).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
        val endX = (w * INTERIOR_RIGHT_FRACTION).toInt().coerceIn(startX + 1, w)
        val startY = (h * INTERIOR_TOP_FRACTION).toInt().coerceIn(0, h - 1)
        val endY = (h * INTERIOR_BOTTOM_FRACTION).toInt().coerceIn(startY, h - 1)
        val span = (endY - startY).coerceAtLeast(1)
        val sampleRows = minOf(SAMPLE_SCANLINES, span + 1)
        val rowPixels = IntArray(w)
        var interiorNonBlack = 0
        var interiorTotal = 0
        var activeRows = 0
        var interiorMaxChannel = 0
        var edgeNonBlack = 0
        for (i in 0 until sampleRows) {
            val y = if (sampleRows == 1) startY else startY + (span * i) / (sampleRows - 1)
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var rowNonBlack = 0
            for (x in 0 until w) {
                val pixel = rowPixels[x]
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                val ch = maxOf(r, g, b)
                if (x in startX until endX) {
                    interiorTotal++
                    if (ch > interiorMaxChannel) interiorMaxChannel = ch
                    if (ch > NON_BLACK_CHANNEL_THRESHOLD) {
                        interiorNonBlack++
                        rowNonBlack++
                    }
                } else if (ch > NON_BLACK_CHANNEL_THRESHOLD) {
                    edgeNonBlack++
                }
            }
            if (rowNonBlack >= MIN_PIXELS_FOR_ACTIVE_ROW) {
                activeRows++
            }
        }
        val isBlank = interiorNonBlack < MIN_INTERIOR_NON_BLACK_SAMPLES ||
            (activeRows < MIN_ACTIVE_ROWS && interiorNonBlack < MIN_SINGLE_ROW_NON_BLACK_SAMPLES)
        return FrameStats(
            nonBlackSamples = interiorNonBlack,
            totalSamples = interiorTotal,
            activeRows = activeRows,
            sampledRows = sampleRows,
            maxChannel = interiorMaxChannel,
            edgeNonBlackSamples = edgeNonBlack,
            isBlank = isBlank
        )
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
                    val alphaFixedRows = normalizeOpaqueAlpha(prepared)
                    val stats = analyzeFrame(prepared)
                    if (stats.isBlank) {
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

                    FileOutputStream(temp).use { fos ->
                        val ok = prepared.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
                        fos.flush()
                        if (!ok) {
                            temp.delete()
                            deliver(CaptureResult.Error("Failed to encode screenshot"))
                            return@execute
                        }
                    }

                    val checkBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(temp.absolutePath, checkBounds)
                    if (!temp.exists() || temp.length() <= 0L || checkBounds.outWidth <= 0 || checkBounds.outHeight <= 0) {
                        Log.w(
                            TAG,
                            "Saved JPEG failed integrity check: len=${temp.length()} bounds=${checkBounds.outWidth}x${checkBounds.outHeight}"
                        )
                        temp.delete()
                        deliver(CaptureResult.Error("Screenshot file was empty or corrupted — try again"))
                        return@execute
                    }
                    if (!temp.renameTo(outFile)) {
                        temp.copyTo(outFile, overwrite = true)
                        temp.delete()
                    }
                    Log.i(
                        TAG,
                        "Saved screenshot ${outFile.name}: ${outFile.length()}B " +
                            "(${checkBounds.outWidth}x${checkBounds.outHeight}, " +
                            "alphaFixedRows=$alphaFixedRows, maxRgb=${stats.maxChannel})"
                    )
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
        isCapturedContentVisible = true
        hasContentResizeOverride = false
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
        private const val MAX_WAIT_AFTER_RESIZE_MS = 1800L
        private const val RECENT_SURFACE_RESET_WINDOW_MS = 2000L
        private const val INTERIOR_LEFT_FRACTION = 0.08f
        private const val INTERIOR_RIGHT_FRACTION = 0.92f
        private const val INTERIOR_TOP_FRACTION = 0.10f
        private const val INTERIOR_BOTTOM_FRACTION = 0.88f
        private const val SAMPLE_SCANLINES = 48
        private const val NON_BLACK_CHANNEL_THRESHOLD = 3
        private const val MIN_PIXELS_FOR_ACTIVE_ROW = 2
        private const val MIN_ACTIVE_ROWS = 2
        private const val MIN_INTERIOR_NON_BLACK_SAMPLES = 24
        private const val MIN_SINGLE_ROW_NON_BLACK_SAMPLES = 48
        private const val OPAQUE_ALPHA_MASK = 0xFF000000.toInt()
        private const val JPEG_QUALITY = 85
    }
}
