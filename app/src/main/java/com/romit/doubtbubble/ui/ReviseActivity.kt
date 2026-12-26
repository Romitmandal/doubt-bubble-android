package com.romit.doubtbubble.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivityReviseBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Minimal full-view Active Recall screen for any Vault Chapter or Subject.
 * Features: full-bleed in-place pinch-to-zoom question image, horizontal pager
 * (swipe left = next, swipe right = previous), subtle faded edge arrow fallbacks,
 * and only "Still Stuck" and "Got It!" pinned at the bottom.
 */
class ReviseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReviseBinding
    private lateinit var repository: DoubtRepository
    private lateinit var vaultRepo: VaultRepository
    private lateinit var activePalette: AppThemeManager.Palette
    private var activeSubjectTint: AppThemeManager.SubjectTint? = null

    private val imageExecutor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var bitmapCache: LruCache<String, Bitmap>

    private val initialItems = mutableListOf<DoubtItem>()
    private val deckItems = mutableListOf<DoubtItem>()
    private var currentIndex = 0
    private var masteredCount = 0
    private var totalUniqueCount = 0
    private var hasCelebratedComplete = false

    private lateinit var pagerLayoutManager: LinearLayoutManager
    private lateinit var snapHelper: PagerSnapHelper
    private lateinit var pagerAdapter: RevisePagerAdapter

    private val repoListener: () -> Unit = {
        refreshDeckMetadata()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReviseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        AppThemeManager.applyWindowChrome(this, activePalette)

        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024L).coerceAtLeast(16L * 1024L)
        val cacheSizeKb = (maxMemKb / 8L).coerceIn(8L * 1024L, 28L * 1024L).toInt()
        bitmapCache = object : LruCache<String, Bitmap>(cacheSizeKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }

        val chapterId = intent.getStringExtra(EXTRA_CHAPTER_ID)
        val subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)
        val unsolvedOnly = intent.getBooleanExtra(EXTRA_UNSOLVED_ONLY, false)
        val reviseAllVaulted = intent.getBooleanExtra(EXTRA_REVISE_ALL_VAULTED, false)

        val resolvedSubject = subjectId?.let { vaultRepo.getSubjectById(it) }
            ?: chapterId?.let { vaultRepo.getChapterById(it)?.subjectId }?.let { vaultRepo.getSubjectById(it) }
        activeSubjectTint = resolvedSubject?.let {
            AppThemeManager.resolveSubjectTint(it.name, it.colorHex, activePalette)
        }
        applyThemePalette()

        val rawLoaded = when {
            reviseAllVaulted -> repository.getAllUnsolvedVaultedDoubts()
            !chapterId.isNullOrBlank() -> {
                val subtreeIds = vaultRepo.getDescendantChapterIds(chapterId, includeSelf = true)
                    .ifEmpty { setOf(chapterId) }
                repository.getDoubtsForVaultChapterIds(subtreeIds, unsolvedOnly)
            }
            !subjectId.isNullOrBlank() -> repository.getDoubtsForVaultSubject(subjectId, unsolvedOnly)
            else -> emptyList()
        }

        // Parent folders (aggregating child subfolders) exclude "copy"-tagged items so duplicates
        // never mix into parent Active Recall. Leaf folders include all of their own items.
        val isParentQueue = when {
            reviseAllVaulted -> true
            !chapterId.isNullOrBlank() -> {
                val ch = vaultRepo.getChapterById(chapterId)
                ch != null && vaultRepo.getChildChapters(ch.subjectId, ch.id).isNotEmpty()
            }
            !subjectId.isNullOrBlank() -> {
                vaultRepo.getChildChapters(subjectId, parentChapterId = null).isNotEmpty()
            }
            else -> false
        }
        val skippedCopiedCount: Int
        val loaded = if (isParentQueue) {
            val filtered = rawLoaded.filterNot { it.isCopy }
            skippedCopiedCount = rawLoaded.size - filtered.size
            filtered
        } else {
            skippedCopiedCount = 0
            rawLoaded
        }

        setupPager()
        setupControls()

        if (savedInstanceState != null) {
            val savedIds = savedInstanceState.getStringArrayList(STATE_REMAINING_IDS)
            if (savedIds != null) {
                val savedInitialIds = savedInstanceState.getStringArrayList(STATE_INITIAL_IDS)
                val restoredInitial = if (!savedInitialIds.isNullOrEmpty()) {
                    savedInitialIds.mapNotNull { id -> repository.getDoubtById(id) }
                } else {
                    loaded
                }
                initialItems.clear()
                initialItems.addAll(restoredInitial)
                if (initialItems.isEmpty()) {
                    finish()
                    return
                }
                val restoredDeck = savedIds.mapNotNull { id -> repository.getDoubtById(id) }
                deckItems.clear()
                deckItems.addAll(restoredDeck)
                masteredCount = savedInstanceState.getInt(STATE_MASTERED_COUNT, 0)
                totalUniqueCount = savedInstanceState.getInt(STATE_TOTAL_COUNT, initialItems.size)
                    .coerceAtLeast(restoredDeck.size)
                currentIndex = savedInstanceState.getInt(STATE_CURRENT_INDEX, 0)
                    .coerceIn(0, (deckItems.size - 1).coerceAtLeast(0))
                hasCelebratedComplete = savedInstanceState.getBoolean(STATE_CELEBRATED_COMPLETE, false)

                if (deckItems.isEmpty()) {
                    showCompletionSummary(allowConfetti = !hasCelebratedComplete)
                } else {
                    showDeckUi()
                    pagerAdapter.notifyDataSetChanged()
                    binding.rvRevisePager.scrollToPosition(currentIndex)
                    updateEdgeArrows()
                }
                return
            }
        }

        if (loaded.isEmpty()) {
            val msg = when {
                skippedCopiedCount > 0 -> {
                    val word = if (skippedCopiedCount == 1) "item" else "items"
                    "Skipped $skippedCopiedCount copied $word — open folder directly to play"
                }
                unsolvedOnly -> "All questions are already solved!"
                else -> "No items to revise yet"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (skippedCopiedCount > 0) {
            val word = if (skippedCopiedCount == 1) "item" else "items"
            Toast.makeText(this, "Skipped $skippedCopiedCount copied $word", Toast.LENGTH_SHORT).show()
        }

        initialItems.addAll(loaded)
        totalUniqueCount = initialItems.size
        startDeck()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_INITIAL_IDS, ArrayList(initialItems.map { it.id }))
        outState.putStringArrayList(STATE_REMAINING_IDS, ArrayList(deckItems.map { it.id }))
        outState.putInt(STATE_CURRENT_INDEX, currentIndex)
        outState.putInt(STATE_MASTERED_COUNT, masteredCount)
        outState.putInt(STATE_TOTAL_COUNT, totalUniqueCount)
        outState.putBoolean(STATE_CELEBRATED_COMPLETE, hasCelebratedComplete)
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
    }

    private fun activeZoomView(): ZoomableImageView? {
        val vh = binding.rvRevisePager.findViewHolderForAdapterPosition(currentIndex) as? RevisePageViewHolder
        return vh?.imageView
    }

    private fun setupPager() {
        pagerLayoutManager = object : LinearLayoutManager(this, HORIZONTAL, false) {
            override fun canScrollHorizontally(): Boolean {
                val zoomed = activeZoomView()?.isZoomedIn() == true
                return !zoomed && deckItems.size > 1 && super.canScrollHorizontally()
            }
        }
        snapHelper = PagerSnapHelper()
        pagerAdapter = RevisePagerAdapter()

        binding.rvRevisePager.layoutManager = pagerLayoutManager
        binding.rvRevisePager.setHasFixedSize(true)
        binding.rvRevisePager.itemAnimator = null
        binding.rvRevisePager.adapter = pagerAdapter
        snapHelper.attachToRecyclerView(binding.rvRevisePager)

        binding.rvRevisePager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val snapped = snapHelper.findSnapView(pagerLayoutManager) ?: return
                val pos = pagerLayoutManager.getPosition(snapped)
                if (pos != RecyclerView.NO_POSITION && pos in deckItems.indices && pos != currentIndex) {
                    currentIndex = pos
                    updateEdgeArrows()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val snapped = snapHelper.findSnapView(pagerLayoutManager) ?: return
                    val pos = pagerLayoutManager.getPosition(snapped)
                    if (pos != RecyclerView.NO_POSITION && pos in deckItems.indices) {
                        currentIndex = pos
                        updateEdgeArrows()
                    }
                }
            }
        })
    }

    private fun setupControls() {
        binding.btnReviseDone.setOnClickListener { finish() }
        MotionTokens.attachPressFeedback(binding.btnReviseStuck, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseGotIt, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseAgain, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseDone, 0.96f, haptic = true)

        binding.btnReviseAgain.setOnClickListener {
            val refreshed = initialItems.mapNotNull { repository.getDoubtById(it.id) }
            if (refreshed.isNotEmpty()) {
                initialItems.clear()
                initialItems.addAll(refreshed)
                totalUniqueCount = initialItems.size
            }
            startDeck()
        }

        binding.btnReviseStuck.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            handleStillStuck()
        }

        binding.btnReviseGotIt.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            handleGotIt()
        }

        binding.btnRevisePrev.setOnClickListener {
            if (currentIndex > 0) {
                activeZoomView()?.resetZoom()
                val target = currentIndex - 1
                currentIndex = target
                binding.rvRevisePager.smoothScrollToPosition(target)
                updateEdgeArrows()
            }
        }

        binding.btnReviseNext.setOnClickListener {
            if (currentIndex < deckItems.lastIndex) {
                activeZoomView()?.resetZoom()
                val target = currentIndex + 1
                currentIndex = target
                binding.rvRevisePager.smoothScrollToPosition(target)
                updateEdgeArrows()
            }
        }
    }

    private fun startDeck() {
        deckItems.clear()
        deckItems.addAll(initialItems)
        currentIndex = 0
        masteredCount = 0
        hasCelebratedComplete = false
        showDeckUi()
        pagerAdapter.notifyDataSetChanged()
        binding.rvRevisePager.scrollToPosition(0)
        updateEdgeArrows()
    }

    private fun showDeckUi() {
        binding.layoutReviseComplete.visibility = View.GONE
        binding.layoutReviseDeck.visibility = View.VISIBLE
        binding.layoutReviseActions.visibility = View.VISIBLE
    }

    private fun updateEdgeArrows() {
        val hasMultiple = deckItems.size > 1
        binding.btnRevisePrev.visibility = if (hasMultiple && currentIndex > 0) View.VISIBLE else View.GONE
        binding.btnReviseNext.visibility = if (hasMultiple && currentIndex < deckItems.lastIndex) View.VISIBLE else View.GONE
    }

    private fun refreshDeckMetadata() {
        if (deckItems.isEmpty()) return
        var changed = false
        for (i in deckItems.indices) {
            val fresh = repository.getDoubtById(deckItems[i].id) ?: continue
            if (fresh != deckItems[i]) {
                val pathChanged = fresh.imagePath != deckItems[i].imagePath
                deckItems[i] = fresh
                val initIdx = initialItems.indexOfFirst { it.id == fresh.id }
                if (initIdx >= 0) initialItems[initIdx] = fresh
                if (pathChanged) {
                    pagerAdapter.notifyItemChanged(i)
                } else {
                    changed = true
                }
            }
        }
        if (changed) {
            val current = deckItems.getOrNull(currentIndex)
            if (current != null && current.imagePath.isNullOrBlank()) {
                pagerAdapter.notifyItemChanged(currentIndex)
            }
        }
    }

    private fun handleGotIt() {
        val current = deckItems.getOrNull(currentIndex) ?: return
        if (!repository.setSolved(current.id, true)) {
            Toast.makeText(
                this,
                repository.lastWriteError ?: "Could not mark item solved",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        activeZoomView()?.resetZoom()
        deckItems.removeAt(currentIndex)
        masteredCount = (masteredCount + 1).coerceAtMost(totalUniqueCount)
        binding.confettiRevise.burstFromView(binding.btnReviseGotIt, count = 22)

        if (deckItems.isEmpty()) {
            showCompletionSummary()
        } else {
            val nextIdx = currentIndex.coerceIn(0, deckItems.lastIndex)
            pagerAdapter.notifyItemRemoved(currentIndex)
            currentIndex = nextIdx
            binding.rvRevisePager.scrollToPosition(currentIndex)
            updateEdgeArrows()
        }
    }

    private fun handleStillStuck() {
        if (deckItems.isEmpty()) return
        activeZoomView()?.resetZoom()
        if (deckItems.size == 1) {
            Toast.makeText(this, "Only 1 card left — review again", Toast.LENGTH_SHORT).show()
            return
        }
        val stuckItem = deckItems.removeAt(currentIndex)
        val nextIndex: Int
        if (currentIndex >= deckItems.size) {
            deckItems.add(stuckItem)
            nextIndex = 0
        } else {
            val insertAt = (currentIndex + 2).coerceAtMost(deckItems.size)
            deckItems.add(insertAt, stuckItem)
            nextIndex = currentIndex
        }
        currentIndex = nextIndex
        pagerAdapter.notifyDataSetChanged()
        binding.rvRevisePager.scrollToPosition(currentIndex)
        updateEdgeArrows()
        Toast.makeText(this, "Re-queued for another round", Toast.LENGTH_SHORT).show()
    }

    private fun showCompletionSummary(allowConfetti: Boolean = true) {
        binding.layoutReviseDeck.visibility = View.GONE
        binding.layoutReviseActions.visibility = View.GONE
        binding.btnRevisePrev.visibility = View.GONE
        binding.btnReviseNext.visibility = View.GONE
        binding.layoutReviseComplete.visibility = View.VISIBLE
        binding.tvReviseSummaryTitle.text = "$masteredCount/$totalUniqueCount Mastered"
        if (allowConfetti && !hasCelebratedComplete) {
            hasCelebratedComplete = true
            binding.confettiRevise.burstFromView(binding.tvReviseSummaryTitle, count = 26)
            MotionTokens.popView(binding.layoutReviseComplete, 0.9f)
        } else {
            hasCelebratedComplete = true
        }
    }

    private fun applyThemePalette() {
        val p = activePalette
        val accent = activeSubjectTint?.color ?: p.primary
        val onAccent = activeSubjectTint?.onSolid ?: p.onPrimary

        binding.layoutReviseRoot.setBackgroundColor(p.surface)
        binding.btnRevisePrev.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.btnReviseNext.imageTintList = ColorStateList.valueOf(p.textPrimary)

        binding.btnReviseStuck.backgroundTintList = ColorStateList.valueOf(p.orBg)
        binding.btnReviseStuck.setTextColor(p.orText)
        binding.btnReviseGotIt.backgroundTintList = ColorStateList.valueOf(p.success)
        val onSuccess = AppThemeManager.contrastInkFor(p.success)
        binding.btnReviseGotIt.setTextColor(onSuccess)
        binding.btnReviseGotIt.iconTint = ColorStateList.valueOf(onSuccess)

        binding.bgReviseCompleteBadge.background = AppThemeManager.pillDrawable(p.successContainer)
        binding.ivReviseCompleteIcon.imageTintList = ColorStateList.valueOf(p.success)
        binding.tvReviseSummaryTitle.setTextColor(p.textPrimary)
        binding.tvReviseSummarySubtitle.setTextColor(p.textSecondary)
        binding.btnReviseAgain.setTextColor(accent)
        binding.btnReviseAgain.strokeColor = ColorStateList.valueOf(p.stroke)
        binding.btnReviseDone.backgroundTintList = ColorStateList.valueOf(accent)
        binding.btnReviseDone.setTextColor(onAccent)
    }

    private fun cacheKeyForFile(file: File): String =
        "${file.absolutePath}:${file.lastModified()}:${file.length()}"

    private fun decodeSampled(file: File, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private inner class RevisePageViewHolder(
        val container: FrameLayout,
        val imageView: ZoomableImageView,
        val textScroll: ScrollView,
        val textView: TextView
    ) : RecyclerView.ViewHolder(container) {
        var boundKey: String? = null
    }

    private inner class RevisePagerAdapter : RecyclerView.Adapter<RevisePageViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RevisePageViewHolder {
            val density = parent.resources.displayMetrics.density
            val container = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val imageView = ZoomableImageView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                contentDescription = "Question screenshot — pinch to zoom"
            }
            val textView = TextView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
                gravity = Gravity.CENTER
                textSize = 16f
                setLineSpacing(4f * density, 1.15f)
                val pad = (24f * density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val textScroll = ScrollView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isFillViewport = true
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                visibility = View.GONE
                addView(textView)
            }
            container.addView(imageView)
            container.addView(textScroll)
            return RevisePageViewHolder(container, imageView, textScroll, textView)
        }

        override fun onBindViewHolder(holder: RevisePageViewHolder, position: Int) {
            val item = deckItems[position]
            val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
            val file = imgPath?.let { File(it) }
            if (file != null && file.exists() && file.isFile) {
                holder.textScroll.visibility = View.GONE
                holder.imageView.visibility = View.VISIBLE
                holder.imageView.isInteractionEnabled = true
                holder.imageView.resetZoom()

                val cacheKey = cacheKeyForFile(file)
                holder.boundKey = cacheKey
                val cached = bitmapCache.get(cacheKey)
                if (cached != null && !cached.isRecycled) {
                    holder.imageView.setImageBitmap(cached)
                    return
                }

                holder.imageView.setImageDrawable(null)
                if (imageExecutor.isShutdown) return
                try {
                    imageExecutor.execute {
                        val decoded = decodeSampled(file, MAX_IMAGE_DIM_PX)
                            ?: decodeSampled(file, FALLBACK_IMAGE_DIM_PX)
                            ?: return@execute
                        mainHandler.post {
                            if (isFinishing || isDestroyed) {
                                if (!decoded.isRecycled) decoded.recycle()
                                return@post
                            }
                            bitmapCache.put(cacheKey, decoded)
                            if (holder.boundKey == cacheKey) {
                                holder.imageView.setImageBitmap(decoded)
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                }
            } else {
                holder.boundKey = null
                holder.imageView.setImageDrawable(null)
                holder.imageView.visibility = View.GONE
                holder.textScroll.visibility = View.VISIBLE
                holder.textView.setTextColor(activePalette.textPrimary)
                val note = item.content.trim()
                val label = (item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title).trim()
                val fallbackBody = when {
                    note.isNotBlank() -> SolutionTextFormatter.format(note, darkSurface = activePalette.isDark)
                    label.isNotBlank() -> label
                    else -> "No image attached for this item."
                }
                holder.textView.text = fallbackBody
            }
        }

        override fun onViewRecycled(holder: RevisePageViewHolder) {
            holder.boundKey = null
            holder.imageView.resetZoom()
            holder.imageView.setImageDrawable(null)
        }

        override fun getItemCount(): Int = deckItems.size
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        imageExecutor.shutdownNow()
        binding.rvRevisePager.adapter = null
        bitmapCache.evictAll()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "extra_revise_title"
        const val EXTRA_SUBJECT_ID = "extra_revise_subject_id"
        const val EXTRA_CHAPTER_ID = "extra_revise_chapter_id"
        const val EXTRA_UNSOLVED_ONLY = "extra_revise_unsolved_only"
        const val EXTRA_REVISE_ALL_VAULTED = "extra_revise_all_vaulted"

        private const val MAX_IMAGE_DIM_PX = 2048
        private const val FALLBACK_IMAGE_DIM_PX = 1280
        private const val STATE_INITIAL_IDS = "state_revise_initial_ids"
        private const val STATE_REMAINING_IDS = "state_revise_remaining_ids"
        private const val STATE_CURRENT_INDEX = "state_revise_current_index"
        private const val STATE_MASTERED_COUNT = "state_revise_mastered_count"
        private const val STATE_TOTAL_COUNT = "state_revise_total_count"
        private const val STATE_CELEBRATED_COMPLETE = "state_revise_celebrated_complete"

        fun createIntent(
            context: Context,
            title: String,
            subjectId: String? = null,
            chapterId: String? = null,
            unsolvedOnly: Boolean = false,
            reviseAllVaulted: Boolean = false
        ): Intent = Intent(context, ReviseActivity::class.java).apply {
            putExtra(EXTRA_TITLE, title)
            if (!subjectId.isNullOrBlank()) putExtra(EXTRA_SUBJECT_ID, subjectId)
            if (!chapterId.isNullOrBlank()) putExtra(EXTRA_CHAPTER_ID, chapterId)
            putExtra(EXTRA_UNSOLVED_ONLY, unsolvedOnly)
            putExtra(EXTRA_REVISE_ALL_VAULTED, reviseAllVaulted)
        }
    }
}
