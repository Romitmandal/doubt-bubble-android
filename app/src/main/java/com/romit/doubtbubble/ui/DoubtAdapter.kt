package com.romit.doubtbubble.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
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
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class DoubtAdapter(
    private val onCopySession: (SessionGroup) -> Unit,
    private val onShareAllSession: (SessionGroup) -> Unit,
    private val onClearSession: (SessionGroup) -> Unit = {},
    private val onSessionMoreClick: (View, SessionGroup) -> Unit = { _, _ -> },
    private val onItemClick: (DoubtItem) -> Unit,
    private val onThumbnailClick: (DoubtItem, View) -> Unit,
    private val onShareClick: (DoubtItem) -> Unit,
    private val onSetSolved: (DoubtItem, Boolean, View) -> Unit,
    private val onMoveClick: (DoubtItem) -> Unit,
    private val onDeleteClick: (DoubtItem) -> Unit,
    private val onDoubtNoteClick: (DoubtItem) -> Unit = onItemClick,
    private val onSaveToVaultClick: (DoubtItem) -> Unit = {},
    private val onCopyToFolderClick: (DoubtItem) -> Unit = {},
    private val onRemoveFromVaultClick: (DoubtItem) -> Unit = {},
    private val onChangeMetaClick: (DoubtItem) -> Unit = {},
    private val onItemLongClick: (DoubtItem, String?, View) -> Unit = { _, _, _ -> },
    private val onThumbnailLongClick: (DoubtItem, String?, View) -> Unit = onItemLongClick,
    private val onToggleSelect: (DoubtItem) -> Unit = {},
    private val showVaultBadge: Boolean = true,
    private val resolveVaultSubjectName: (String?) -> String? = { null },
    private val isVaultOrphaned: (DoubtItem) -> Boolean = { false }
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
            val isExpanded: Boolean,
            val isFocal: Boolean = false
        ) : Row()

        data class DoubtRow(
            val doubt: DoubtItem,
            val isSelected: Boolean = false,
            val inSelectionMode: Boolean = false,
            val sectionKey: String? = null
        ) : Row()
    }

    private val timeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())
    private var latestGroups: List<DayGroup> = emptyList()
    private var latestFlatItems: List<DoubtItem> = emptyList()
    private var isFlatMode = false
    private val collapsedSectionKeys = mutableSetOf<String>()
    private val openActionMenuKeys = mutableSetOf<String>()
    private var selectionMode = false
    private var selectedIds: Set<String> = emptySet()
    private var subjectTintOverride: Int? = null
    private var activeSessionId: String? = null
    private var focalSectionKey: String? = null

    fun setSubjectTintOverride(color: Int?) {
        if (subjectTintOverride != color) {
            subjectTintOverride = color
            notifyDataSetChanged()
        }
    }

    fun setActiveSessionId(sessionId: String?) {
        if (activeSessionId != sessionId) {
            activeSessionId = sessionId
            focalSectionKey = resolveFocalSectionKey()
            rebuildRows()
        }
    }

    private fun resolveFocalSectionKey(): String? {
        val allSessions = latestGroups.flatMap { it.sessions }
        if (allSessions.isEmpty()) return null
        val activeMatch = activeSessionId?.let { id ->
            allSessions.firstOrNull { it.sessionId == id }?.sectionKey
        }
        return activeMatch ?: allSessions.firstOrNull()?.sectionKey
    }

    private val thumbHandler = Handler(Looper.getMainLooper())
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbnailCache = object : LruCache<String, Bitmap>(THUMB_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun submitGroups(groups: List<DayGroup>, onCommitted: (() -> Unit)? = null) {
        isFlatMode = false
        latestGroups = groups
        latestFlatItems = emptyList()
        rebuildRows(onCommitted)
    }

    fun submitFlatItems(items: List<DoubtItem>, onCommitted: (() -> Unit)? = null) {
        isFlatMode = true
        latestGroups = emptyList()
        latestFlatItems = items
        rebuildRows(onCommitted)
    }

    fun getDisplayedItems(): List<DoubtItem> =
        currentList.mapNotNull { (it as? Row.DoubtRow)?.doubt }

    fun setSelectionState(enabled: Boolean, ids: Set<String>) {
        val nextIds = if (enabled) ids.toSet() else emptySet()
        if (selectionMode == enabled && selectedIds == nextIds) return
        selectionMode = enabled
        selectedIds = nextIds
        rebuildRows()
    }

    fun evictThumbnail(path: String) {
        if (path.isBlank()) return
        val prefix = "$path:"
        thumbnailCache.snapshot().keys
            .filter { it == path || it.startsWith(prefix) }
            .forEach { thumbnailCache.remove(it) }
        currentList.forEachIndexed { index, row ->
            if (row is Row.DoubtRow && row.doubt.imagePath == path) {
                notifyItemChanged(index)
            }
        }
    }

    fun refreshStaleThumbnails() {
        val cachedKeys = thumbnailCache.snapshot().keys
        if (cachedKeys.isEmpty()) return
        currentList.forEachIndexed { index, row ->
            if (row is Row.DoubtRow) {
                val path = row.doubt.imagePath ?: return@forEachIndexed
                val currentKey = thumbnailCacheKey(path)
                val prefix = "$path:"
                val staleKeys = cachedKeys.filter { (it == path || it.startsWith(prefix)) && it != currentKey }
                if (staleKeys.isNotEmpty()) {
                    staleKeys.forEach { thumbnailCache.remove(it) }
                    notifyItemChanged(index)
                }
            }
        }
    }

    private fun thumbnailCacheKey(path: String): String {
        val file = File(path)
        return if (file.exists()) "$path:${file.lastModified()}:${file.length()}" else path
    }

    fun shutdown() {
        thumbHandler.removeCallbacksAndMessages(null)
        thumbExecutor.shutdownNow()
        thumbnailCache.evictAll()
    }

    private fun toggleSection(sectionKey: String) {
        if (!collapsedSectionKeys.add(sectionKey)) {
            collapsedSectionKeys.remove(sectionKey)
        }
        rebuildRows()
    }

    private fun rebuildRows(onCommitted: (() -> Unit)? = null) {
        if (isFlatMode) {
            submitList(
                latestFlatItems.map { item ->
                    Row.DoubtRow(
                        doubt = item,
                        isSelected = selectionMode && selectedIds.contains(item.id),
                        inSelectionMode = selectionMode,
                        sectionKey = null
                    )
                },
                onCommitted
            )
            return
        }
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
                    add(
                        Row.SessionHeader(
                            session = session,
                            isExpanded = expanded,
                            isFocal = (session.sectionKey == focalSectionKey)
                        )
                    )
                    if (expanded) {
                        for (doubt in session.doubts) {
                            add(
                                Row.DoubtRow(
                                    doubt = doubt,
                                    isSelected = selectionMode && selectedIds.contains(doubt.id),
                                    inSelectionMode = selectionMode,
                                    sectionKey = session.sectionKey
                                )
                            )
                        }
                    }
                }
            }
        }
        submitList(newRows, onCommitted)
    }

    private fun loadThumbnailAsync(path: String, target: android.widget.ImageView) {
        val cacheKey = thumbnailCacheKey(path)
        target.tag = cacheKey
        val cached = thumbnailCache.get(cacheKey)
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
                    thumbnailCache.put(cacheKey, bitmap)
                    thumbHandler.post {
                        if (target.tag == cacheKey && !bitmap.isRecycled) {
                            target.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeThumbnail(path: String): Bitmap? =
        ImageDecodeHelper.decodeSampledBitmap(
            file = File(path),
            maxWidthPx = THUMB_MAX_WIDTH_PX,
            maxHeightPx = THUMB_MAX_WIDTH_PX * 2,
            preferredConfig = Bitmap.Config.RGB_565
        )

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
            is Row.DoubtRow -> (holder as DoubtViewHolder).bind(
                row.doubt,
                row.isSelected,
                row.inSelectionMode,
                row.sectionKey
            )
        }
    }

    inner class DayHeaderViewHolder(
        private val binding: ItemDayHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: Row.DayHeader) {
            binding.root.animate().cancel()
            MotionTokens.cancelAllSprings(binding.root)
            binding.root.translationY = 0f
            binding.root.alpha = 1f
            val palette = AppThemeManager.palette(binding.root.context)
            binding.tvDayTitle.setTextColor(palette.textSecondary)
            binding.tvDayCount.setTextColor(palette.textTertiary)
            binding.vDayDivider.setBackgroundColor(palette.divider)
            binding.tvDayTitle.text = "Day ${row.dayNumber} • ${row.displayDate}"
            val countLabel = if (row.totalDoubtCount == 1) "1 item" else "${row.totalDoubtCount} items"
            binding.tvDayCount.text = if (row.resolvedCount > 0) {
                "$countLabel • ${row.resolvedCount} solved"
            } else {
                countLabel
            }
        }
    }

    inner class SessionHeaderViewHolder(
        private val binding: ItemSessionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundSectionKey: String? = null
        private var boundIsFocal: Boolean = false

        init {
            MotionTokens.attachPressFeedback(binding.cardSessionHeader, pressedScale = 0.97f, haptic = true)
        }

        fun bind(row: Row.SessionHeader) {
            binding.root.animate().cancel()
            MotionTokens.cancelAllSprings(binding.root)
            MotionTokens.cancelAllSprings(binding.layoutSessionActionsExpanded)
            MotionTokens.cancelAllSprings(binding.layoutSessionInfo)
            MotionTokens.cancelAllSprings(binding.layoutSessionBigCount)
            MotionTokens.cancelAllSprings(binding.btnSessionActionToggle)
            MotionTokens.cancelAllSprings(binding.ivSessionChevron)
            binding.root.scaleX = 1f
            binding.root.scaleY = 1f
            binding.root.translationY = 0f
            binding.root.alpha = 1f
            val ctx = binding.root.context
            val palette = AppThemeManager.palette(ctx)
            val density = ctx.resources.displayMetrics.density
            val session = row.session
            val isFocal = palette.isMono && row.isFocal
            boundSectionKey = session.sectionKey
            boundIsFocal = isFocal

            val count = session.doubts.size
            val orCount = session.doubts.count { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
            val doubtCount = session.doubts.count { it.category == DoubtItem.CATEGORY_DOUBT }
            val noteCount = session.doubts.count { it.category == DoubtItem.CATEGORY_NOTE }
            val resolved = session.doubts.count { it.isEffectivelySolved }
            val pending = (count - resolved).coerceAtLeast(0)
            val countLabel = if (count == 1) "1 item" else "$count items"
            val numeralValue = if (count > 0 && pending > 0) pending else count
            val isRunningActive = !activeSessionId.isNullOrBlank() && session.sessionId == activeSessionId

            binding.cardSessionHeader.radius = 26f * density
            binding.cardSessionHeader.strokeWidth = 0
            binding.cardSessionHeader.cardElevation = 0f
            binding.tvSessionBigCount.text = String.format(Locale.US, "%02d", numeralValue)

            val (iconRes, defaultTint, defaultTileBg) = when {
                session.isGeneral -> Triple(R.drawable.ic_folder, palette.textSecondary, palette.card)
                session.isQuickFallback -> Triple(R.drawable.ic_bolt, palette.dialOrange, palette.sessionStripBg)
                session.isCustom -> Triple(R.drawable.ic_tag, palette.vaultAccent, palette.vaultContainer)
                else -> Triple(R.drawable.ic_timer, palette.primary, palette.card)
            }
            binding.ivSessionIcon.setImageResource(iconRes)

            if (isFocal) {
                binding.cardSessionHeader.setCardBackgroundColor(palette.focalSurface)
                binding.cardSessionHeader.rippleColor = ColorStateList.valueOf(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(palette.focalOnSurface, 36)
                )
                binding.tvSessionTitle.setTextColor(palette.focalOnSurface)
                binding.tvSessionMeta.setTextColor(palette.focalMuted)
                binding.tvSessionBigCount.setTextColor(palette.focalOnSurface)
                binding.ivSessionChevron.imageTintList = ColorStateList.valueOf(palette.focalMuted)
                binding.layoutSessionActionsExpanded.background = AppThemeManager.pillDrawable(palette.focalDivider)
                binding.btnShareAllSession.imageTintList = ColorStateList.valueOf(palette.focalOnSurface)
                binding.btnCopySession.imageTintList = ColorStateList.valueOf(palette.focalOnSurface)
                binding.btnSessionMore.imageTintList = ColorStateList.valueOf(palette.focalMuted)
                AppThemeManager.applyIconTile(
                    binding.layoutSessionIconTile,
                    binding.ivSessionIcon,
                    palette.focalDivider,
                    palette.focalOnSurface,
                    radiusDp = 12f
                )
            } else {
                binding.cardSessionHeader.setCardBackgroundColor(
                    if (palette.isMono) palette.surfaceHigh else palette.surfaceLow
                )
                binding.cardSessionHeader.rippleColor = ColorStateList.valueOf(palette.rippleSubtle)
                binding.tvSessionTitle.setTextColor(palette.textPrimary)
                binding.tvSessionMeta.setTextColor(palette.textTertiary)
                binding.tvSessionBigCount.setTextColor(palette.textPrimary)
                binding.ivSessionChevron.imageTintList = ColorStateList.valueOf(palette.textTertiary)
                binding.layoutSessionActionsExpanded.background = AppThemeManager.pillDrawable(palette.card)
                binding.btnShareAllSession.imageTintList = ColorStateList.valueOf(palette.primary)
                binding.btnCopySession.imageTintList = ColorStateList.valueOf(palette.primary)
                binding.btnSessionMore.imageTintList = ColorStateList.valueOf(palette.textSecondary)
                AppThemeManager.applyIconTile(
                    binding.layoutSessionIconTile,
                    binding.ivSessionIcon,
                    if (palette.isMono) palette.card else defaultTileBg,
                    if (palette.isMono) palette.primary else defaultTint,
                    radiusDp = 12f
                )
            }

            val showGoldDot = isRunningActive || (count > 0 && pending == 0)
            binding.vSessionStatusDot.visibility = if (showGoldDot) View.VISIBLE else View.GONE
            if (showGoldDot) {
                binding.vSessionStatusDot.backgroundTintList = ColorStateList.valueOf(palette.goldAccent)
            }

            binding.tvSessionTitle.text = session.title

            val summaryParts = mutableListOf<String>()
            if (count > 0) {
                summaryParts.add(countLabel)
                if (orCount > 0) summaryParts.add("$orCount OR")
                if (doubtCount > 0) {
                    summaryParts.add("$doubtCount ${if (doubtCount == 1) "Doubt" else "Doubts"}")
                }
                if (noteCount > 0) {
                    summaryParts.add("$noteCount ${if (noteCount == 1) "Note" else "Notes"}")
                }
                if (resolved > 0) summaryParts.add("$resolved solved")
            } else {
                summaryParts.add("Empty section")
            }
            binding.tvSessionMeta.text = summaryParts.joinToString(" • ")

            binding.ivSessionChevron.rotation = if (row.isExpanded) 180f else 0f

            // Restore action menu state immediately without spurious animation on bind/recycle
            val isMenuOpen = openActionMenuKeys.contains(session.sectionKey)
            applyActionMenuState(isMenuOpen, animate = false)

            binding.btnShareAllSession.tooltipText = ctx.getString(R.string.share_all)
            binding.btnCopySession.tooltipText = ctx.getString(R.string.copy_all)
            binding.btnSessionMore.tooltipText = "More options"

            binding.btnSessionActionToggle.setOnClickListener {
                val nowOpen = if (openActionMenuKeys.contains(session.sectionKey)) {
                    openActionMenuKeys.remove(session.sectionKey)
                    false
                } else {
                    openActionMenuKeys.add(session.sectionKey)
                    true
                }
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                applyActionMenuState(nowOpen, animate = true)
            }

            binding.cardSessionHeader.setOnClickListener {
                openActionMenuKeys.remove(session.sectionKey)
                applyActionMenuState(open = false, animate = false)
                toggleSection(session.sectionKey)
            }
            binding.btnShareAllSession.setOnClickListener {
                openActionMenuKeys.remove(session.sectionKey)
                applyActionMenuState(open = false, animate = true)
                onShareAllSession(session)
            }
            binding.btnCopySession.setOnClickListener {
                openActionMenuKeys.remove(session.sectionKey)
                applyActionMenuState(open = false, animate = true)
                onCopySession(session)
            }
            binding.btnSessionMore.setOnClickListener { anchor ->
                onSessionMoreClick(anchor, session)
            }
        }

        private fun applyActionMenuState(open: Boolean, animate: Boolean) {
            val actions = binding.layoutSessionActionsExpanded
            val info = binding.layoutSessionInfo
            val bigCount = binding.layoutSessionBigCount
            val toggle = binding.btnSessionActionToggle
            val ctx = binding.root.context
            val density = ctx.resources.displayMetrics.density
            val slideDist = 28f * density
            val currentKey = boundSectionKey

            MotionTokens.cancelAllSprings(actions)
            MotionTokens.cancelAllSprings(info)
            MotionTokens.cancelAllSprings(bigCount)
            MotionTokens.cancelAllSprings(toggle)

            val palette = AppThemeManager.palette(ctx)
            toggle.setImageResource(if (open) R.drawable.ic_close else R.drawable.ic_more_horiz)
            val toggleColor = if (boundIsFocal) {
                if (open) palette.focalOnSurface else palette.focalMuted
            } else {
                if (open) palette.primary else palette.textSecondary
            }
            toggle.imageTintList = ColorStateList.valueOf(toggleColor)
            toggle.contentDescription = if (open) "Close session actions" else "Session actions"

            val shouldAnimate = animate && !MotionTokens.isReducedMotion(ctx)
            if (open) {
                actions.visibility = View.VISIBLE
                if (shouldAnimate) {
                    actions.alpha = 0f
                    actions.translationX = slideDist
                    MotionTokens.springTo(
                        view = actions,
                        property = androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_X,
                        finalValue = 0f,
                        stiffness = MotionTokens.SNAPPY_STIFFNESS,
                        dampingRatio = MotionTokens.SNAPPY_DAMPING
                    )
                    MotionTokens.springFade(actions, 1f)
                    MotionTokens.springFade(info, 0f)
                    MotionTokens.springFade(bigCount, 0f)
                    toggle.rotation = -90f
                    MotionTokens.springRotate(toggle, 0f)
                } else {
                    actions.alpha = 1f
                    actions.translationX = 0f
                    info.alpha = 0f
                    bigCount.alpha = 0f
                    toggle.rotation = 0f
                }
            } else {
                if (shouldAnimate && actions.visibility == View.VISIBLE) {
                    MotionTokens.springFade(info, 1f)
                    MotionTokens.springFade(bigCount, 1f)
                    MotionTokens.springTo(
                        view = actions,
                        property = androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_X,
                        finalValue = slideDist,
                        stiffness = MotionTokens.SNAPPY_STIFFNESS,
                        dampingRatio = MotionTokens.EFFECTS_DAMPING
                    )
                    MotionTokens.springFade(actions, 0f) {
                        if (boundSectionKey == currentKey && (currentKey == null || !openActionMenuKeys.contains(currentKey))) {
                            actions.visibility = View.GONE
                            actions.translationX = 0f
                        }
                    }
                    toggle.rotation = 90f
                    MotionTokens.springRotate(toggle, 0f)
                } else {
                    actions.visibility = View.GONE
                    actions.alpha = 0f
                    actions.translationX = 0f
                    info.alpha = 1f
                    bigCount.alpha = 1f
                    toggle.rotation = 0f
                }
            }
        }
    }

    inner class DoubtViewHolder(
        private val binding: ItemDoubtBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            MotionTokens.attachPressFeedback(binding.root, pressedScale = 0.97f, haptic = true)
        }

        fun bind(
            item: DoubtItem,
            isSelected: Boolean,
            inSelectionMode: Boolean,
            sectionKey: String?
        ) {
            binding.root.animate().cancel()
            MotionTokens.cancelAllSprings(binding.root)
            binding.root.scaleX = 1f
            binding.root.scaleY = 1f
            binding.root.translationX = 0f
            binding.root.translationY = 0f
            binding.root.alpha = 1f
            binding.root.isEnabled = true
            binding.root.isClickable = true
            val ctx = binding.root.context
            val palette = AppThemeManager.palette(ctx)
            val accent = subjectTintOverride ?: palette.primary
            val density = ctx.resources.displayMetrics.density
            val displayLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
            val isSolved = item.isEffectivelySolved

            binding.tvDoubtTitle.text = displayLabel
            binding.tvDoubtTitle.setTextColor(palette.textPrimary)
            binding.tvCardMetaLine.setTextColor(palette.textTertiary)
            binding.tvDoubtNotePreview.setTextColor(palette.textSecondary)
            binding.tvDoubtContent.setTextColor(palette.textSecondary)
            binding.tvCustomTagsLine.setTextColor(palette.textTertiary)
            binding.tvResolvedBadge.background = AppThemeManager.pillDrawable(
                if (palette.isMono) palette.goldContainer else palette.successContainer
            )
            binding.tvResolvedBadge.setTextColor(
                if (palette.isMono) palette.goldText else palette.success
            )
            binding.cbSolved.buttonTintList = ColorStateList.valueOf(
                if (palette.isMono) palette.goldAccent else palette.success
            )
            binding.btnShare.imageTintList = ColorStateList.valueOf(accent)
            binding.btnMore.imageTintList = ColorStateList.valueOf(palette.textSecondary)
            binding.cardThumbnail.setCardBackgroundColor(palette.inputBg)
            binding.cardThumbnail.strokeWidth = 0

            val formattedTime = try {
                Instant.ofEpochMilli(item.createdAtMillis)
                    .atZone(ZoneId.systemDefault())
                    .toLocalTime()
                    .format(timeFormatter)
                    .lowercase(Locale.getDefault())
            } catch (_: Exception) {
                ""
            }

            // Single clean muted meta-line (e.g. "DB-23 • DOUBT • 05:39 pm")
            val categoryText = when (item.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> "OR"
                DoubtItem.CATEGORY_DOUBT -> "DOUBT"
                else -> ctx.getString(R.string.category_note)
            }
            val displaySubject = if (item.isVaulted) {
                resolveVaultSubjectName(item.vaultSubjectId)?.takeIf { it.isNotBlank() }
                    ?: item.subject
            } else {
                item.subject
            }
            val metaParts = mutableListOf<String>()
            if (item.shortCode.isNotBlank()) metaParts.add(item.shortCode)
            metaParts.add(categoryText)
            if (displaySubject.isNotBlank() && showVaultBadge) metaParts.add(displaySubject)
            if (showVaultBadge && item.isVaulted) {
                metaParts.add(if (isVaultOrphaned(item)) "Unfiled Vault" else "Vault")
            }
            if (formattedTime.isNotBlank()) metaParts.add(formattedTime)
            binding.tvCardMetaLine.text = metaParts.joinToString(" • ")

            // Custom tags displayed quietly on footer line only when present
            if (item.tags.isNotEmpty()) {
                binding.tvCustomTagsLine.visibility = View.VISIBLE
                binding.tvCustomTagsLine.text = item.tags.joinToString("  •  ") { "#$it" }
            } else {
                binding.tvCustomTagsLine.visibility = View.GONE
                binding.tvCustomTagsLine.text = ""
            }

            val triggerCardMultiSelectLongClick = View.OnLongClickListener { v ->
                v.performHapticFeedback(
                    HapticFeedbackConstants.CLOCK_TICK,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                )
                if (inSelectionMode) {
                    onToggleSelect(item)
                } else {
                    onItemLongClick(item, sectionKey, v)
                }
                true
            }

            // Borderless cards relying on subtle surface elevation; crisp border only when selected
            if (inSelectionMode) {
                binding.cbSolved.visibility = View.GONE
                binding.cbSolved.setOnCheckedChangeListener(null)
                binding.cbSolved.setOnLongClickListener(null)
                binding.layoutSelectCheck.visibility = View.VISIBLE
                if (isSelected) {
                    binding.ivSelectCheck.background = AppThemeManager.pillDrawable(accent)
                    binding.ivSelectCheck.imageTintList = ColorStateList.valueOf(AppThemeManager.contrastInkFor(accent))
                    AppThemeManager.applyCardChrome(
                        card = binding.cardDoubtRoot,
                        palette = palette,
                        strokeWidthPx = (2f * density).toInt(),
                        strokeColor = accent
                    )
                    binding.cardDoubtRoot.setCardBackgroundColor(
                        if (palette.isMono) palette.surfaceHigh else palette.primaryContainer
                    )
                } else {
                    binding.ivSelectCheck.background = AppThemeManager.pillDrawable(
                        android.graphics.Color.TRANSPARENT,
                        strokeColor = palette.textTertiary,
                        strokeWidthPx = (1.5f * density).toInt().coerceAtLeast(1)
                    )
                    binding.ivSelectCheck.imageTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
                    AppThemeManager.applyCardChrome(binding.cardDoubtRoot, palette)
                }
            } else {
                binding.layoutSelectCheck.visibility = View.GONE
                binding.cbSolved.visibility = View.VISIBLE
                binding.cbSolved.setOnCheckedChangeListener(null)
                binding.cbSolved.isChecked = isSolved
                binding.cbSolved.setOnCheckedChangeListener { buttonView, checked ->
                    onSetSolved(item, checked, buttonView)
                }
                binding.cbSolved.setOnLongClickListener(triggerCardMultiSelectLongClick)
                AppThemeManager.applyCardChrome(binding.cardDoubtRoot, palette)
            }

            if (isSolved) {
                binding.tvResolvedBadge.visibility = View.VISIBLE
                binding.tvDoubtTitle.paintFlags =
                    binding.tvDoubtTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                binding.root.alpha = if (inSelectionMode && isSelected) 0.94f else 0.78f
            } else {
                binding.tvResolvedBadge.visibility = View.GONE
                binding.tvDoubtTitle.paintFlags =
                    binding.tvDoubtTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                binding.root.alpha = 1.0f
            }

            val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
            if (imgPath != null && File(imgPath).exists()) {
                binding.cardThumbnail.visibility = View.VISIBLE
                binding.ivThumbnail.tag = imgPath
                loadThumbnailAsync(imgPath, binding.ivThumbnail)
                binding.cardThumbnail.setOnClickListener { thumb ->
                    if (inSelectionMode) onToggleSelect(item) else onThumbnailClick(item, thumb)
                }
                binding.cardThumbnail.setOnLongClickListener { v ->
                    if (inSelectionMode) {
                        v.performHapticFeedback(
                            HapticFeedbackConstants.CLOCK_TICK,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                        )
                        onToggleSelect(item)
                    } else {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onThumbnailLongClick(item, sectionKey, v)
                    }
                    true
                }

                val notePreview = item.content.trim()
                if (notePreview.isNotBlank()) {
                    binding.tvDoubtNotePreview.visibility = View.VISIBLE
                    binding.tvDoubtNotePreview.text = SolutionTextFormatter.format(
                        notePreview,
                        darkSurface = palette.isDark
                    )
                } else {
                    binding.tvDoubtNotePreview.visibility = View.GONE
                    binding.tvDoubtNotePreview.text = ""
                }
                binding.tvDoubtContent.visibility = View.GONE
            } else {
                binding.cardThumbnail.visibility = View.GONE
                binding.cardThumbnail.setOnClickListener(null)
                binding.cardThumbnail.setOnLongClickListener(null)
                binding.ivThumbnail.tag = null
                binding.ivThumbnail.setImageDrawable(null)
                binding.tvDoubtNotePreview.visibility = View.GONE
                binding.tvDoubtNotePreview.text = ""
                if (item.content.isNotBlank()) {
                    binding.tvDoubtContent.visibility = View.VISIBLE
                    binding.tvDoubtContent.text = SolutionTextFormatter.format(
                        item.content,
                        darkSurface = palette.isDark
                    )
                } else {
                    binding.tvDoubtContent.visibility = View.VISIBLE
                    binding.tvDoubtContent.text = if (imgPath != null) "(Image missing)" else "(No text details)"
                }
            }

            binding.root.setOnClickListener {
                if (inSelectionMode) onToggleSelect(item) else onItemClick(item)
            }
            binding.root.setOnLongClickListener(triggerCardMultiSelectLongClick)
            binding.btnShare.isEnabled = !inSelectionMode
            binding.btnMore.isEnabled = !inSelectionMode
            binding.btnShare.alpha = if (inSelectionMode) 0.35f else 1f
            binding.btnMore.alpha = if (inSelectionMode) 0.35f else 1f
            binding.btnShare.setOnClickListener {
                if (!inSelectionMode) onShareClick(item)
            }
            binding.btnMore.setOnClickListener { anchor ->
                if (inSelectionMode) return@setOnClickListener
                val popup = PopupMenu(anchor.context, anchor)
                val editLabel = if (!item.imagePath.isNullOrBlank()) {
                    if (item.content.isBlank()) "Edit / Add Doubt" else "Edit Doubt"
                } else {
                    "Edit"
                }
                popup.menu.add(0, MENU_EDIT, 0, editLabel)
                popup.menu.add(0, MENU_META, 1, "Change Category / Tags")
                popup.menu.add(0, MENU_VAULT, 2, if (item.isVaulted) "Move in Vault" else "Save to Vault")
                popup.menu.add(0, MENU_COPY_TO_FOLDER, 3, "Copy to Folder…")
                if (item.isVaulted) {
                    popup.menu.add(0, MENU_UNVAULT, 4, "Remove from Vault")
                }
                popup.menu.add(0, MENU_MOVE_SESSION, 5, "Move to Session")
                popup.menu.add(0, MENU_DELETE, 6, "Delete")
                popup.setOnMenuItemClickListener { menuItem ->
                    when (menuItem.itemId) {
                        MENU_EDIT -> onItemClick(item)
                        MENU_META -> onChangeMetaClick(item)
                        MENU_VAULT -> onSaveToVaultClick(item)
                        MENU_COPY_TO_FOLDER -> onCopyToFolderClick(item)
                        MENU_UNVAULT -> onRemoveFromVaultClick(item)
                        MENU_MOVE_SESSION -> onMoveClick(item)
                        MENU_DELETE -> onDeleteClick(item)
                    }
                    true
                }
                popup.show()
            }
        }
    }

    companion object {
        private const val MENU_EDIT = 1
        private const val MENU_META = 2
        private const val MENU_VAULT = 3
        private const val MENU_UNVAULT = 4
        private const val MENU_MOVE_SESSION = 5
        private const val MENU_DELETE = 6
        private const val MENU_COPY_TO_FOLDER = 7
        private const val VIEW_TYPE_DAY_HEADER = 0
        private const val VIEW_TYPE_SESSION_HEADER = 1
        private const val VIEW_TYPE_DOUBT = 2
        private const val THUMB_CACHE_MAX_BYTES = 4 * 1024 * 1024
        private const val THUMB_MAX_WIDTH_PX = 480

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
