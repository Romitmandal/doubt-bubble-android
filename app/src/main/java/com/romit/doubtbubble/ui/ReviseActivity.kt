package com.romit.doubtbubble.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.romit.doubtbubble.R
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
    private var isInfoMode = false
    private var modeFlipGeneration = 0
    private var isPagerScrolling = false
    private var hadMultiTouch = false
    private var touchStartedOutsideButtons = false
    private lateinit var outsideTapDetector: GestureDetector
    private var activeNoteSheet: BottomSheetDialog? = null
    private var landDimRunnable: Runnable? = null
    private var isResolvingSnap = false
    private var landscapeScrimApplied = false
    private lateinit var quickTagHold: QuickTagHoldDetector
    private lateinit var quickTagLadder: QuickTagLadderOverlay

    private lateinit var pagerLayoutManager: LinearLayoutManager
    private lateinit var snapHelper: PagerSnapHelper
    private lateinit var pagerAdapter: RevisePagerAdapter

    private val repoListener: () -> Unit = {
        refreshDeckMetadata()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isLandscape()) {
            applyCutoutMode(landscape = true)
        }
        binding = ActivityReviseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        AppThemeManager.applyWindowChrome(this, activePalette)
        applyImmersiveModeIfLandscape()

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
        val (loaded, skippedCopiedCount) = filterDeckItems(rawLoaded, isParentQueue)

        val density = resources.displayMetrics.density
        binding.btnReviseStuck.cameraDistance = 12000f * density
        binding.btnReviseGotIt.cameraDistance = 12000f * density

        quickTagLadder = QuickTagLadderOverlay(
            context = this,
            rootContainer = binding.layoutReviseRoot,
            repository = repository,
            getCurrentItem = {
                val idx = resolveCurrentIndex()
                if (idx in deckItems.indices) deckItems[idx] else null
            },
            onItemUpdated = { updated ->
                val idx = deckItems.indexOfFirst { it.id == updated.id }
                if (idx >= 0) deckItems[idx] = updated
                val initIdx = initialItems.indexOfFirst { it.id == updated.id }
                if (initIdx >= 0) initialItems[initIdx] = updated
            },
            onDismissed = {
                scheduleLandscapeControlsDim()
            }
        )
        quickTagHold = QuickTagHoldDetector(
            rootView = binding.layoutReviseRoot,
            canTrigger = {
                !quickTagLadder.isShowing &&
                    binding.layoutReviseDeck.visibility == View.VISIBLE &&
                    deckItems.getOrNull(currentIndex) != null &&
                    !isPagerScrolling
            },
            onTrigger = {
                cancelLandscapeControlsDim()
                val now = android.os.SystemClock.uptimeMillis()
                val cancelEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                super.dispatchTouchEvent(cancelEv)
                cancelEv.recycle()
                quickTagLadder.show()
            }
        )

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (quickTagLadder.handleBackPress()) {
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        outsideTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (quickTagLadder.isShowing || quickTagHold.wasFiredThisGesture()) {
                        return false
                    }
                    if (isInfoMode && !hadMultiTouch && touchStartedOutsideButtons && !isPagerScrolling) {
                        setInfoMode(false, animate = true)
                        return true
                    }
                    return false
                }
            }
        )

        setupPager()
        setupControls()

        if (savedInstanceState != null) {
            val savedIds = savedInstanceState.getStringArrayList(STATE_REMAINING_IDS)
            if (savedIds != null) {
                val savedInitialIds = savedInstanceState.getStringArrayList(STATE_INITIAL_IDS)
                val restoredInitial = if (!savedInitialIds.isNullOrEmpty()) {
                    savedInitialIds.mapNotNull { id -> repository.getDoubtById(id)?.takeUnless { it.trashed } }
                } else {
                    loaded
                }
                initialItems.clear()
                initialItems.addAll(restoredInitial)
                if (initialItems.isEmpty()) {
                    finish()
                    return
                }
                val restoredDeck = savedIds.mapNotNull { id -> repository.getDoubtById(id)?.takeUnless { it.trashed } }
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
                    binding.rvRevisePager.post {
                        if (!isFinishing && !isDestroyed && deckItems.isNotEmpty()) {
                            currentIndex = currentIndex.coerceIn(0, deckItems.lastIndex)
                            binding.rvRevisePager.scrollToPosition(currentIndex)
                            updateEdgeArrows()
                        }
                    }
                    updateEdgeArrows()
                    scheduleLandscapeControlsDim()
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

    override fun onResume() {
        super.onResume()
        applyImmersiveModeIfLandscape()
        scheduleLandscapeControlsDim()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveModeIfLandscape()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::binding.isInitialized || !::activePalette.isInitialized) return
        applyImmersiveModeIfLandscape()
        scheduleLandscapeControlsDim()
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun applyCutoutMode(landscape: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            val desiredMode = if (landscape) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            if (lp.layoutInDisplayCutoutMode != desiredMode) {
                lp.layoutInDisplayCutoutMode = desiredMode
                window.attributes = lp
            }
        }
    }

    private fun applyImmersiveModeIfLandscape() {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        if (isLandscape()) {
            applyCutoutMode(landscape = true)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            binding.layoutReviseHeader.visibility = View.GONE
            binding.layoutReviseRoot.fitsSystemWindows = false
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())

            val density = resources.displayMetrics.density
            val baseArrowMarginPx = (6f * density).toInt()
            val baseBarPadHPx = (28f * density).toInt()
            val baseBarPadBottomPx = (8f * density).toInt()
            val baseBarPadTopPx = (14f * density).toInt()
            val baseCompletePadHPx = (48f * density).toInt()
            if (!landscapeScrimApplied) {
                val surf = activePalette.surface
                val scrim = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(
                        androidx.core.graphics.ColorUtils.setAlphaComponent(surf, 0xCC),
                        androidx.core.graphics.ColorUtils.setAlphaComponent(surf, 0x59),
                        Color.TRANSPARENT
                    )
                )
                binding.layoutReviseActions.background = scrim
                landscapeScrimApplied = true
            }

            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.layoutReviseRoot) { _, insets ->
                val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                val isRtl = binding.layoutReviseRoot.layoutDirection == View.LAYOUT_DIRECTION_RTL
                val cutoutStart = if (isRtl) cutout.right else cutout.left
                val cutoutEnd = if (isRtl) cutout.left else cutout.right
                (binding.btnRevisePrev.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    val nextStart = baseArrowMarginPx + cutoutStart
                    if (lp.marginStart != nextStart) {
                        lp.marginStart = nextStart
                        binding.btnRevisePrev.layoutParams = lp
                    }
                }
                (binding.btnReviseNext.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    val nextEnd = baseArrowMarginPx + cutoutEnd
                    if (lp.marginEnd != nextEnd) {
                        lp.marginEnd = nextEnd
                        binding.btnReviseNext.layoutParams = lp
                    }
                }
                val actL = baseBarPadHPx + cutout.left
                val actR = baseBarPadHPx + cutout.right
                val actB = baseBarPadBottomPx + cutout.bottom
                if (binding.layoutReviseActions.paddingLeft != actL ||
                    binding.layoutReviseActions.paddingTop != baseBarPadTopPx ||
                    binding.layoutReviseActions.paddingRight != actR ||
                    binding.layoutReviseActions.paddingBottom != actB
                ) {
                    binding.layoutReviseActions.setPadding(actL, baseBarPadTopPx, actR, actB)
                }
                val compL = baseCompletePadHPx + cutout.left
                val compR = baseCompletePadHPx + cutout.right
                if (binding.layoutReviseComplete.paddingLeft != compL ||
                    binding.layoutReviseComplete.paddingTop != cutout.top ||
                    binding.layoutReviseComplete.paddingRight != compR ||
                    binding.layoutReviseComplete.paddingBottom != cutout.bottom
                ) {
                    binding.layoutReviseComplete.setPadding(compL, cutout.top, compR, cutout.bottom)
                }
                insets
            }
            androidx.core.view.ViewCompat.requestApplyInsets(binding.layoutReviseRoot)
        } else {
            applyCutoutMode(landscape = false)
            if (::activePalette.isInitialized) {
                window.statusBarColor = activePalette.surface
                window.navigationBarColor = activePalette.surface
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = true
                window.isNavigationBarContrastEnforced = true
            }
            binding.layoutReviseRoot.fitsSystemWindows = true
            WindowCompat.setDecorFitsSystemWindows(window, true)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.layoutReviseRoot, null)
            if (landscapeScrimApplied) {
                val density = resources.displayMetrics.density
                val arrowMarginPx = (4f * density).toInt()
                val barPadHPx = resources.getDimensionPixelSize(R.dimen.space_4)
                val barPadTopPx = resources.getDimensionPixelSize(R.dimen.space_2)
                val barPadBottomPx = resources.getDimensionPixelSize(R.dimen.space_4)
                val completePadHPx = (24f * density).toInt()
                (binding.btnRevisePrev.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    if (lp.marginStart != arrowMarginPx) {
                        lp.marginStart = arrowMarginPx
                        binding.btnRevisePrev.layoutParams = lp
                    }
                }
                (binding.btnReviseNext.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    if (lp.marginEnd != arrowMarginPx) {
                        lp.marginEnd = arrowMarginPx
                        binding.btnReviseNext.layoutParams = lp
                    }
                }
                binding.layoutReviseActions.background = null
                binding.layoutReviseActions.setPadding(barPadHPx, barPadTopPx, barPadHPx, barPadBottomPx)
                binding.layoutReviseComplete.setPadding(completePadHPx, 0, completePadHPx, 0)
                landscapeScrimApplied = false
            }
            androidx.core.view.ViewCompat.requestApplyInsets(binding.layoutReviseRoot)
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun cancelLandscapeControlsDim() {
        landDimRunnable?.let { mainHandler.removeCallbacks(it) }
        landDimRunnable = null
    }

    private fun wakeLandscapeControls() {
        if (!isLandscape()) return
        val bar = binding.layoutReviseActions
        bar.animate().cancel()
        if (bar.alpha < 0.99f) {
            bar.animate().alpha(1f).setDuration(150L).start()
        }
        for (arrow in listOf(binding.btnRevisePrev, binding.btnReviseNext)) {
            if (arrow.visibility == View.VISIBLE) {
                arrow.animate().cancel()
                if (arrow.alpha < 0.88f) {
                    arrow.animate().alpha(0.90f).setDuration(150L).start()
                }
            }
        }
        scheduleLandscapeControlsDim()
    }

    private fun scheduleLandscapeControlsDim() {
        cancelLandscapeControlsDim()
        if (!isLandscape() || isInfoMode || binding.layoutReviseActions.visibility != View.VISIBLE) {
            binding.layoutReviseActions.alpha = 1f
            return
        }
        val task = Runnable {
            landDimRunnable = null
            if (!isFinishing && !isDestroyed && isLandscape() && !isInfoMode) {
                binding.layoutReviseActions.animate()
                    .alpha(LAND_CONTROLS_IDLE_ALPHA)
                    .setDuration(260L)
                    .start()
                for (arrow in listOf(binding.btnRevisePrev, binding.btnReviseNext)) {
                    if (arrow.visibility == View.VISIBLE) {
                        arrow.animate()
                            .alpha(0.32f)
                            .setDuration(260L)
                            .start()
                    }
                }
            }
        }
        landDimRunnable = task
        mainHandler.postDelayed(task, LAND_CONTROLS_IDLE_MS)
    }

    private fun findSnappedPosition(): Int {
        if (deckItems.isEmpty() || !::snapHelper.isInitialized || !::pagerLayoutManager.isInitialized) {
            return RecyclerView.NO_POSITION
        }
        if (isResolvingSnap) {
            return if (currentIndex in deckItems.indices) currentIndex else RecyclerView.NO_POSITION
        }
        isResolvingSnap = true
        return try {
            val snapped = snapHelper.findSnapView(pagerLayoutManager) ?: return RecyclerView.NO_POSITION
            pagerLayoutManager.getPosition(snapped)
        } catch (_: IllegalStateException) {
            RecyclerView.NO_POSITION
        } finally {
            isResolvingSnap = false
        }
    }

    private fun resolveCurrentIndex(): Int {
        if (deckItems.isEmpty()) return -1
        val snappedPos = findSnappedPosition()
        val resolved = resolveDeckIndex(snappedPos, currentIndex, deckItems.size)
        if (resolved >= 0) {
            currentIndex = resolved
        }
        return resolved
    }

    private fun zoomViewAt(position: Int): ZoomableImageView? {
        if (position !in deckItems.indices) return null
        val vh = binding.rvRevisePager.findViewHolderForAdapterPosition(position) as? RevisePageViewHolder
        return vh?.imageView
    }

    private fun activeZoomView(): ZoomableImageView? {
        val idx = resolveCurrentIndex()
        if (idx < 0) return null
        return zoomViewAt(idx)
    }

    private fun setupPager() {
        pagerLayoutManager = object : LinearLayoutManager(this, HORIZONTAL, false) {
            override fun canScrollHorizontally(): Boolean {
                // Allow PagerSnapHelper.findSnapView() to inspect the horizontal axis without
                // recursing back into activeZoomView() -> resolveCurrentIndex() -> findSnapView().
                if (isResolvingSnap) return super.canScrollHorizontally()
                val transformed = zoomViewAt(currentIndex)?.isTransformed() == true
                val menuShowing = ::quickTagLadder.isInitialized && quickTagLadder.isShowing
                return !transformed && !menuShowing && deckItems.size > 1 && super.canScrollHorizontally()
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
                val pos = findSnappedPosition()
                if (pos != RecyclerView.NO_POSITION && pos in deckItems.indices && pos != currentIndex) {
                    val prevIdx = currentIndex
                    currentIndex = pos
                    quickTagHold.cancel()
                    if (quickTagLadder.isShowing) quickTagLadder.dismiss(animate = true)
                    zoomViewAt(prevIdx)?.resetZoom()
                    if (isInfoMode) setInfoMode(false, animate = true)
                    updateEdgeArrows()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                isPagerScrolling = newState != RecyclerView.SCROLL_STATE_IDLE
                if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                    quickTagHold.cancel()
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val pos = findSnappedPosition()
                    if (pos != RecyclerView.NO_POSITION && pos in deckItems.indices) {
                        val changed = pos != currentIndex
                        val prevIdx = currentIndex
                        currentIndex = pos
                        if (changed) {
                            quickTagHold.cancel()
                            if (quickTagLadder.isShowing) quickTagLadder.dismiss(animate = true)
                            zoomViewAt(prevIdx)?.resetZoom()
                            if (isInfoMode) setInfoMode(false, animate = true)
                        }
                        updateEdgeArrows()
                    }
                }
            }
        })
    }

    private fun setupControls() {
        binding.btnReviseDone.setOnClickListener { finish() }
        binding.btnReviseBack.setOnClickListener { finish() }
        MotionTokens.attachPressFeedback(binding.btnReviseBack, 0.92f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseStuck, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseGotIt, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseModeToggle, 0.9f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseAgain, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseDone, 0.96f, haptic = true)

        binding.pillReviseDoubt.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            updateReviseFlipPills(showSolution = false)
            showNoteSheet(isSolution = false)
        }
        binding.pillReviseSolution.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            updateReviseFlipPills(showSolution = true)
            showNoteSheet(isSolution = true)
        }

        binding.btnReviseAgain.setOnClickListener {
            val refreshed = initialItems.mapNotNull { repository.getDoubtById(it.id)?.takeUnless { item -> item.trashed } }
            if (refreshed.isEmpty()) {
                Toast.makeText(this, "No items left to revise", Toast.LENGTH_SHORT).show()
                finish()
                return@setOnClickListener
            }
            initialItems.clear()
            initialItems.addAll(refreshed)
            totalUniqueCount = initialItems.size
            startDeck()
        }

        binding.btnReviseModeToggle.setOnClickListener {
            setInfoMode(!isInfoMode, animate = true)
        }

        binding.btnReviseStuck.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            if (isInfoMode) {
                showNoteSheet(isSolution = false)
            } else {
                handleStillStuck()
            }
        }

        binding.btnReviseGotIt.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            if (isInfoMode) {
                showNoteSheet(isSolution = true)
            } else {
                handleGotIt()
            }
        }

        binding.btnRevisePrev.setOnClickListener {
            if (currentIndex > 0) {
                quickTagHold.cancel()
                if (quickTagLadder.isShowing) quickTagLadder.dismiss(animate = true)
                activeZoomView()?.resetZoom()
                if (isInfoMode) setInfoMode(false, animate = true)
                val target = currentIndex - 1
                currentIndex = target
                binding.rvRevisePager.smoothScrollToPosition(target)
                updateEdgeArrows()
            }
        }

        binding.btnReviseNext.setOnClickListener {
            if (currentIndex < deckItems.lastIndex) {
                quickTagHold.cancel()
                if (quickTagLadder.isShowing) quickTagLadder.dismiss(animate = true)
                activeZoomView()?.resetZoom()
                if (isInfoMode) setInfoMode(false, animate = true)
                val target = currentIndex + 1
                currentIndex = target
                binding.rvRevisePager.smoothScrollToPosition(target)
                updateEdgeArrows()
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val onNavOrHeader = ev.actionMasked == MotionEvent.ACTION_DOWN && (
            isPointInView(ev.rawX, ev.rawY, binding.btnRevisePrev) ||
                isPointInView(ev.rawX, ev.rawY, binding.btnReviseNext) ||
                isPointInView(ev.rawX, ev.rawY, binding.layoutReviseHeader)
            )
        if (onNavOrHeader) {
            quickTagHold.cancel()
        } else if (!quickTagLadder.isShowing) {
            quickTagHold.onTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            wakeLandscapeControls()
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hadMultiTouch = false
                touchStartedOutsideButtons =
                    !isPointInView(ev.rawX, ev.rawY, binding.btnReviseStuck) &&
                    !isPointInView(ev.rawX, ev.rawY, binding.btnReviseGotIt) &&
                    !isPointInView(ev.rawX, ev.rawY, binding.btnReviseModeToggle)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hadMultiTouch = true
                quickTagHold.cancel()
                val cancelEv = MotionEvent.obtain(ev)
                cancelEv.action = MotionEvent.ACTION_CANCEL
                outsideTapDetector.onTouchEvent(cancelEv)
                cancelEv.recycle()
            }
        }
        val holdJustFired = quickTagHold.wasFiredThisGesture()
        if (!quickTagLadder.isShowing && !holdJustFired && isInfoMode && !hadMultiTouch && touchStartedOutsideButtons) {
            outsideTapDetector.onTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            quickTagHold.consumeFiredThisGesture()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isPointInView(rawX: Float, rawY: Float, view: View): Boolean {
        if (!view.isShown) return false
        val rect = Rect()
        view.getGlobalVisibleRect(rect)
        return rect.contains(rawX.toInt(), rawY.toInt())
    }

    private fun setInfoMode(info: Boolean, animate: Boolean) {
        if (isInfoMode == info && animate) return
        isInfoMode = info
        modeFlipGeneration++
        val myGen = modeFlipGeneration
        if (info) {
            cancelLandscapeControlsDim()
            binding.layoutReviseActions.animate().cancel()
            binding.layoutReviseActions.alpha = 1f
        } else {
            scheduleLandscapeControlsDim()
        }

        val left = binding.btnReviseStuck
        val right = binding.btnReviseGotIt
        val toggle = binding.btnReviseModeToggle

        left.animate().cancel()
        right.animate().cancel()
        toggle.animate().cancel()

        if (!animate || MotionTokens.isReducedMotion(this)) {
            left.rotationX = 0f
            left.scaleY = 1f
            left.alpha = 1f
            right.rotationX = 0f
            right.scaleY = 1f
            right.alpha = 1f
            toggle.rotation = 0f
            applyActionButtonsVisual(info)
            return
        }

        val halfDuration = MODE_FLIP_HALF_MS
        val flipButton: (View, () -> Unit) -> Unit = { view, swap ->
            view.animate()
                .rotationX(90f)
                .alpha(0f)
                .scaleY(0.92f)
                .setDuration(halfDuration)
                .withEndAction {
                    if (modeFlipGeneration != myGen || isFinishing || isDestroyed) return@withEndAction
                    swap()
                    view.rotationX = -90f
                    view.animate()
                        .rotationX(0f)
                        .alpha(1f)
                        .scaleY(1f)
                        .setDuration(halfDuration)
                        .start()
                }
                .start()
        }

        flipButton(left) { applyLeftButtonVisual(info) }
        flipButton(right) { applyRightButtonVisual(info) }

        toggle.animate()
            .rotation(if (info) 90f else -90f)
            .scaleX(0.84f)
            .scaleY(0.84f)
            .setDuration(halfDuration)
            .withEndAction {
                if (modeFlipGeneration != myGen || isFinishing || isDestroyed) return@withEndAction
                applyToggleButtonVisual(info)
                toggle.rotation = 0f
                toggle.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(halfDuration)
                    .start()
            }
            .start()
    }

    private fun applyActionButtonsVisual(info: Boolean) {
        applyLeftButtonVisual(info)
        applyRightButtonVisual(info)
        applyToggleButtonVisual(info)
    }

    private fun applyLeftButtonVisual(info: Boolean) {
        val p = activePalette
        val left = binding.btnReviseStuck
        if (info) {
            left.text = "Doubt"
            left.setIconResource(R.drawable.ic_note_text)
            left.backgroundTintList = ColorStateList.valueOf(if (p.isMono) p.surfaceHigh else p.doubtBg)
            left.setTextColor(if (p.isMono) p.textPrimary else p.doubtText)
            left.iconTint = ColorStateList.valueOf(if (p.isMono) p.textPrimary else p.doubtText)
        } else {
            left.text = "Still Stuck"
            left.icon = null
            left.backgroundTintList = ColorStateList.valueOf(if (p.isMono) p.surfaceHigh else p.orBg)
            left.setTextColor(if (p.isMono) p.textPrimary else p.orText)
        }
    }

    private fun applyRightButtonVisual(info: Boolean) {
        val p = activePalette
        val right = binding.btnReviseGotIt
        if (info) {
            right.text = "Solution"
            right.setIconResource(R.drawable.ic_bulb)
            right.backgroundTintList = ColorStateList.valueOf(if (p.isMono) p.primary else p.noteBg)
            right.setTextColor(if (p.isMono) p.onPrimary else p.noteText)
            right.iconTint = ColorStateList.valueOf(if (p.isMono) p.goldAccent else p.noteText)
        } else {
            val bg = if (p.isMono) p.primary else p.success
            val fg = if (p.isMono) p.onPrimary else AppThemeManager.contrastInkFor(p.success)
            val iconFg = if (p.isMono) p.goldAccent else fg
            right.text = "Got It!"
            right.setIconResource(R.drawable.ic_check)
            right.backgroundTintList = ColorStateList.valueOf(bg)
            right.setTextColor(fg)
            right.iconTint = ColorStateList.valueOf(iconFg)
        }
    }

    private fun applyToggleButtonVisual(info: Boolean) {
        val p = activePalette
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)
        val toggle = binding.btnReviseModeToggle
        if (info) {
            toggle.setImageResource(R.drawable.ic_close)
            toggle.background = AppThemeManager.pillDrawable(p.primaryContainer)
            toggle.imageTintList = ColorStateList.valueOf(p.onPrimaryContainer)
            toggle.contentDescription = "Return to Still Stuck and Got It"
        } else {
            toggle.setImageResource(R.drawable.ic_info)
            toggle.background = AppThemeManager.pillDrawable(
                fillColor = p.card,
                strokeColor = p.divider,
                strokeWidthPx = if (p.isMono) hairlinePx else 0
            )
            toggle.imageTintList = ColorStateList.valueOf(p.textPrimary)
            toggle.contentDescription = "Toggle Doubt and Solution buttons"
        }
    }

    private fun updateReviseFlipPills(showSolution: Boolean) {
        val p = activePalette
        val density = resources.displayMetrics.density
        AppThemeManager.applySegmentSelection(
            p,
            density,
            binding.pillReviseDoubt to !showSolution,
            binding.pillReviseSolution to showSolution
        )
    }

    private fun showNoteSheet(isSolution: Boolean) {
        if (isFinishing || isDestroyed) return
        val idx = resolveCurrentIndex()
        val current = deckItems.getOrNull(idx) ?: return
        val fresh = repository.findDoubtByIdOrShortCode(current.id) ?: current
        val rawText = if (isSolution) fresh.solutionText.trim() else fresh.content.trim()
        val p = activePalette
        val density = resources.displayMetrics.density
        val accent = if (isSolution) p.noteText else p.doubtText

        activeNoteSheet?.dismiss()
        val dialog = BottomSheetDialog(this)
        activeNoteSheet = dialog

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20f * density).toInt()
            val padTop = (16f * density).toInt()
            val padBottom = (24f * density).toInt()
            setPadding(padH, padTop, padH, padBottom)
        }

        val handle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (36f * density).toInt(),
                (4f * density).toInt()
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (14f * density).toInt()
            }
            background = AppThemeManager.pillDrawable(p.divider)
        }
        root.addView(handle)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        header.addView(
            ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (20f * density).toInt(),
                    (20f * density).toInt()
                )
                setImageResource(if (isSolution) R.drawable.ic_bulb else R.drawable.ic_note_text)
                imageTintList = ColorStateList.valueOf(accent)
            }
        )
        header.addView(
            TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginStart = (10f * density).toInt() }
                text = if (isSolution) "SOLUTION / TRICK" else "DOUBT NOTE"
                textSize = 13f
                letterSpacing = 0.06f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(accent)
            }
        )
        header.addView(
            ImageButton(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (48f * density).toInt(),
                    (48f * density).toInt()
                )
                val outValue = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
                setBackgroundResource(outValue.resourceId)
                setPadding(
                    (12f * density).toInt(),
                    (12f * density).toInt(),
                    (12f * density).toInt(),
                    (12f * density).toInt()
                )
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(p.textSecondary)
                contentDescription = "Close"
                setOnClickListener { dialog.dismiss() }
            }
        )
        root.addView(header)

        root.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (1f * density).toInt().coerceAtLeast(1)
                ).apply {
                    topMargin = (8f * density).toInt()
                    bottomMargin = (14f * density).toInt()
                }
                setBackgroundColor(p.divider)
            }
        )

        val bodyText = TextView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            textSize = 15f
            setLineSpacing(4f * density, 1.18f)
            setTextIsSelectable(rawText.isNotBlank())
            if (rawText.isNotBlank()) {
                text = SolutionTextFormatter.format(rawText, darkSurface = p.isDark)
                setTextColor(p.textPrimary)
            } else {
                text = if (isSolution) {
                    "No solution or trick added for this question yet."
                } else {
                    "No doubt note added for this question yet."
                }
                setTextColor(p.textTertiary)
            }
        }
        val maxBodyH = (resources.displayMetrics.heightPixels * 0.48f).toInt()
        val scrollView = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxBodyH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(bodyText)
        }
        root.addView(scrollView)

        dialog.setContentView(root)
        dialog.setOnShowListener {
            AppThemeManager.styleBottomSheet(dialog, p)
        }
        dialog.setOnDismissListener {
            if (activeNoteSheet === dialog) activeNoteSheet = null
        }
        dialog.show()
    }

    private fun startDeck() {
        deckItems.clear()
        deckItems.addAll(initialItems)
        currentIndex = 0
        masteredCount = 0
        hasCelebratedComplete = false
        setInfoMode(false, animate = false)
        showDeckUi()
        pagerAdapter.notifyDataSetChanged()
        binding.rvRevisePager.scrollToPosition(0)
        updateEdgeArrows()
        scheduleLandscapeControlsDim()
    }

    private fun showDeckUi() {
        binding.layoutReviseComplete.visibility = View.GONE
        binding.layoutReviseDeck.visibility = View.VISIBLE
        binding.layoutReviseActions.visibility = View.VISIBLE
        binding.layoutReviseHeader.visibility = if (isLandscape()) View.GONE else View.VISIBLE
    }

    private fun updateEdgeArrows() {
        val hasMultiple = deckItems.size > 1
        binding.btnRevisePrev.visibility = if (hasMultiple && currentIndex > 0) View.VISIBLE else View.GONE
        binding.btnReviseNext.visibility = if (hasMultiple && currentIndex < deckItems.lastIndex) View.VISIBLE else View.GONE
        updateReviseHeaderCounter()
    }

    private fun updateReviseHeaderCounter() {
        val total = deckItems.size.coerceAtLeast(1)
        val idx = (currentIndex + 1).coerceIn(1, total)
        binding.tvReviseIndexCurrent.text = String.format(java.util.Locale.US, "%02d", idx)
        binding.tvReviseIndexTotal.text = String.format(java.util.Locale.US, "/ %02d", total)
        val item = deckItems.getOrNull(currentIndex)
        val deckTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Revise"
        binding.tvReviseMetaTitle.text = item?.questionLabel?.takeIf { it.isNotBlank() } ?: deckTitle
        val metaParts = buildList {
            if (item != null && item.tags.isNotEmpty()) {
                add(item.tags.take(2).joinToString(" • ") { "#$it" })
            } else {
                add(deckTitle)
            }
            if (item != null && item.solutionText.isNotBlank()) {
                add("Solution ready")
            }
        }
        binding.tvReviseMetaTags.text = metaParts.joinToString("  •  ")
        binding.vReviseGoldDot.visibility = if (item?.isEffectivelySolved == true || item?.solutionText?.isNotBlank() == true) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun refreshDeckMetadata() {
        if (deckItems.isEmpty()) return
        val removedIds = mutableSetOf<String>()
        var changed = false
        var listMutated = false
        for (i in deckItems.lastIndex downTo 0) {
            val id = deckItems[i].id
            val fresh = repository.getDoubtById(id)
            if (fresh == null || fresh.trashed) {
                removedIds.add(id)
                deckItems.removeAt(i)
                listMutated = true
                continue
            }
            if (fresh != deckItems[i]) {
                val pathChanged = fresh.imagePath != deckItems[i].imagePath
                deckItems[i] = fresh
                val initIdx = initialItems.indexOfFirst { it.id == fresh.id }
                if (initIdx >= 0) initialItems[initIdx] = fresh
                if (pathChanged) {
                    if (!listMutated) pagerAdapter.notifyItemChanged(i)
                } else {
                    changed = true
                }
            }
        }
        if (removedIds.isNotEmpty()) {
            initialItems.removeAll { it.id in removedIds }
            totalUniqueCount = maxOf(initialItems.size, masteredCount)
            if (deckItems.isEmpty()) {
                if (masteredCount > 0) {
                    showCompletionSummary(allowConfetti = false)
                } else {
                    Toast.makeText(this, "Items were removed from your deck", Toast.LENGTH_SHORT).show()
                    finish()
                }
                return
            }
            currentIndex = currentIndex.coerceIn(0, deckItems.lastIndex)
            pagerAdapter.notifyDataSetChanged()
            binding.rvRevisePager.scrollToPosition(currentIndex)
            updateEdgeArrows()
            return
        }
        if (changed) {
            val current = deckItems.getOrNull(currentIndex)
            if (current != null && current.imagePath.isNullOrBlank()) {
                pagerAdapter.notifyItemChanged(currentIndex)
            }
            updateReviseHeaderCounter()
        }
    }

    private fun handleGotIt() {
        val targetIdx = resolveCurrentIndex()
        val current = deckItems.getOrNull(targetIdx) ?: return
        val fresh = repository.findDoubtByIdOrShortCode(current.id)
        if (fresh == null || fresh.trashed) {
            refreshDeckMetadata()
            return
        }
        if (!repository.setSolved(fresh.id, true)) {
            Toast.makeText(
                this,
                repository.lastWriteError ?: "Could not mark item solved",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        (binding.rvRevisePager.findViewHolderForAdapterPosition(targetIdx) as? RevisePageViewHolder)
            ?.imageView?.resetZoom()
        if (isInfoMode) setInfoMode(false, animate = false)
        deckItems.removeAt(targetIdx)
        masteredCount = (masteredCount + 1).coerceAtMost(totalUniqueCount)
        binding.confettiRevise.burstFromView(binding.btnReviseGotIt, count = 22)

        if (deckItems.isEmpty()) {
            showCompletionSummary()
        } else {
            val nextIdx = targetIdx.coerceIn(0, deckItems.lastIndex)
            currentIndex = nextIdx
            pagerAdapter.notifyItemRemoved(targetIdx)
            binding.rvRevisePager.scrollToPosition(nextIdx)
            binding.rvRevisePager.post {
                if (!isFinishing && !isDestroyed && deckItems.isNotEmpty()) {
                    val safeIdx = currentIndex.coerceIn(0, deckItems.lastIndex)
                    currentIndex = safeIdx
                    binding.rvRevisePager.scrollToPosition(safeIdx)
                    updateEdgeArrows()
                }
            }
            updateEdgeArrows()
        }
    }

    private fun handleStillStuck() {
        if (deckItems.isEmpty()) return
        val targetIdx = resolveCurrentIndex()
        if (targetIdx !in deckItems.indices) return
        (binding.rvRevisePager.findViewHolderForAdapterPosition(targetIdx) as? RevisePageViewHolder)
            ?.imageView?.resetZoom()
        if (isInfoMode) setInfoMode(false, animate = false)
        if (deckItems.size == 1) {
            Toast.makeText(this, "Only 1 card left — review again", Toast.LENGTH_SHORT).show()
            return
        }
        val stuckItem = deckItems.removeAt(targetIdx)
        val insertAt: Int
        val nextIndex: Int
        if (targetIdx >= deckItems.size) {
            insertAt = deckItems.size
            deckItems.add(stuckItem)
            nextIndex = 0
        } else {
            insertAt = (targetIdx + 2).coerceAtMost(deckItems.size)
            deckItems.add(insertAt, stuckItem)
            nextIndex = targetIdx
        }
        currentIndex = nextIndex
        if (insertAt != targetIdx) {
            pagerAdapter.notifyItemMoved(targetIdx, insertAt)
        }
        binding.rvRevisePager.scrollToPosition(currentIndex)
        binding.rvRevisePager.post {
            if (!isFinishing && !isDestroyed && deckItems.isNotEmpty()) {
                val safeIdx = currentIndex.coerceIn(0, deckItems.lastIndex)
                currentIndex = safeIdx
                binding.rvRevisePager.scrollToPosition(safeIdx)
                updateEdgeArrows()
            }
        }
        updateEdgeArrows()
        Toast.makeText(this, "Re-queued for another round", Toast.LENGTH_SHORT).show()
    }

    private fun showCompletionSummary(allowConfetti: Boolean = true) {
        cancelLandscapeControlsDim()
        binding.layoutReviseActions.animate().cancel()
        if (::quickTagHold.isInitialized) quickTagHold.cancel()
        if (::quickTagLadder.isInitialized) quickTagLadder.dismiss(animate = false)
        if (isInfoMode) setInfoMode(false, animate = false)
        activeNoteSheet?.dismiss()
        binding.layoutReviseHeader.visibility = View.GONE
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
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)
        val accent = if (p.isMono) p.primary else activeSubjectTint?.color ?: p.primary
        val onAccent = if (p.isMono) p.onPrimary else activeSubjectTint?.onSolid ?: p.onPrimary

        binding.layoutReviseRoot.setBackgroundColor(p.surface)
        binding.btnReviseBack.background = AppThemeManager.pillDrawable(
            fillColor = p.card,
            strokeColor = p.divider,
            strokeWidthPx = if (p.isMono) hairlinePx else 0
        )
        binding.btnReviseBack.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.tvReviseIndexCurrent.setTextColor(p.textPrimary)
        binding.tvReviseIndexTotal.setTextColor(p.textTertiary)
        binding.tvReviseMetaTitle.setTextColor(p.textPrimary)
        binding.tvReviseMetaTags.setTextColor(p.textTertiary)
        binding.vReviseGoldDot.backgroundTintList = ColorStateList.valueOf(p.goldAccent)
        binding.layoutReviseFlipToggle.background = AppThemeManager.pillDrawable(p.surfaceHigh)
        updateReviseFlipPills(showSolution = false)

        binding.btnRevisePrev.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.btnReviseNext.imageTintList = ColorStateList.valueOf(p.textPrimary)

        applyActionButtonsVisual(isInfoMode)

        binding.bgReviseCompleteBadge.background = AppThemeManager.pillDrawable(
            if (p.isMono) p.goldContainer else p.successContainer
        )
        binding.ivReviseCompleteIcon.imageTintList = ColorStateList.valueOf(
            if (p.isMono) p.goldText else p.success
        )
        binding.tvReviseSummaryTitle.setTextColor(p.textPrimary)
        binding.tvReviseSummarySubtitle.setTextColor(p.textSecondary)
        binding.btnReviseAgain.setTextColor(accent)
        binding.btnReviseAgain.strokeColor = ColorStateList.valueOf(p.stroke)
        binding.btnReviseDone.backgroundTintList = ColorStateList.valueOf(accent)
        binding.btnReviseDone.setTextColor(onAccent)
    }

    private fun cacheKeyForFile(file: File): String =
        "${file.absolutePath}:${file.lastModified()}:${file.length()}"

    private fun decodeSampled(file: File, maxDim: Int): Bitmap? =
        ImageDecodeHelper.decodeSampledBitmap(
            file = file,
            maxWidthPx = maxDim,
            maxHeightPx = maxDim,
            preferredConfig = Bitmap.Config.RGB_565
        )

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
            val isLand = parent.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val imageView = ZoomableImageView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                contentDescription = "Question screenshot — pinch to zoom or rotate"
                if (isLand) {
                    setPadding(0, 0, 0, (56f * density).toInt())
                }
                onMultiTouchListener = {
                    quickTagHold.cancel()
                }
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
                val padH = (52f * density).toInt()
                val padTop = (24f * density).toInt()
                val padBottom = ((if (isLand) 68f else 24f) * density).toInt()
                setPadding(padH, padTop, padH, padBottom)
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
            val item = deckItems.getOrNull(position) ?: return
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
        if (::quickTagHold.isInitialized) quickTagHold.cancel()
        if (::quickTagLadder.isInitialized) quickTagLadder.dismiss(animate = false)
        cancelLandscapeControlsDim()
        if (::binding.isInitialized) {
            binding.layoutReviseActions.animate().cancel()
            binding.btnReviseStuck.animate().cancel()
            binding.btnReviseGotIt.animate().cancel()
            binding.btnReviseModeToggle.animate().cancel()
            binding.rvRevisePager.adapter = null
        }
        activeNoteSheet?.dismiss()
        activeNoteSheet = null
        mainHandler.removeCallbacksAndMessages(null)
        imageExecutor.shutdownNow()
        if (::bitmapCache.isInitialized) bitmapCache.evictAll()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "extra_revise_title"
        const val EXTRA_SUBJECT_ID = "extra_revise_subject_id"
        const val EXTRA_CHAPTER_ID = "extra_revise_chapter_id"
        const val EXTRA_UNSOLVED_ONLY = "extra_revise_unsolved_only"
        const val EXTRA_REVISE_ALL_VAULTED = "extra_revise_all_vaulted"

        private const val MODE_FLIP_HALF_MS = 110L
        private const val LAND_CONTROLS_IDLE_MS = 2500L
        private const val LAND_CONTROLS_IDLE_ALPHA = 0.28f
        private const val MAX_IMAGE_DIM_PX = 2048
        private const val FALLBACK_IMAGE_DIM_PX = 1280
        private const val STATE_INITIAL_IDS = "state_revise_initial_ids"
        private const val STATE_REMAINING_IDS = "state_revise_remaining_ids"
        private const val STATE_CURRENT_INDEX = "state_revise_current_index"
        private const val STATE_MASTERED_COUNT = "state_revise_mastered_count"
        private const val STATE_TOTAL_COUNT = "state_revise_total_count"
        private const val STATE_CELEBRATED_COMPLETE = "state_revise_celebrated_complete"

        /**
         * Pure helper resolving the active Revise deck index without querying RecyclerView directly.
         * Prefers a valid snapped position, falls back to a clamped cached index, or -1 if empty.
         */
        internal fun resolveDeckIndex(snappedPos: Int, cachedIndex: Int, deckSize: Int): Int {
            if (deckSize <= 0) return -1
            return when {
                snappedPos in 0 until deckSize -> snappedPos
                cachedIndex in 0 until deckSize -> cachedIndex
                else -> 0
            }
        }

        /**
         * Pure helper filtering copied items out of parent-level Revise queues while keeping
         * leaf folder queues intact. Returns `(filteredItems, skippedCopiedCount)`.
         */
        internal fun filterDeckItems(
            rawLoaded: List<DoubtItem>,
            isParentQueue: Boolean
        ): Pair<List<DoubtItem>, Int> {
            return if (isParentQueue) {
                val filtered = rawLoaded.filterNot { it.isCopy }
                filtered to (rawLoaded.size - filtered.size)
            } else {
                rawLoaded to 0
            }
        }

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
