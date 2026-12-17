package com.romit.doubtbubble.ui

import android.graphics.Paint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository.DayGroup
import com.romit.doubtbubble.databinding.ItemDayHeaderBinding
import com.romit.doubtbubble.databinding.ItemDoubtBinding
import com.romit.doubtbubble.model.DoubtItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class DoubtAdapter(
    private val onCopyDay: (DayGroup) -> Unit,
    private val onItemClick: (DoubtItem) -> Unit,
    private val onToggleResolved: (DoubtItem) -> Unit,
    private val onDeleteClick: (DoubtItem) -> Unit
) : ListAdapter<DoubtAdapter.Row, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    sealed class Row {
        data class Header(val group: DayGroup) : Row()
        data class Item(val doubt: DoubtItem) : Row()
    }

    private val timeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())

    fun submitGroups(groups: List<DayGroup>) {
        val newRows = buildList {
            for (group in groups) {
                add(Row.Header(group))
                for (doubt in group.doubts) {
                    add(Row.Item(doubt))
                }
            }
        }
        submitList(newRows)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is Row.Header -> VIEW_TYPE_HEADER
        is Row.Item -> VIEW_TYPE_ITEM
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_HEADER) {
            HeaderViewHolder(ItemDayHeaderBinding.inflate(inflater, parent, false))
        } else {
            ItemViewHolder(ItemDoubtBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is Row.Header -> (holder as HeaderViewHolder).bind(row.group)
            is Row.Item -> (holder as ItemViewHolder).bind(row.doubt)
        }
    }

    inner class HeaderViewHolder(
        private val binding: ItemDayHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(group: DayGroup) {
            binding.tvDayTitle.text = "Day ${group.dayNumber} • ${group.displayDate}"
            val total = group.doubts.size
            val resolvedCount = group.doubts.count { it.resolved }
            val countLabel = if (total == 1) "1 doubt" else "$total doubts"
            binding.tvDayCount.text = if (resolvedCount > 0) {
                "$countLabel • $resolvedCount resolved"
            } else {
                countLabel
            }
            binding.btnCopyAll.setOnClickListener { onCopyDay(group) }
        }
    }

    inner class ItemViewHolder(
        private val binding: ItemDoubtBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: DoubtItem) {
            val ctx = binding.root.context
            binding.tvDoubtTitle.text = item.title
            binding.tvDoubtContent.text = item.content.ifBlank { "(No text details)" }

            if (item.subject.isNotBlank()) {
                binding.tvSubjectBadge.visibility = View.VISIBLE
                binding.tvSubjectBadge.text = item.subject
            } else {
                binding.tvSubjectBadge.visibility = View.GONE
            }

            if (item.resolved) {
                binding.tvResolvedBadge.visibility = View.VISIBLE
                binding.tvDoubtTitle.paintFlags =
                    binding.tvDoubtTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                binding.root.alpha = 0.78f
                binding.btnResolve.setColorFilter(ContextCompat.getColor(ctx, R.color.success))
            } else {
                binding.tvResolvedBadge.visibility = View.GONE
                binding.tvDoubtTitle.paintFlags =
                    binding.tvDoubtTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                binding.root.alpha = 1.0f
                binding.btnResolve.setColorFilter(ContextCompat.getColor(ctx, R.color.text_secondary))
            }

            val formattedTime = try {
                Instant.ofEpochMilli(item.createdAtMillis)
                    .atZone(ZoneId.systemDefault())
                    .toLocalTime()
                    .format(timeFormatter)
            } catch (_: Exception) {
                ""
            }
            binding.tvTimestamp.text = formattedTime

            binding.root.setOnClickListener { onItemClick(item) }
            binding.btnEdit.setOnClickListener { onItemClick(item) }
            binding.btnResolve.setOnClickListener { onToggleResolved(item) }
            binding.btnDelete.setOnClickListener { onDeleteClick(item) }
        }
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_ITEM = 1

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean {
                return when {
                    oldItem is Row.Header && newItem is Row.Header ->
                        oldItem.group.dateIso == newItem.group.dateIso
                    oldItem is Row.Item && newItem is Row.Item ->
                        oldItem.doubt.id == newItem.doubt.id
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean {
                return oldItem == newItem
            }
        }
    }
}
