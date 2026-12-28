package com.romit.doubtbubble.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object OcrHelper {

    data class BackfillSummary(
        val scannedCount: Int,
        val extractedCount: Int,
        val failedCount: Int
    )

    private const val TAG = "OcrHelper"
    private const val MAX_DIMENSION_PX = 1600
    private const val RECOGNITION_TIMEOUT_SEC = 15L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DoubtBubbleOcr").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val isBackfillRunning = AtomicBoolean(false)

    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer {
        return recognizer ?: synchronized(this) {
            recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                .also { recognizer = it }
        }
    }

    fun scanItemAsync(context: Context, itemId: String, imagePath: String) {
        if (itemId.isBlank() || imagePath.isBlank()) return
        val appContext = context.applicationContext
        runCatching {
            ocrExecutor.execute {
                val extracted = recognizeFromFile(imagePath)
                if (!extracted.isNullOrBlank()) {
                    DoubtRepository.getInstance(appContext).updateOcrText(itemId, extracted)
                }
            }
        }
    }

    fun scanItemsAsync(context: Context, items: List<Pair<String, String>>) {
        if (items.isEmpty()) return
        val appContext = context.applicationContext
        val snapshot = items.toList()
        runCatching {
            ocrExecutor.execute {
                val repo = DoubtRepository.getInstance(appContext)
                for ((itemId, imagePath) in snapshot) {
                    if (itemId.isBlank() || imagePath.isBlank()) continue
                    val extracted = recognizeFromFile(imagePath)
                    if (!extracted.isNullOrBlank()) {
                        repo.updateOcrText(itemId, extracted)
                    }
                }
            }
        }
    }

    fun isBackfillActive(): Boolean = isBackfillRunning.get()

    fun scanMissingOcrAsync(
        context: Context,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onComplete: (BackfillSummary) -> Unit = {}
    ): Boolean {
        if (!isBackfillRunning.compareAndSet(false, true)) return false
        val appContext = context.applicationContext
        return try {
            ocrExecutor.execute {
                val repo = DoubtRepository.getInstance(appContext)
                val targets = repo.getItemsMissingOcr()
                val total = targets.size
                var scanned = 0
                var extractedCount = 0
                var failedCount = 0

                try {
                    for (item in targets) {
                        val path = item.imagePath ?: continue
                        val text = recognizeFromFile(path)
                        scanned++
                        if (text == null) {
                            failedCount++
                        } else if (text.isNotBlank()) {
                            if (repo.updateOcrText(item.id, text)) {
                                extractedCount++
                            }
                        }
                        val doneSnap = scanned
                        mainHandler.post { onProgress(doneSnap, total) }
                    }
                } finally {
                    isBackfillRunning.set(false)
                }

                val summary = BackfillSummary(
                    scannedCount = scanned,
                    extractedCount = extractedCount,
                    failedCount = failedCount
                )
                mainHandler.post { onComplete(summary) }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule OCR backfill: ${t.message}")
            isBackfillRunning.set(false)
            false
        }
    }

    /**
     * Returns cleaned OCR text (possibly empty if no text was detected), or null if decoding/OCR failed.
     */
    private fun recognizeFromFile(imagePath: String): String? {
        val file = File(imagePath)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val bitmap = decodeOrientedBitmap(file) ?: return null
        val task = try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            getRecognizer().process(inputImage)
        } catch (t: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            Log.w(TAG, "Offline OCR failed to start for $imagePath: ${t.message}")
            return null
        }
        task.addOnCompleteListener {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        return try {
            val result = Tasks.await(
                task,
                RECOGNITION_TIMEOUT_SEC,
                TimeUnit.SECONDS
            )
            DoubtItem.cleanOcrText(result.text.orEmpty())
        } catch (t: Throwable) {
            Log.w(TAG, "Offline OCR failed for $imagePath: ${t.message}")
            null
        }
    }

    private fun decodeOrientedBitmap(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_DIMENSION_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val rotation = readExifRotationDegrees(file)
            if (rotation == 0) return decoded

            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }
            rotated
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun readExifRotationDegrees(file: File): Int {
        return try {
            when (
                ExifInterface(file.absolutePath)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }
}
