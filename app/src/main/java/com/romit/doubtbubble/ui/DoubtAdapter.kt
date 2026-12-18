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
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.databinding.ItemDayHeaderBinding
import com.romit.doubtbubble.databinding.ItemDoubtBinding
import com.romit.doubtbubble.databinding.ItemSessionHeaderBinding
import com.romit.doubtbubble.model.DoubtItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class DoubtAdapter(
    private val onCopySession: (SessionGroup) -> Unit,
    private val onClearSession: (SessionGroup) -> Unit,
    private val onItemClick: (DoubtItem) -> Unit,
    private val onToggleResolved: (DoubtItem) -> Unit,
    private val onDeleteClick: (DoubtItem) -> Unit
) : ListAdapter<DoubtAdapter.Row, RecyclerView.ViewHolder>(DIFF_CALLBACK) {

    sealed class Row {
        data class DayHeader(
            val dayNumber: Int,
            val dateIso: String,
            val displayDate: String,
            val totalDoubtCount: Int,
            val resolvedCount: Int
        ) : Row()

        data class SessionHeader(
            val session: SessionGroup,
            val isExpanded: Boolean
        ) : Row()

        data class DoubtRow(val doubt: DoubtItem) : Row()
    }

    private val timeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())
    private var latestGroups: List<DayGroup> = emptyList()
    private val collapsedSectionKeys = mutableSetOf<String>()

    fun submitGroups(groups: List<DayGroup>) {
        latestGroups = groups
        rebuildRows()
    }

    private fun toggleSection(sectionKey: String) {
        if (!collapsedSectionKeys.add(sectionKey)) {
            collapsedSectionKeys.remove(sectionKey)
        }
        rebuildRows()
    }

    private fun rebuildRows() {
        val newRows = buildList {
            for (day in latestGroups) {
                add(
                    Row.DayHeader(
                        dayNumber = day.dayNumber,
                        dateIso = day.dateIso,
                        displayDate = day.displayDate,
                        totalDoubtCount = day.totalDoubtCount,
                        resolvedCount = day.resolvedCount
                    )
                )
                for (session in day.sessions) {
                    val expanded = !collapsedSectionKeys.contains(session.sectionKey)
                    add(Row.SessionHeader(session = session, isExpanded = expanded))
                    if (expanded) {
                        for (doubt in session.doubts) {
                            add(Row.DoubtRow(doubt))
                        }
                    }
                }
            }
        }
        submitList(newRows)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is Row.DayHeader -> VIEW_TYPE_DAY_HEADER
        is Row.SessionHeader -> VIEW_TYPE_SESSION_HEADER
        is Row.DoubtRow -> VIEW_TYPE_DOUBT
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_DAY_HEADER -> DayHeaderViewHolder(
                ItemDayHeaderBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_SESSION_HEADER -> SessionHeaderViewHolder(
                ItemSessionHeaderBinding.inflate(inflater, parent, false)
            )
            else -> DoubtViewHolder(
                ItemDoubtBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is Row.DayHeader -> (holder as DayHeaderViewHolder).bind(row)
            is Row.SessionHeader -> (holder as SessionHeaderViewHolder).bind(row)
            is Row.DoubtRow -> (holder as DoubtViewHolder).bind(row.doubt)
        }
    }

    inner class DayHeaderViewHolder(
        private val binding: ItemDayHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: Row.DayHeader) {
            binding.tvDayTitle.text = "Day ${row.dayNumber} • ${row.displayDate}"
            val countLabel = if (row.totalDoubtCount == 1) "1 doubt" else "${row.totalDoubtCount} doubts"
            binding.tvDayCount.text = if (row.resolvedCount > 0) {
                "$countLabel • ${row.resolvedCount} resolved"
            } else {
                countLabel
            }
        }
    }

    inner class SessionHeaderViewHolder(
        private val binding: ItemSessionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: Row.SessionHeader) {
            val session = row.session
            val count = session.doubts.size
            val resolved = session.doubts.count { it.resolved }
            val countLabel = if (count == 1) "1 doubt" else "$count doubts"

            binding.tvSessionEmoji.text = if (session.isGeneral) "📂" else "⏱"
            binding.tvSessionTitle.text = "${session.title} ($countLabel)"
            binding.tvSessionMeta.text = if (resolved > 0) {
                "$resolved resolved • Tap to ${if (row.isExpanded) "collapse" else "expand"}"
            } else {
                "Tap to ${if (row.isExpanded) "collapse" else "expand"}"
            }

            binding.ivSessionChevron.animate().cancel()
            binding.ivSessionChevron.rotation = if (row.isExpanded) 180f else 0f

            binding.cardSessionHeader.setOnClickListener {
                toggleSection(session.sectionKey)
            }
            binding.btnCopySession.setOnClickListener {
                onCopySession(session)
            }
            binding.btnClearSession.setOnClickListener {
                onClearSession(session)
            }
        }
    }

    inner class DoubtViewHolder(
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
        private const val VIEW_TYPE_DAY_HEADER = 0
        private const val VIEW_TYPE_SESSION_HEADER = 1
        private const val VIEW_TYPE_DOUBT = 2

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean {
                return when {
                    oldItem is Row.DayHeader && newItem is Row.DayHeader ->
                        oldItem.dateIso == newItem.dateIso
                    oldItem is Row.SessionHeader && newItem is Row.SessionHeader ->
                        oldItem.session.sectionKey == newItem.session.sectionKey
                    oldItem is Row.DoubtRow && newItem is Row.DoubtRow ->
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
