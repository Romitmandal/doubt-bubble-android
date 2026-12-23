package com.romit.doubtbubble.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.R
import com.romit.doubtbubble.databinding.ItemVaultChapterBinding
import com.romit.doubtbubble.databinding.ItemVaultSubjectBinding
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject

class VaultAdapter(
    private val onSubjectClick: (VaultSubject) -> Unit,
    private val onSubjectRename: (VaultSubject) -> Unit,
    private val onSubjectDelete: (VaultSubject) -> Unit,
    private val onChapterClick: (VaultChapter) -> Unit,
    private val onChapterRename: (VaultChapter) -> Unit,
    private val onChapterDelete: (VaultChapter) -> Unit,
    private val onSubjectRevise: (VaultSubject) -> Unit = {},
    private val onChapterRevise: (VaultChapter) -> Unit = {},
    private val onRingCompleted100: (View) -> Unit = {}
) : ListAdapter<VaultAdapter.VaultRow, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    private val lastSeenFolderStats = mutableMapOf<String, Pair<Int, Int>>()

    sealed class VaultRow {
        data class SubjectRow(
            val subject: VaultSubject,
            val chapterCount: Int,
            val solvedCount: Int,
            val totalCount: Int
        ) : VaultRow()

        data class ChapterRow(
            val chapter: VaultChapter,
            val accentColorHex: String,
            val subfolderCount: Int,
            val solvedCount: Int,
            val totalCount: Int,
            val orCount: Int,
            val doubtCount: Int
        ) : VaultRow()
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is VaultRow.SubjectRow -> VIEW_TYPE_SUBJECT
        is VaultRow.ChapterRow -> VIEW_TYPE_CHAPTER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_SUBJECT -> SubjectViewHolder(
                ItemVaultSubjectBinding.inflate(inflater, parent, false)
            )
            else -> ChapterViewHolder(
                ItemVaultChapterBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is VaultRow.SubjectRow -> (holder as SubjectViewHolder).bind(row)
            is VaultRow.ChapterRow -> (holder as ChapterViewHolder).bind(row)
        }
    }

    inner class SubjectViewHolder(
        private val binding: ItemVaultSubjectBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            MotionTokens.attachPressFeedback(binding.root, pressedScale = 0.97f, haptic = true)
        }

        fun bind(row: VaultRow.SubjectRow) {
            MotionTokens.cancelAllSprings(binding.root)
            binding.root.scaleX = 1f
            binding.root.scaleY = 1f
            binding.root.translationY = 0f
            binding.root.alpha = 1f
            val ctx = binding.root.context
            val palette = AppThemeManager.palette(ctx)
            val subject = row.subject
            val tint = AppThemeManager.resolveSubjectTint(subject.name, subject.colorHex, palette)
            AppThemeManager.applyCardChrome(binding.root, palette)
            binding.tvSubjectName.setTextColor(palette.textPrimary)
            binding.tvSubjectMeta.setTextColor(palette.textTertiary)
            binding.btnSubjectMore.imageTintList = ColorStateList.valueOf(palette.textTertiary)
            binding.vSubjectAccentBar.backgroundTintList = ColorStateList.valueOf(tint.color)
            binding.tvSubjectName.text = subject.name
            val chLabel = if (row.chapterCount == 1) "1 folder" else "${row.chapterCount} folders"
            val itemLabel = if (row.totalCount == 1) "1 item" else "${row.totalCount} items"
            binding.tvSubjectMeta.text = "$chLabel • $itemLabel"

            binding.ringSubjectProgress.onCompleted100 = onRingCompleted100
            binding.ringSubjectProgress.setAccentColor(tint.color)
            val subKey = "sub:${subject.id}"
            val prevSub = lastSeenFolderStats[subKey]
            val subJustCompleted = prevSub != null && prevSub.second > 0 &&
                prevSub.first < prevSub.second &&
                row.totalCount > 0 && row.solvedCount >= row.totalCount
            val subFromFraction = if (subJustCompleted && prevSub != null) {
                prevSub.first.toFloat() / prevSub.second.toFloat()
            } else {
                null
            }
            lastSeenFolderStats[subKey] = row.solvedCount to row.totalCount
            binding.ringSubjectProgress.setProgress(
                solved = row.solvedCount,
                total = row.totalCount,
                animate = true,
                animateKey = subKey,
                animateFromFraction = subFromFraction,
                forceCompleteCelebration = subJustCompleted
            )

            binding.root.setOnClickListener { onSubjectClick(subject) }
            binding.btnSubjectMore.setOnClickListener { anchor ->
                val popup = PopupMenu(anchor.context, anchor)
                if (row.totalCount > row.solvedCount) {
                    popup.menu.add(0, MENU_REVISE, 0, "Revise Unsolved (${row.totalCount - row.solvedCount})")
                }
                popup.menu.add(0, MENU_RENAME, 1, "Rename / Color")
                popup.menu.add(0, MENU_DELETE, 2, "Delete")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        MENU_REVISE -> onSubjectRevise(subject)
                        MENU_RENAME -> onSubjectRename(subject)
                        MENU_DELETE -> onSubjectDelete(subject)
                    }
                    true
                }
                popup.show()
            }
        }
    }

    inner class ChapterViewHolder(
        private val binding: ItemVaultChapterBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            MotionTokens.attachPressFeedback(binding.root, pressedScale = 0.97f, haptic = true)
        }

        fun bind(row: VaultRow.ChapterRow) {
            MotionTokens.cancelAllSprings(binding.root)
            binding.root.scaleX = 1f
            binding.root.scaleY = 1f
            binding.root.translationY = 0f
            binding.root.alpha = 1f
            val ctx = binding.root.context
            val palette = AppThemeManager.palette(ctx)
            val chapter = row.chapter
            val tint = AppThemeManager.resolveSubjectTint(null, row.accentColorHex, palette)
            AppThemeManager.applyCardChrome(binding.root, palette)
            binding.tvChapterName.setTextColor(palette.textPrimary)
            binding.tvChapterMeta.setTextColor(palette.textTertiary)
            binding.btnChapterMore.imageTintList = ColorStateList.valueOf(palette.textTertiary)
            AppThemeManager.applyIconTile(
                tile = binding.layoutChapterIconTile,
                icon = binding.ivChapterIcon,
                bgColor = tint.containerBg,
                iconTint = tint.color
            )
            binding.tvChapterName.text = chapter.name

            val parts = mutableListOf<String>()
            if (row.subfolderCount > 0) {
                parts.add(if (row.subfolderCount == 1) "1 folder" else "${row.subfolderCount} folders")
            }
            parts.add(if (row.totalCount == 1) "1 item" else "${row.totalCount} items")
            if (row.orCount > 0) parts.add("${row.orCount} OR")
            if (row.doubtCount > 0) {
                parts.add("${row.doubtCount} ${if (row.doubtCount == 1) "Doubt" else "Doubts"}")
            }
            binding.tvChapterMeta.text = parts.joinToString(" • ")

            binding.ringChapterProgress.onCompleted100 = onRingCompleted100
            binding.ringChapterProgress.setAccentColor(tint.color)
            val chKey = "ch:${chapter.id}"
            val prevCh = lastSeenFolderStats[chKey]
            val chJustCompleted = prevCh != null && prevCh.second > 0 &&
                prevCh.first < prevCh.second &&
                row.totalCount > 0 && row.solvedCount >= row.totalCount
            val chFromFraction = if (chJustCompleted && prevCh != null) {
                prevCh.first.toFloat() / prevCh.second.toFloat()
            } else {
                null
            }
            lastSeenFolderStats[chKey] = row.solvedCount to row.totalCount
            binding.ringChapterProgress.setProgress(
                solved = row.solvedCount,
                total = row.totalCount,
                animate = true,
                animateKey = chKey,
                animateFromFraction = chFromFraction,
                forceCompleteCelebration = chJustCompleted
            )

            binding.root.setOnClickListener { onChapterClick(chapter) }
            binding.btnChapterMore.setOnClickListener { anchor ->
                val popup = PopupMenu(anchor.context, anchor)
                if (row.totalCount > row.solvedCount) {
                    popup.menu.add(0, MENU_REVISE, 0, "Revise Unsolved (${row.totalCount - row.solvedCount})")
                }
                popup.menu.add(0, MENU_RENAME, 1, "Rename")
                popup.menu.add(0, MENU_DELETE, 2, "Delete")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        MENU_REVISE -> onChapterRevise(chapter)
                        MENU_RENAME -> onChapterRename(chapter)
                        MENU_DELETE -> onChapterDelete(chapter)
                    }
                    true
                }
                popup.show()
            }
        }
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }

    companion object {
        private const val VIEW_TYPE_SUBJECT = 0
        private const val VIEW_TYPE_CHAPTER = 1
        private const val MENU_REVISE = 1
        private const val MENU_RENAME = 2
        private const val MENU_DELETE = 3

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<VaultRow>() {
            override fun areItemsTheSame(oldItem: VaultRow, newItem: VaultRow): Boolean = when {
                oldItem is VaultRow.SubjectRow && newItem is VaultRow.SubjectRow ->
                    oldItem.subject.id == newItem.subject.id
                oldItem is VaultRow.ChapterRow && newItem is VaultRow.ChapterRow ->
                    oldItem.chapter.id == newItem.chapter.id
                else -> false
            }

            override fun areContentsTheSame(oldItem: VaultRow, newItem: VaultRow): Boolean =
                oldItem == newItem
        }
    }
}
