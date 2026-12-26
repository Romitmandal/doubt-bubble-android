package com.romit.doubtbubble.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.R
import com.romit.doubtbubble.databinding.ItemTrashBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.ceil

class TrashAdapter(
    private val getRetentionDays: () -> Int,
    private val onRestoreClick: (DoubtItem) -> Unit,
    private val onDeleteForeverClick: (DoubtItem) -> Unit
) : ListAdapter<DoubtItem, TrashAdapter.TrashVH>(DIFF_CALLBACK) {

    private val thumbHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbCache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrashVH {
        return TrashVH(ItemTrashBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: TrashVH, position: Int) {
        holder.bind(getItem(position))
    }

    fun shutdown() {
        thumbHandler.removeCallbacksAndMessages(null)
        thumbExecutor.shutdownNow()
        thumbCache.evictAll()
    }

    private fun thumbnailCacheKey(path: String): String {
        val file = File(path)
        return if (file.exists()) "$path:${file.lastModified()}:${file.length()}" else path
    }

    private fun loadThumbnailAsync(path: String, target: ImageView) {
        val cacheKey = thumbnailCacheKey(path)
        val cached = thumbCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            target.setImageBitmap(cached)
            return
        }
        target.setImageDrawable(null)
        if (thumbExecutor.isShutdown) return
        try {
            thumbExecutor.execute {
                val bitmap = decodeThumbnail(path)
                if (bitmap != null) {
                    if (thumbExecutor.isShutdown) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        return@execute
                    }
                    thumbCache.put(cacheKey, bitmap)
                    thumbHandler.post {
                        if (target.tag == path && !bitmap.isRecycled) {
                            target.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeThumbnail(path: String): Bitmap? {
        return try {
            val file = File(path)
            if (!file.exists()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 240) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                path,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
            )
        } catch (_: Throwable) {
            null
        }
    }

    inner class TrashVH(private val binding: ItemTrashBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: DoubtItem) {
            val ctx = binding.root.context
            val palette = AppThemeManager.palette(ctx)
            AppThemeManager.applyCardChrome(binding.root, palette)
            binding.tvTrashTitle.setTextColor(palette.textPrimary)
            binding.tvTrashPreview.setTextColor(palette.textSecondary)
            binding.tvTrashShortCode.background = AppThemeManager.pillDrawable(palette.surfaceLow)
            binding.tvTrashShortCode.setTextColor(palette.textTertiary)
            binding.vTrashDivider.setBackgroundColor(palette.divider)
            binding.btnTrashRestore.backgroundTintList = android.content.res.ColorStateList.valueOf(palette.primaryContainer)
            binding.btnTrashRestore.setTextColor(palette.onPrimaryContainer)
            binding.btnTrashRestore.iconTint = android.content.res.ColorStateList.valueOf(palette.onPrimaryContainer)
            binding.btnTrashDeleteForever.setTextColor(palette.danger)
            binding.btnTrashDeleteForever.iconTint = android.content.res.ColorStateList.valueOf(palette.danger)
            binding.cardTrashThumb.strokeWidth = 0
            binding.cardTrashThumb.setCardBackgroundColor(palette.inputBg)

            binding.tvTrashTitle.text = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title

            if (item.shortCode.isNotBlank()) {
                binding.tvTrashShortCode.visibility = View.VISIBLE
                binding.tvTrashShortCode.text = item.shortCode
            } else {
                binding.tvTrashShortCode.visibility = View.GONE
            }

            when (item.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> {
                    binding.tvTrashCategory.text = "OR"
                    binding.tvTrashCategory.background = AppThemeManager.pillDrawable(palette.orBg)
                    binding.tvTrashCategory.setTextColor(palette.orText)
                }
                DoubtItem.CATEGORY_DOUBT -> {
                    binding.tvTrashCategory.text = "DOUBT"
                    binding.tvTrashCategory.background = AppThemeManager.pillDrawable(palette.doubtBg)
                    binding.tvTrashCategory.setTextColor(palette.doubtText)
                }
                else -> {
                    binding.tvTrashCategory.text = ctx.getString(R.string.category_note)
                    binding.tvTrashCategory.background = AppThemeManager.pillDrawable(palette.noteBg)
                    binding.tvTrashCategory.setTextColor(palette.noteText)
                }
            }

            val retentionDays = getRetentionDays()
            val retentionText = formatRemainingLabel(item.trashedAt, retentionDays)
            binding.tvTrashRetention.text = retentionText
            binding.tvTrashRetention.setTextColor(
                when {
                    retentionDays <= 0 -> palette.textTertiary
                    retentionText == "Deletes soon" || retentionText == "1 day left" -> palette.danger
                    else -> palette.orText
                }
            )

            val strippedContent = SolutionTextFormatter.stripFormatting(item.content).trim()
            val rawPreview = if (strippedContent.isNotBlank()) item.content.trim() else item.ocrText.trim()
            if (rawPreview.isNotBlank()) {
                binding.tvTrashPreview.visibility = View.VISIBLE
                binding.tvTrashPreview.text = SolutionTextFormatter.format(
                    rawPreview,
                    darkSurface = palette.isDark
                )
            } else {
                binding.tvTrashPreview.visibility = View.GONE
            }

            val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
            if (imgPath != null && File(imgPath).exists()) {
                binding.cardTrashThumb.visibility = View.VISIBLE
                binding.ivTrashThumb.tag = imgPath
                loadThumbnailAsync(imgPath, binding.ivTrashThumb)
            } else {
                binding.cardTrashThumb.visibility = View.GONE
                binding.ivTrashThumb.tag = null
                binding.ivTrashThumb.setImageDrawable(null)
            }

            binding.btnTrashRestore.setOnClickListener { onRestoreClick(item) }
            binding.btnTrashDeleteForever.setOnClickListener { onDeleteForeverClick(item) }
        }

        private fun formatRemainingLabel(trashedAt: Long?, retentionDays: Int): String {
            if (retentionDays <= 0) return "Kept manually"
            val ts = trashedAt ?: return "$retentionDays days left"
            val expiryMs = ts + retentionDays.toLong() * DAY_MS
            val remainingMs = expiryMs - System.currentTimeMillis()
            if (remainingMs <= 0L) return "Deletes soon"
            val daysLeft = ceil(remainingMs.toDouble() / DAY_MS.toDouble()).toInt().coerceAtLeast(1)
            return if (daysLeft == 1) "1 day left" else "$daysLeft days left"
        }
    }

    companion object {
        private const val DAY_MS = 86_400_000L

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<DoubtItem>() {
            override fun areItemsTheSame(oldItem: DoubtItem, newItem: DoubtItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DoubtItem, newItem: DoubtItem): Boolean =
                oldItem == newItem
        }
    }
}
