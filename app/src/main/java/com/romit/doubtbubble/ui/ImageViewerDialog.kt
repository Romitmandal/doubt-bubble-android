package com.romit.doubtbubble.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.widget.Toast
import com.romit.doubtbubble.databinding.DialogImageViewerBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File

object ImageViewerDialog {

    fun show(
        context: Context,
        item: DoubtItem,
        onShareClick: (DoubtItem) -> Unit
    ) {
        val path = item.imagePath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val bitmap = decodeSampledBitmap(file, MAX_DIMENSION_PX)
            ?: decodeSampledBitmap(file, FALLBACK_DIMENSION_PX)
        if (bitmap == null) {
            Toast.makeText(context, "Could not load screenshot", Toast.LENGTH_SHORT).show()
            return
        }

        val binding = DialogImageViewerBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(binding.root)

        binding.tvViewerTitle.text = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        binding.ivFullImage.setImageBitmap(bitmap)

        binding.btnViewerClose.setOnClickListener {
            dialog.dismiss()
        }
        binding.btnViewerShare.setOnClickListener {
            onShareClick(item)
        }

        dialog.setOnDismissListener {
            binding.ivFullImage.setImageDrawable(null)
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }

        dialog.show()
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
}
