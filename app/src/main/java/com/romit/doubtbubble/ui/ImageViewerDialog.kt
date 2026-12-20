package com.romit.doubtbubble.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.dynamicanimation.animation.DynamicAnimation
import com.romit.doubtbubble.databinding.DialogImageViewerBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max

object ImageViewerDialog {

    fun show(
        context: Context,
        item: DoubtItem,
        sourceRect: Rect? = null,
        onEditClick: ((DoubtItem) -> Unit)? = null,
        onImageRotated: ((String) -> Unit)? = null,
        onShareClick: (DoubtItem) -> Unit
    ) {
        val path = item.imagePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val initialBitmap = decodeSampledBitmap(file, MAX_DIMENSION_PX)
            ?: decodeSampledBitmap(file, FALLBACK_DIMENSION_PX)
        if (initialBitmap == null) {
            Toast.makeText(context, "Could not load screenshot", Toast.LENGTH_SHORT).show()
            return
        }

        var currentBitmap: Bitmap = initialBitmap
        var isProcessing = false
        var isCropMode = false
        var isNoteExpanded = false
        val imageExecutor = Executors.newSingleThreadExecutor()
        val mainHandler = Handler(Looper.getMainLooper())

        val binding = DialogImageViewerBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.setContentView(binding.root)

        val density = context.resources.displayMetrics.density
        val dismissThresholdPx = 120f * density
        var isClosing = false

        val safeDismiss: () -> Unit = {
            try {
                val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                if (dialog.isShowing && hostAlive) {
                    dialog.dismiss()
                }
            } catch (_: Exception) {
            }
        }

        val defaultTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        val noteText = item.content.trim()
        binding.tvViewerTitle.text = defaultTitle
        binding.ivFullImage.setImageBitmap(currentBitmap)
        binding.btnViewerEdit.visibility = if (onEditClick != null) View.VISIBLE else View.GONE
        if (noteText.isNotBlank()) {
            binding.tvViewerNotePreview.visibility = View.VISIBLE
            binding.tvViewerNotePreview.text = noteText
            binding.tvViewerNotePreview.maxLines = 2
            binding.tvViewerNotePreview.setOnClickListener {
                isNoteExpanded = !isNoteExpanded
                binding.tvViewerNotePreview.maxLines = if (isNoteExpanded) 6 else 2
            }
        } else {
            binding.tvViewerNotePreview.visibility = View.GONE
        }

        val setCropMode: (Boolean) -> Unit = { enabled ->
            isCropMode = enabled
            binding.ivFullImage.isInteractionEnabled = !enabled
            if (enabled) {
                binding.ivFullImage.resetZoom()
                binding.tvViewerTitle.text = "Crop Screenshot"
                binding.tvViewerNotePreview.visibility = View.GONE
                binding.tvViewerZoomHint.visibility = View.GONE
                binding.layoutViewerActions.visibility = View.GONE
                binding.layoutViewerCropActions.visibility = View.VISIBLE
                binding.cropOverlayView.visibility = View.VISIBLE
                binding.ivFullImage.post {
                    if (!dialog.isShowing || isClosing || !isCropMode) return@post
                    binding.ivFullImage.getDisplayedImageRect()?.let { bounds ->
                        binding.cropOverlayView.setImageBounds(bounds)
                    }
                }
            } else {
                binding.tvViewerTitle.text = defaultTitle
                binding.cropOverlayView.visibility = View.GONE
                binding.layoutViewerCropActions.visibility = View.GONE
                binding.layoutViewerActions.visibility = View.VISIBLE
                binding.tvViewerZoomHint.visibility = View.VISIBLE
                binding.tvViewerNotePreview.visibility = if (noteText.isNotBlank()) View.VISIBLE else View.GONE
            }
        }

        val closeWithAnimation: () -> Unit = {
            if (!isClosing) {
                isClosing = true
                if (MotionTokens.isReducedMotion(context)) {
                    safeDismiss()
                } else {
                    MotionTokens.springFade(binding.vViewerScrim, 0f)
                    MotionTokens.springFade(binding.viewerChromeTop, 0f)
                    MotionTokens.springFade(binding.viewerChromeBottom, 0f)
                    if (sourceRect != null && !sourceRect.isEmpty && binding.viewerRoot.width > 0) {
                        val pl = binding.viewerRoot.paddingLeft.toFloat()
                        val pt = binding.viewerRoot.paddingTop.toFloat()
                        val pr = binding.viewerRoot.paddingRight.toFloat()
                        val pb = binding.viewerRoot.paddingBottom.toFloat()
                        val contentW = (binding.viewerRoot.width - pl - pr).coerceAtLeast(1f)
                        val contentH = (binding.viewerRoot.height - pt - pb).coerceAtLeast(1f)
                        val destCenterX = pl + contentW / 2f
                        val destCenterY = pt + contentH / 2f
                        val targetScale = max(
                            sourceRect.width().toFloat() / contentW,
                            sourceRect.height().toFloat() / contentH
                        ).coerceIn(0.12f, 0.9f)
                        val loc = IntArray(2)
                        binding.viewerRoot.getLocationOnScreen(loc)
                        val tx = sourceRect.exactCenterX() - (loc[0] + destCenterX)
                        val ty = sourceRect.exactCenterY() - (loc[1] + destCenterY)
                        MotionTokens.springTo(
                            binding.ivFullImage, DynamicAnimation.TRANSLATION_X, tx,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.ivFullImage, DynamicAnimation.TRANSLATION_Y, ty,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.ivFullImage, DynamicAnimation.SCALE_X, targetScale,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.ivFullImage, DynamicAnimation.SCALE_Y, targetScale,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        ) {
                            safeDismiss()
                        }
                    } else {
                        val exitY = binding.ivFullImage.translationY + 180f * density
                        MotionTokens.springFade(binding.ivFullImage, 0f)
                        MotionTokens.springTo(
                            binding.ivFullImage, DynamicAnimation.TRANSLATION_Y, exitY,
                            MotionTokens.SNAPPY_STIFFNESS, 0.9f
                        ) {
                            safeDismiss()
                        }
                    }
                }
            }
        }

        // Swipe-down-to-dismiss when zoom is at 1.0x
        binding.ivFullImage.swipeDownListener = object : ZoomableImageView.SwipeDownListener {
            override fun onSwipeDrag(deltaY: Float) {
                if (isClosing) return
                val progress = (deltaY / (360f * density)).coerceIn(0f, 1f)
                binding.ivFullImage.translationY = deltaY
                val scale = (1f - progress * 0.22f).coerceIn(0.76f, 1f)
                binding.ivFullImage.scaleX = scale
                binding.ivFullImage.scaleY = scale
                binding.vViewerScrim.alpha = (1f - progress * 0.72f).coerceIn(0.2f, 1f)
                binding.viewerChromeTop.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
                binding.viewerChromeBottom.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
            }

            override fun onSwipeRelease(deltaY: Float, velocityY: Float) {
                if (isClosing) return
                if (deltaY > dismissThresholdPx || velocityY > 1100f * density) {
                    closeWithAnimation()
                } else {
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.TRANSLATION_Y, 0f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_Y, 1f)
                    MotionTokens.springFade(binding.vViewerScrim, 1f)
                    MotionTokens.springFade(binding.viewerChromeTop, 1f)
                    MotionTokens.springFade(binding.viewerChromeBottom, 1f)
                }
            }
        }

        binding.btnViewerClose.setOnClickListener {
            if (isCropMode && !isProcessing) {
                setCropMode(false)
            } else {
                closeWithAnimation()
            }
        }
        binding.btnViewerShare.setOnClickListener { onShareClick(item) }
        binding.btnViewerEdit.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            isClosing = true
            safeDismiss()
            onEditClick?.invoke(item)
        }
        binding.btnViewerCrop.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            setCropMode(true)
        }
        binding.btnViewerCropCancel.setOnClickListener {
            if (isProcessing) return@setOnClickListener
            setCropMode(false)
        }
        binding.btnViewerCropSave.setOnClickListener {
            if (isClosing || isProcessing || imageExecutor.isShutdown) return@setOnClickListener
            val normRect = binding.cropOverlayView.getNormalizedCropRect()
            if (normRect == null || normRect.width() < 0.04f || normRect.height() < 0.04f) {
                Toast.makeText(context, "Adjust crop box first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isProcessing = true
            binding.btnViewerCropSave.isEnabled = false
            binding.btnViewerCropCancel.isEnabled = false
            try {
                imageExecutor.execute {
                    val cropped = cropImageFileNormalized(file, normRect)
                    mainHandler.post {
                        isProcessing = false
                        val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                        if (!dialog.isShowing || !hostAlive || isClosing) {
                            if (cropped != null && !cropped.isRecycled) cropped.recycle()
                            return@post
                        }
                        binding.btnViewerCropSave.isEnabled = true
                        binding.btnViewerCropCancel.isEnabled = true
                        if (cropped != null) {
                            val previous = currentBitmap
                            currentBitmap = cropped
                            binding.ivFullImage.setImageBitmap(cropped)
                            if (previous !== cropped && !previous.isRecycled) {
                                previous.recycle()
                            }
                            setCropMode(false)
                            onImageRotated?.invoke(file.absolutePath)
                            Toast.makeText(context, "Screenshot cropped", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Could not crop screenshot", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                isProcessing = false
                binding.btnViewerCropSave.isEnabled = true
                binding.btnViewerCropCancel.isEnabled = true
            }
        }
        binding.btnViewerRotate.setOnClickListener {
            if (isClosing || isProcessing || imageExecutor.isShutdown) return@setOnClickListener
            isProcessing = true
            binding.btnViewerRotate.isEnabled = false
            binding.btnViewerRotate.alpha = 0.5f
            binding.btnViewerCrop.isEnabled = false
            binding.btnViewerCrop.alpha = 0.5f
            try {
                imageExecutor.execute {
                    val rotated = rotateImageFileClockwise90(file)
                    mainHandler.post {
                        isProcessing = false
                        val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                        if (!dialog.isShowing || !hostAlive || isClosing) {
                            if (rotated != null && !rotated.isRecycled) rotated.recycle()
                            return@post
                        }
                        binding.btnViewerRotate.isEnabled = true
                        binding.btnViewerRotate.alpha = 1f
                        binding.btnViewerCrop.isEnabled = true
                        binding.btnViewerCrop.alpha = 1f
                        if (rotated != null) {
                            val previous = currentBitmap
                            currentBitmap = rotated
                            binding.ivFullImage.setImageBitmap(rotated)
                            if (previous !== rotated && !previous.isRecycled) {
                                previous.recycle()
                            }
                            onImageRotated?.invoke(file.absolutePath)
                        } else {
                            Toast.makeText(context, "Could not rotate screenshot", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                isProcessing = false
                binding.btnViewerRotate.isEnabled = true
                binding.btnViewerRotate.alpha = 1f
                binding.btnViewerCrop.isEnabled = true
                binding.btnViewerCrop.alpha = 1f
            }
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (isCropMode && !isProcessing) {
                    setCropMode(false)
                } else {
                    closeWithAnimation()
                }
                true
            } else {
                false
            }
        }

        dialog.setOnDismissListener {
            mainHandler.removeCallbacksAndMessages(null)
            imageExecutor.shutdownNow()
            MotionTokens.cancelAllSprings(binding.vViewerScrim)
            MotionTokens.cancelAllSprings(binding.viewerChromeTop)
            MotionTokens.cancelAllSprings(binding.viewerChromeBottom)
            MotionTokens.cancelAllSprings(binding.ivFullImage)
            binding.ivFullImage.swipeDownListener = null
            binding.ivFullImage.isInteractionEnabled = true
            binding.ivFullImage.setImageDrawable(null)
            binding.cropOverlayView.visibility = View.GONE
            if (!currentBitmap.isRecycled) {
                currentBitmap.recycle()
            }
        }

        // Hero entrance morph from tapped thumbnail Rect (same screen coordinate space via viewerRoot)
        if (!MotionTokens.isReducedMotion(context)) {
            binding.vViewerScrim.alpha = 0f
            binding.viewerChromeTop.alpha = 0f
            binding.viewerChromeBottom.alpha = 0f
            binding.viewerRoot.post {
                if (isClosing || !dialog.isShowing) return@post
                MotionTokens.springFade(binding.vViewerScrim, 1f)
                MotionTokens.springFade(binding.viewerChromeTop, 1f)
                MotionTokens.springFade(binding.viewerChromeBottom, 1f)
                if (sourceRect != null && !sourceRect.isEmpty && binding.viewerRoot.width > 0) {
                    val pl = binding.viewerRoot.paddingLeft.toFloat()
                    val pt = binding.viewerRoot.paddingTop.toFloat()
                    val pr = binding.viewerRoot.paddingRight.toFloat()
                    val pb = binding.viewerRoot.paddingBottom.toFloat()
                    val contentW = (binding.viewerRoot.width - pl - pr).coerceAtLeast(1f)
                    val contentH = (binding.viewerRoot.height - pt - pb).coerceAtLeast(1f)
                    val startScale = max(
                        sourceRect.width().toFloat() / contentW,
                        sourceRect.height().toFloat() / contentH
                    ).coerceIn(0.18f, 0.92f)
                    val loc = IntArray(2)
                    binding.viewerRoot.getLocationOnScreen(loc)
                    val startTx = sourceRect.exactCenterX() - (loc[0] + pl + contentW / 2f)
                    val startTy = sourceRect.exactCenterY() - (loc[1] + pt + contentH / 2f)
                    binding.ivFullImage.scaleX = startScale
                    binding.ivFullImage.scaleY = startScale
                    binding.ivFullImage.translationX = startTx
                    binding.ivFullImage.translationY = startTy
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_Y, 1f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.TRANSLATION_X, 0f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.TRANSLATION_Y, 0f)
                } else {
                    binding.ivFullImage.scaleX = 0.9f
                    binding.ivFullImage.scaleY = 0.9f
                    binding.ivFullImage.alpha = 0f
                    MotionTokens.springFade(binding.ivFullImage, 1f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.ivFullImage, DynamicAnimation.SCALE_Y, 1f)
                }
            }
        }

        dialog.show()
    }

    private fun cropImageFileNormalized(file: File, normRect: RectF): Bitmap? {
        val parent = file.parentFile ?: return null
        val tmpFile = File(parent, "${file.name}.tmp")
        var source: Bitmap? = null
        var cropped: Bitmap? = null
        return try {
            source = decodeSampledBitmap(file, MAX_DIMENSION_PX)
                ?: decodeSampledBitmap(file, FALLBACK_DIMENSION_PX)
                ?: return null
            val left = (normRect.left * source.width).toInt().coerceIn(0, source.width - 1)
            val top = (normRect.top * source.height).toInt().coerceIn(0, source.height - 1)
            val right = (normRect.right * source.width).toInt().coerceIn(left + 1, source.width)
            val bottom = (normRect.bottom * source.height).toInt().coerceIn(top + 1, source.height)
            val cropW = (right - left).coerceAtLeast(1)
            val cropH = (bottom - top).coerceAtLeast(1)
            cropped = Bitmap.createBitmap(source, left, top, cropW, cropH)
            if (cropped !== source && !source.isRecycled) {
                source.recycle()
                source = null
            }
            FileOutputStream(tmpFile).use { out ->
                if (!cropped.compress(Bitmap.CompressFormat.JPEG, ROTATE_JPEG_QUALITY, out)) {
                    throw IllegalStateException("JPEG compress failed")
                }
            }
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
            cropped
        } catch (_: OutOfMemoryError) {
            if (tmpFile.exists()) tmpFile.delete()
            if (cropped != null && !cropped.isRecycled) cropped.recycle()
            if (source != null && !source.isRecycled) source.recycle()
            null
        } catch (_: Exception) {
            if (tmpFile.exists()) tmpFile.delete()
            if (cropped != null && !cropped.isRecycled) cropped.recycle()
            if (source != null && !source.isRecycled) source.recycle()
            null
        }
    }

    private fun rotateImageFileClockwise90(file: File): Bitmap? {
        val parent = file.parentFile ?: return null
        val tmpFile = File(parent, "${file.name}.tmp")
        var source: Bitmap? = null
        var rotated: Bitmap? = null
        return try {
            source = decodeSampledBitmap(file, MAX_DIMENSION_PX)
                ?: decodeSampledBitmap(file, FALLBACK_DIMENSION_PX)
                ?: return null
            val matrix = Matrix().apply { postRotate(90f) }
            rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source && !source.isRecycled) {
                source.recycle()
                source = null
            }
            FileOutputStream(tmpFile).use { out ->
                if (!rotated.compress(Bitmap.CompressFormat.JPEG, ROTATE_JPEG_QUALITY, out)) {
                    throw IllegalStateException("JPEG compress failed")
                }
            }
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
            rotated
        } catch (_: OutOfMemoryError) {
            if (tmpFile.exists()) tmpFile.delete()
            if (rotated != null && !rotated.isRecycled) rotated.recycle()
            if (source != null && !source.isRecycled) source.recycle()
            null
        } catch (_: Exception) {
            if (tmpFile.exists()) tmpFile.delete()
            if (rotated != null && !rotated.isRecycled) rotated.recycle()
            if (source != null && !source.isRecycled) source.recycle()
            null
        }
    }

    private fun decodeSampledBitmap(file: File, maxDim: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            var sampleSize = 1
            while (
                boundsOpts.outWidth / sampleSize > maxDim ||
                boundsOpts.outHeight / sampleSize > maxDim
            ) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private const val MAX_DIMENSION_PX = 2048
    private const val FALLBACK_DIMENSION_PX = 1280
    private const val ROTATE_JPEG_QUALITY = 90
}
