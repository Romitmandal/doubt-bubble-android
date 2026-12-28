package com.romit.doubtbubble.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.databinding.DialogImageViewerBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.service.OcrHelper
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max

object ImageViewerDialog {

    data class ViewerSnapshot(
        val itemIds: List<String>,
        val currentItemId: String,
        val rotationDeg: Int,
        val controlsVisible: Boolean
    )

    private enum class NotePanelMode {
        DOUBT,
        SOLUTION
    }

    fun show(
        context: Context,
        item: DoubtItem,
        sourceRect: Rect? = null,
        skipEntranceAnimation: Boolean = false,
        initialRotationDeg: Int = 0,
        initialControlsVisible: Boolean = true,
        onSnapshotProviderReady: ((() -> ViewerSnapshot)?) -> Unit = {},
        onUserDismiss: (() -> Unit)? = null,
        onEditClick: ((DoubtItem) -> Unit)? = null,
        onImageRotated: ((String) -> Unit)? = null,
        onShareClick: (DoubtItem) -> Unit
    ) {
        show(
            context = context,
            items = listOf(item),
            startIndex = 0,
            sourceRect = sourceRect,
            skipEntranceAnimation = skipEntranceAnimation,
            initialRotationDeg = initialRotationDeg,
            initialControlsVisible = initialControlsVisible,
            onSnapshotProviderReady = onSnapshotProviderReady,
            onUserDismiss = onUserDismiss,
            onEditClick = onEditClick,
            onImageRotated = onImageRotated,
            onShareClick = onShareClick
        )
    }

    fun show(
        context: Context,
        items: List<DoubtItem>,
        startIndex: Int,
        sourceRect: Rect? = null,
        skipEntranceAnimation: Boolean = false,
        initialRotationDeg: Int = 0,
        initialControlsVisible: Boolean = true,
        onSnapshotProviderReady: ((() -> ViewerSnapshot)?) -> Unit = {},
        onUserDismiss: (() -> Unit)? = null,
        onEditClick: ((DoubtItem) -> Unit)? = null,
        onImageRotated: ((String) -> Unit)? = null,
        onShareClick: (DoubtItem) -> Unit
    ) {
        if (items.isEmpty()) return
        val requestedItem = items.getOrNull(startIndex) ?: items.first()
        val pageItems = items.filter { item ->
            val p = item.imagePath?.takeIf { it.isNotBlank() } ?: return@filter false
            File(p).exists()
        }.toMutableList()

        if (pageItems.isEmpty()) {
            Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
            return
        }

        val initialFilteredIndex = pageItems.indexOfFirst { it.id == requestedItem.id }
            .takeIf { it >= 0 }
            ?: startIndex.coerceIn(0, pageItems.lastIndex)

        val repository = DoubtRepository.getInstance(context)
        var currentIndex = initialFilteredIndex
        var currentItem = repository.getDoubtById(pageItems[currentIndex].id) ?: pageItems[currentIndex]
        pageItems[currentIndex] = currentItem
        var pendingRestoreRotationDeg = initialRotationDeg
        val pendingRestoreItemId = currentItem.id

        var isProcessing = false
        var isCropMode = false
        var isDockExpanded = false
        var isEditSubOpen = false
        var activePanelMode: NotePanelMode? = null
        var isPanelEditing = false
        var openedEmptyIntoEdit = false
        var isPanelExpanded = false
        var panelHeightAnim: SpringAnimation? = null
        var panelOriginalText = ""
        var areControlsVisible = initialControlsVisible
        var hideControlsRunnable: Runnable? = null
        var quickTagHold: QuickTagHoldDetector? = null
        var quickTagLadder: QuickTagLadderOverlay? = null
        var discardDialog: AlertDialog? = null
        var isConfigChangeDestroying = false
        var notifiedUserDismiss = false
        val imageExecutor = Executors.newFixedThreadPool(2)
        val mainHandler = Handler(Looper.getMainLooper())

        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024L).coerceAtLeast(16L * 1024L)
        val cacheSizeKb = (maxMemKb / 8L).coerceIn(8L * 1024L, 28L * 1024L).toInt()
        val bitmapCache = object : LruCache<String, Bitmap>(cacheSizeKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
        val cacheKeyForFile: (File) -> String = { file ->
            "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        }
        val evictCacheForPath: (String) -> Unit = { path ->
            val prefix = "$path:"
            bitmapCache.snapshot().keys
                .filter { it == path || it.startsWith(prefix) }
                .forEach { bitmapCache.remove(it) }
        }

        val binding = DialogImageViewerBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.setContentView(binding.root)
        dialog.setCanceledOnTouchOutside(false)

        val applyImmersiveFullscreen: () -> Unit = {
            dialog.window?.let { win ->
                win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                win.statusBarColor = Color.TRANSPARENT
                win.navigationBarColor = Color.TRANSPARENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    win.isStatusBarContrastEnforced = false
                    win.isNavigationBarContrastEnforced = false
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val lp = win.attributes
                    val desiredCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                    if (lp.layoutInDisplayCutoutMode != desiredCutoutMode) {
                        lp.layoutInDisplayCutoutMode = desiredCutoutMode
                        win.attributes = lp
                    }
                }
                WindowCompat.setDecorFitsSystemWindows(win, false)
                WindowCompat.getInsetsController(win, win.decorView).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                    systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        applyImmersiveFullscreen()

        // Keep overlay buttons/panels strictly inside safe display-cutout (and IME) insets
        // while the pure black scrim and photo extend edge-to-edge behind system bars & cutout.
        val baseTopPadStart = binding.viewerChromeTop.getChildAt(0)?.paddingStart ?: 0
        val baseTopPadTop = binding.viewerChromeTop.getChildAt(0)?.paddingTop ?: 0
        val baseTopPadEnd = binding.viewerChromeTop.getChildAt(0)?.paddingEnd ?: 0
        val baseTopPadBottom = binding.viewerChromeTop.getChildAt(0)?.paddingBottom ?: 0
        val baseBottomPadBottom = binding.viewerChromeBottom.paddingBottom
        val basePanelLp = binding.layoutViewerNotePanel.layoutParams as? ViewGroup.MarginLayoutParams
        val basePanelMarginStart = basePanelLp?.leftMargin ?: 0
        val basePanelMarginEnd = basePanelLp?.rightMargin ?: 0
        val basePanelMarginBottom = basePanelLp?.bottomMargin ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot) { root, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val isRtl = root.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val cutoutStart = if (isRtl) cutout.right else cutout.left
            val cutoutEnd = if (isRtl) cutout.left else cutout.right

            binding.viewerChromeTop.getChildAt(0)?.let { topRow ->
                val pl = baseTopPadStart + cutoutStart
                val pt = baseTopPadTop + cutout.top
                val pr = baseTopPadEnd + cutoutEnd
                if (topRow.paddingStart != pl || topRow.paddingTop != pt ||
                    topRow.paddingEnd != pr || topRow.paddingBottom != baseTopPadBottom
                ) {
                    topRow.setPaddingRelative(pl, pt, pr, baseTopPadBottom)
                }
            }
            val botPb = baseBottomPadBottom + cutout.bottom
            if (binding.viewerChromeBottom.paddingLeft != cutout.left ||
                binding.viewerChromeBottom.paddingRight != cutout.right ||
                binding.viewerChromeBottom.paddingBottom != botPb
            ) {
                binding.viewerChromeBottom.setPadding(cutout.left, 0, cutout.right, botPb)
            }
            (binding.layoutViewerNotePanel.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetL = basePanelMarginStart + cutout.left
                val targetR = basePanelMarginEnd + cutout.right
                val targetB = basePanelMarginBottom + max(cutout.bottom, ime.bottom)
                if (lp.leftMargin != targetL || lp.rightMargin != targetR || lp.bottomMargin != targetB) {
                    lp.leftMargin = targetL
                    lp.rightMargin = targetR
                    lp.bottomMargin = targetB
                    binding.layoutViewerNotePanel.layoutParams = lp
                }
            }
            insets
        }

        val windowFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && dialog.isShowing && !isConfigChangeDestroying) {
                applyImmersiveFullscreen()
            }
        }
        dialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(windowFocusListener)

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

        val hideKeyboard: () -> Unit = {
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(binding.etViewerPanelText.windowToken, 0)
            } catch (_: Exception) {
            }
        }

        val showKeyboard: () -> Unit = {
            binding.etViewerPanelText.requestFocus()
            binding.etViewerPanelText.post {
                if (!dialog.isShowing || isClosing || !isPanelEditing) return@post
                try {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(binding.etViewerPanelText, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {
                }
            }
        }

        val labelForItem: (DoubtItem) -> String = { item ->
            item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        }

        val activeZoomView: () -> ZoomableImageView? = {
            val vh = binding.rvViewerPager.findViewHolderForAdapterPosition(currentIndex) as? PageViewHolder
            vh?.imageView
        }

        val canPageHorizontally: () -> Boolean = {
            pageItems.size > 1 &&
                !isCropMode &&
                activePanelMode == null &&
                !isDockExpanded &&
                quickTagLadder?.isShowing != true &&
                !isClosing &&
                !isProcessing &&
                !(activeZoomView()?.isTransformed() == true)
        }

        val layoutManager = object : LinearLayoutManager(context, HORIZONTAL, false) {
            override fun canScrollHorizontally(): Boolean {
                return canPageHorizontally() && super.canScrollHorizontally()
            }
        }
        val snapHelper = PagerSnapHelper()
        binding.rvViewerPager.layoutManager = layoutManager
        binding.rvViewerPager.setHasFixedSize(true)
        binding.rvViewerPager.itemAnimator = null
        snapHelper.attachToRecyclerView(binding.rvViewerPager)

        val cancelAutoHide: () -> Unit = {
            hideControlsRunnable?.let { mainHandler.removeCallbacks(it) }
            hideControlsRunnable = null
        }

        val canAutoHideControls: () -> Boolean = {
            dialog.isShowing &&
                !isClosing &&
                !isDockExpanded &&
                !isCropMode &&
                activePanelMode == null &&
                !isProcessing
        }

        val setControlsVisible: (Boolean, Boolean) -> Unit = { visible, animate ->
            areControlsVisible = visible
            val targetAlpha = if (visible) 1f else 0f
            val top = binding.viewerChromeTop
            val bottom = binding.viewerChromeBottom

            binding.btnViewerClose.isEnabled = visible || isDockExpanded || isCropMode || activePanelMode != null
            binding.btnViewerDockHub.isEnabled = visible || isDockExpanded || isCropMode || activePanelMode != null

            top.animate().cancel()
            bottom.animate().cancel()
            MotionTokens.cancelViewSprings(top, DynamicAnimation.ALPHA)
            MotionTokens.cancelViewSprings(bottom, DynamicAnimation.ALPHA)

            if (!animate || MotionTokens.isReducedMotion(context)) {
                top.alpha = targetAlpha
                bottom.alpha = targetAlpha
                top.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                bottom.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            } else {
                if (visible) {
                    top.visibility = View.VISIBLE
                    bottom.visibility = View.VISIBLE
                }
                top.animate()
                    .alpha(targetAlpha)
                    .setDuration(CONTROLS_FADE_DURATION_MS)
                    .withEndAction {
                        if (!areControlsVisible && !isClosing && !isDockExpanded && !isCropMode && activePanelMode == null) {
                            top.visibility = View.INVISIBLE
                        }
                    }
                    .start()
                bottom.animate()
                    .alpha(targetAlpha)
                    .setDuration(CONTROLS_FADE_DURATION_MS)
                    .withEndAction {
                        if (!areControlsVisible && !isClosing && !isDockExpanded && !isCropMode && activePanelMode == null) {
                            bottom.visibility = View.INVISIBLE
                        }
                    }
                    .start()
            }
        }

        val scheduleAutoHide: () -> Unit = {
            cancelAutoHide()
            if (canAutoHideControls() && areControlsVisible) {
                val task = Runnable {
                    hideControlsRunnable = null
                    if (canAutoHideControls()) {
                        setControlsVisible(false, true)
                    }
                }
                hideControlsRunnable = task
                mainHandler.postDelayed(task, AUTO_HIDE_DELAY_MS)
            }
        }

        val showControlsAndResetTimer: () -> Unit = {
            if (!areControlsVisible) {
                setControlsVisible(true, true)
            }
            scheduleAutoHide()
        }

        val closeWithAnimationRef = arrayOf<(() -> Unit)?>(null)
        val swipeDownListener = object : ZoomableImageView.SwipeDownListener {
            override fun onSwipeStart() {
                cancelAutoHide()
                MotionTokens.cancelViewSprings(
                    binding.rvViewerPager,
                    DynamicAnimation.TRANSLATION_Y,
                    DynamicAnimation.SCALE_X,
                    DynamicAnimation.SCALE_Y
                )
                MotionTokens.cancelViewSprings(binding.vViewerScrim, DynamicAnimation.ALPHA)
                binding.viewerChromeTop.animate().cancel()
                binding.viewerChromeBottom.animate().cancel()
                MotionTokens.cancelViewSprings(binding.viewerChromeTop, DynamicAnimation.ALPHA)
                MotionTokens.cancelViewSprings(binding.viewerChromeBottom, DynamicAnimation.ALPHA)
            }

            override fun onSwipeDrag(deltaY: Float) {
                if (isClosing || activePanelMode != null || isDockExpanded || isCropMode) return
                val progress = (deltaY / (360f * density)).coerceIn(0f, 1f)
                binding.rvViewerPager.translationY = deltaY
                val scale = (1f - progress * 0.22f).coerceIn(0.76f, 1f)
                binding.rvViewerPager.scaleX = scale
                binding.rvViewerPager.scaleY = scale
                binding.vViewerScrim.alpha = (1f - progress * 0.72f).coerceIn(0.2f, 1f)
                if (areControlsVisible) {
                    binding.viewerChromeTop.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
                    binding.viewerChromeBottom.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
                }
            }

            override fun onSwipeRelease(deltaY: Float, velocityY: Float) {
                if (isClosing || activePanelMode != null || isDockExpanded || isCropMode) return
                if (deltaY > dismissThresholdPx || velocityY > 1100f * density) {
                    closeWithAnimationRef[0]?.invoke()
                } else {
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.TRANSLATION_Y, 0f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_Y, 1f)
                    MotionTokens.springFade(binding.vViewerScrim, 1f)
                    val targetAlpha = if (areControlsVisible) 1f else 0f
                    MotionTokens.springFade(binding.viewerChromeTop, targetAlpha)
                    MotionTokens.springFade(binding.viewerChromeBottom, targetAlpha)
                    if (areControlsVisible) {
                        scheduleAutoHide()
                    }
                }
            }
        }

        val handleImageSingleTap: () -> Unit = {
            if (!isClosing && !isCropMode && activePanelMode == null && quickTagLadder?.isShowing != true && quickTagHold?.consumeFiredThisGesture() != true) {
                if (isDockExpanded) {
                    // Handled by backdrop, keep safe fallback
                    showControlsAndResetTimer()
                } else if (areControlsVisible) {
                    cancelAutoHide()
                    setControlsVisible(false, true)
                } else {
                    setControlsVisible(true, true)
                    scheduleAutoHide()
                }
            }
        }

        val handleImageZoomOrPan: () -> Unit = {
            quickTagHold?.cancel()
            if (canAutoHideControls()) {
                cancelAutoHide()
                if (areControlsVisible) {
                    setControlsVisible(false, true)
                }
            }
        }

        quickTagLadder = QuickTagLadderOverlay(
            context = context,
            rootContainer = binding.viewerRoot,
            repository = repository,
            getCurrentItem = { currentItem },
            onItemUpdated = { updated ->
                currentItem = updated
                if (currentIndex in pageItems.indices) {
                    pageItems[currentIndex] = updated
                }
            },
            onDismissed = {
                if (canAutoHideControls() && areControlsVisible) {
                    scheduleAutoHide()
                }
            }
        )
        quickTagHold = QuickTagHoldDetector(
            rootView = binding.viewerRoot,
            canTrigger = {
                dialog.isShowing &&
                    !isClosing &&
                    !isCropMode &&
                    activePanelMode == null &&
                    !isDockExpanded &&
                    quickTagLadder?.isShowing != true &&
                    !isProcessing
            },
            onTrigger = {
                cancelAutoHide()
                val now = SystemClock.uptimeMillis()
                val cancelEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                binding.rvViewerPager.dispatchTouchEvent(cancelEv)
                cancelEv.recycle()
                quickTagLadder?.show()
            }
        )

        val pagerAdapter = object : RecyclerView.Adapter<PageViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
                val imageView = ZoomableImageView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    contentDescription = "Captured question screenshot"
                    setPadding(0, 0, 0, 0)
                }
                return PageViewHolder(imageView)
            }

            override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
                val item = pageItems[position]
                val path = item.imagePath.orEmpty()
                val file = File(path)
                val cacheKey = cacheKeyForFile(file)
                holder.boundKey = cacheKey
                holder.imageView.isInteractionEnabled = !isCropMode && activePanelMode == null
                holder.imageView.swipeDownListener = swipeDownListener
                holder.imageView.onSingleTapListener = handleImageSingleTap
                holder.imageView.onZoomOrPanListener = handleImageZoomOrPan
                holder.imageView.onMultiTouchListener = {
                    quickTagHold?.cancel()
                }
                holder.imageView.onRawTouchListener = { ev ->
                    if (quickTagLadder?.isShowing != true) {
                        quickTagHold?.onTouchEvent(ev)
                    }
                    if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                        quickTagHold?.consumeFiredThisGesture()
                    }
                }

                val applyRestoredRotationIfPending = {
                    if (pendingRestoreRotationDeg != 0 && item.id == pendingRestoreItemId) {
                        val deg = pendingRestoreRotationDeg
                        pendingRestoreRotationDeg = 0
                        holder.imageView.setInitialCardinalRotation(deg)
                    }
                }

                val cached = bitmapCache.get(cacheKey)
                if (cached != null && !cached.isRecycled) {
                    if (pendingRestoreRotationDeg != 0 && item.id == pendingRestoreItemId) {
                        holder.imageView.setInitialCardinalRotation(pendingRestoreRotationDeg)
                        pendingRestoreRotationDeg = 0
                    }
                    holder.imageView.setImageBitmap(cached)
                    return
                }

                holder.imageView.setImageDrawable(null)
                if (!file.exists() || imageExecutor.isShutdown) return
                try {
                    imageExecutor.execute {
                        val decoded = decodeSampledBitmap(file, MAX_DIMENSION_PX)
                            ?: decodeSampledBitmap(file, FALLBACK_DIMENSION_PX)
                            ?: return@execute
                        mainHandler.post {
                            val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                            if (!dialog.isShowing || !hostAlive || isClosing) {
                                if (!decoded.isRecycled) decoded.recycle()
                                return@post
                            }
                            bitmapCache.put(cacheKey, decoded)
                            if (holder.boundKey == cacheKey) {
                                applyRestoredRotationIfPending()
                                holder.imageView.setImageBitmap(decoded)
                                if (isCropMode && holder.bindingAdapterPosition == currentIndex) {
                                    holder.imageView.post {
                                        if (!dialog.isShowing || isClosing || !isCropMode) return@post
                                        if (holder.bindingAdapterPosition == currentIndex) {
                                            holder.imageView.getDisplayedImageRect()?.let { bounds ->
                                                binding.cropOverlayView.setImageBounds(bounds)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                }
            }

            override fun onViewRecycled(holder: PageViewHolder) {
                holder.boundKey = null
                holder.imageView.swipeDownListener = null
                holder.imageView.onSingleTapListener = null
                holder.imageView.onZoomOrPanListener = null
                holder.imageView.onMultiTouchListener = null
                holder.imageView.onRawTouchListener = null
                holder.imageView.resetZoom()
                holder.imageView.setImageDrawable(null)
            }

            override fun getItemCount(): Int = pageItems.size
        }

        binding.rvViewerPager.adapter = pagerAdapter
        binding.rvViewerPager.scrollToPosition(currentIndex)

        val syncDockDots: () -> Unit = {
            binding.vViewerDoubtDot.visibility = if (currentItem.content.isNotBlank()) View.VISIBLE else View.GONE
            binding.vViewerSolutionDot.visibility = if (currentItem.solutionText.isNotBlank()) View.VISIBLE else View.GONE
        }

        val syncHeaderForCurrentItem: () -> Unit = {
            if (!isCropMode) {
                binding.tvViewerTitle.text = labelForItem(currentItem)
            }
            if (pageItems.size > 1) {
                binding.tvViewerPosition.visibility = View.VISIBLE
                binding.tvViewerPosition.text = "${currentIndex + 1} / ${pageItems.size}"
                binding.tvViewerZoomHint.text = "Swipe • Pinch to zoom • Double-tap"
            } else {
                binding.tvViewerPosition.visibility = View.GONE
                binding.tvViewerZoomHint.text = context.getString(R.string.viewer_zoom_hint)
            }
            syncDockDots()
        }

        val onPageSelected: (Int) -> Unit = { newPos ->
            if (newPos in pageItems.indices && newPos != currentIndex) {
                val prevIdx = currentIndex
                currentIndex = newPos
                quickTagHold?.cancel()
                if (quickTagLadder?.isShowing == true) quickTagLadder?.dismiss(animate = true)
                (binding.rvViewerPager.findViewHolderForAdapterPosition(prevIdx) as? PageViewHolder)?.imageView?.resetZoom()
                val fresh = repository.getDoubtById(pageItems[newPos].id) ?: pageItems[newPos]
                pageItems[newPos] = fresh
                currentItem = fresh
                syncHeaderForCurrentItem()
                showControlsAndResetTimer()
            }
        }

        binding.rvViewerPager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val snapped = snapHelper.findSnapView(layoutManager) ?: return
                val pos = layoutManager.getPosition(snapped)
                if (pos != RecyclerView.NO_POSITION && pos != currentIndex) {
                    onPageSelected(pos)
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val snapped = snapHelper.findSnapView(layoutManager) ?: return
                    val pos = layoutManager.getPosition(snapped)
                    if (pos != RecyclerView.NO_POSITION) {
                        onPageSelected(pos)
                    }
                }
            }
        })

        val viewerPalette = AppThemeManager.palette(context)
        val viewerAccent = AppThemeManager.accentPrimary(viewerPalette.accent, isDark = true)
        binding.btnViewerCropSave.backgroundTintList = ColorStateList.valueOf(viewerAccent)
        val cropSaveInk = AppThemeManager.contrastInkFor(viewerAccent)
        binding.btnViewerCropSave.setTextColor(cropSaveInk)
        binding.btnViewerCropSave.iconTint = ColorStateList.valueOf(cropSaveInk)
        val viewerAccentTint = ColorStateList.valueOf(viewerAccent)
        binding.ivViewerDockHubIcon.imageTintList = viewerAccentTint
        binding.btnViewerSubCrop.iconTint = viewerAccentTint
        binding.btnViewerSubDetails.iconTint = viewerAccentTint
        binding.ivViewerDoubtIcon.imageTintList = viewerAccentTint
        binding.ivViewerShareIcon.imageTintList = viewerAccentTint
        binding.tvViewerEditCropLabel.text = if (onEditClick != null) "Edit / Crop" else "Crop"
        binding.symbolsStripViewer.setDarkGlassStyle(true)
        val panelEditorController = RichTextEditorController.attach(binding.etViewerPanelText, darkSurface = true)
        panelEditorController.setActiveStyleListener {
            binding.symbolsStripViewer.refreshActiveStates()
        }
        binding.symbolsStripViewer.attachTarget(binding.etViewerPanelText)
        syncHeaderForCurrentItem()

        val panelHeightProp = object : FloatPropertyCompat<View>("viewerPanelHeight") {
            override fun getValue(view: View): Float = view.layoutParams.height.toFloat()
            override fun setValue(view: View, value: Float) {
                val lp = view.layoutParams
                lp.height = value.toInt().coerceAtLeast(1)
                view.layoutParams = lp
            }
        }

        val computePanelHeights: () -> Pair<Int, Int> = {
            val rootH = binding.viewerRoot.height.takeIf { it > 0 }
                ?: context.resources.displayMetrics.heightPixels
            val maxAvail = (rootH - (76f * density).toInt()).coerceAtLeast(1).coerceAtMost(rootH)
            val compact = ((rootH * 0.36f).toInt())
                .coerceIn((160f * density).toInt(), (320f * density).toInt())
                .coerceAtMost(maxAvail)
            val expanded = maxAvail.coerceAtLeast(compact)
            compact to expanded
        }

        val applyPanelExpandedState: (Boolean, Boolean) -> Unit = { expanded, animate ->
            isPanelExpanded = expanded
            binding.btnViewerPanelExpand.setImageResource(
                if (expanded) R.drawable.ic_shrink else R.drawable.ic_expand
            )
            binding.btnViewerPanelExpand.contentDescription =
                if (expanded) "Collapse panel" else "Expand panel"

            val (compactH, expandedH) = computePanelHeights()
            val targetH = if (expanded) expandedH else compactH
            val panel = binding.layoutViewerNotePanel

            panelHeightAnim?.cancel()
            panelHeightAnim = null

            if (!animate || MotionTokens.isReducedMotion(context)) {
                val lp = panel.layoutParams
                lp.height = targetH
                panel.layoutParams = lp
            } else {
                if (panel.layoutParams.height <= 0) {
                    val lp = panel.layoutParams
                    lp.height = compactH
                    panel.layoutParams = lp
                }
                MotionTokens.popView(binding.btnViewerPanelExpand, 0.86f)
                panelHeightAnim = MotionTokens.createFloatAnimation(
                    target = panel,
                    property = panelHeightProp,
                    finalValue = targetH.toFloat(),
                    stiffness = MotionTokens.SPATIAL_STIFFNESS,
                    dampingRatio = MotionTokens.SPATIAL_DAMPING
                ).apply {
                    start()
                }
            }
        }

        val layoutChangeListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val oldW = oldRight - oldLeft
            val newH = bottom - top
            val oldH = oldBottom - oldTop
            if (oldW > 0 && newW != oldW) {
                quickTagHold?.cancel()
                if (quickTagLadder?.isShowing == true) {
                    quickTagLadder?.dismiss(animate = false)
                }
            }
            if (isCropMode && newW > 0 && newH > 0 && (newW != oldW || newH != oldH)) {
                binding.rvViewerPager.post {
                    if (!dialog.isShowing || isClosing || !isCropMode) return@post
                    activeZoomView()?.getDisplayedImageRect()?.let { bounds ->
                        binding.cropOverlayView.setImageBounds(bounds)
                    }
                }
            }
            if (activePanelMode != null && newH != oldH && newH > 0) {
                val (compactH, expandedH) = computePanelHeights()
                val lp = binding.layoutViewerNotePanel.layoutParams
                val target = if (isPanelExpanded) expandedH else compactH.coerceAtMost(expandedH)
                if (lp.height != target) {
                    panelHeightAnim?.cancel()
                    lp.height = target
                    binding.layoutViewerNotePanel.layoutParams = lp
                }
            }
        }
        binding.viewerRoot.addOnLayoutChangeListener(layoutChangeListener)

        val dockItems = listOf(
            binding.actionViewerDoubt,
            binding.actionViewerSolution,
            binding.actionViewerEditCrop,
            binding.actionViewerRotate,
            binding.actionViewerShare
        )

        val setEditSubVisible: (Boolean) -> Unit = { visible ->
            isEditSubOpen = visible
            val sub = binding.layoutViewerEditSubChoice
            if (visible) {
                sub.visibility = View.VISIBLE
                if (MotionTokens.isReducedMotion(context)) {
                    sub.alpha = 1f
                    sub.scaleX = 1f
                    sub.scaleY = 1f
                    sub.translationY = 0f
                } else {
                    sub.alpha = 0f
                    sub.scaleX = 0.85f
                    sub.scaleY = 0.85f
                    sub.translationY = 10f * density
                    MotionTokens.springFade(sub, 1f)
                    MotionTokens.springTo(sub, DynamicAnimation.SCALE_X, 1f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                    MotionTokens.springTo(sub, DynamicAnimation.SCALE_Y, 1f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                    MotionTokens.springTo(sub, DynamicAnimation.TRANSLATION_Y, 0f, MotionTokens.SPATIAL_STIFFNESS, MotionTokens.SPATIAL_DAMPING)
                }
            } else {
                MotionTokens.cancelAllSprings(sub)
                sub.visibility = View.GONE
            }
        }

        val setDockExpanded: (Boolean, Boolean) -> Unit = { expanded, animate ->
            if (expanded != isDockExpanded || !animate) {
                isDockExpanded = expanded
                if (expanded) {
                    cancelAutoHide()
                    setControlsVisible(true, animate)
                } else {
                    setEditSubVisible(false)
                    scheduleAutoHide()
                }

                binding.vViewerDockBackdrop.visibility =
                    if (expanded && activePanelMode == null && !isCropMode) View.VISIBLE else View.GONE
                binding.tvViewerZoomHint.visibility =
                    if (!expanded && activePanelMode == null && !isCropMode) View.VISIBLE else View.GONE

                binding.btnViewerDockHub.setBackgroundResource(
                    if (expanded) R.drawable.bg_viewer_dock_hub_active else R.drawable.bg_viewer_dock_hub
                )
                binding.btnViewerDockHub.contentDescription =
                    if (expanded) "Close image actions" else "Open image actions"

                val screenW = binding.viewerRoot.width.takeIf { it > 0 }
                    ?: context.resources.displayMetrics.widthPixels
                val safeHalfWing = (screenW - 76f * density) / 2f
                val stepX = (safeHalfWing / 2f).coerceIn(48f * density, 62f * density)
                val crownY = -74f * density

                val targets = listOf(
                    Triple(binding.actionViewerDoubt, -stepX * 2f, -2f * density),
                    Triple(binding.actionViewerSolution, -stepX, -2f * density),
                    Triple(binding.actionViewerEditCrop, 0f, crownY),
                    Triple(binding.actionViewerRotate, stepX, -2f * density),
                    Triple(binding.actionViewerShare, stepX * 2f, -2f * density)
                )

                val reduced = !animate || MotionTokens.isReducedMotion(context)
                if (expanded) {
                    if (reduced) {
                        binding.ivViewerDockHubIcon.alpha = 0f
                        binding.ivViewerDockHubIcon.rotation = 90f
                        binding.ivViewerDockCloseIcon.alpha = 1f
                        binding.ivViewerDockCloseIcon.rotation = 0f
                        for ((view, tx, ty) in targets) {
                            MotionTokens.cancelAllSprings(view)
                            view.visibility = View.VISIBLE
                            view.isEnabled = true
                            view.alpha = 1f
                            view.scaleX = 1f
                            view.scaleY = 1f
                            view.translationX = tx
                            view.translationY = ty
                        }
                    } else {
                        MotionTokens.springFade(binding.ivViewerDockHubIcon, 0f)
                        MotionTokens.springTo(binding.ivViewerDockHubIcon, DynamicAnimation.ROTATION, 90f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                        MotionTokens.springFade(binding.ivViewerDockCloseIcon, 1f)
                        MotionTokens.springTo(binding.ivViewerDockCloseIcon, DynamicAnimation.ROTATION, 0f, MotionTokens.SPATIAL_STIFFNESS, 0.62f)
                        MotionTokens.popView(binding.btnViewerDockHub, 0.88f)

                        targets.forEachIndexed { idx, (view, tx, ty) ->
                            MotionTokens.cancelAllSprings(view)
                            view.visibility = View.VISIBLE
                            view.isEnabled = true
                            view.alpha = 0f
                            view.scaleX = 0.28f
                            view.scaleY = 0.28f
                            view.translationX = 0f
                            view.translationY = 0f
                            val delay = when (idx) {
                                1, 3 -> 0L
                                2 -> 25L
                                else -> 45L
                            }
                            view.postDelayed({
                                if (!dialog.isShowing || isClosing || !isDockExpanded) return@postDelayed
                                MotionTokens.springFade(view, 1f)
                                MotionTokens.springTo(view, DynamicAnimation.TRANSLATION_X, tx, 420f, 0.62f)
                                MotionTokens.springTo(view, DynamicAnimation.TRANSLATION_Y, ty, 420f, 0.62f)
                                MotionTokens.springTo(view, DynamicAnimation.SCALE_X, 1f, 460f, 0.58f)
                                MotionTokens.springTo(view, DynamicAnimation.SCALE_Y, 1f, 460f, 0.58f)
                            }, delay)
                        }
                    }
                } else {
                    for (view in dockItems) {
                        view.isEnabled = false
                    }
                    if (reduced) {
                        binding.ivViewerDockHubIcon.alpha = 1f
                        binding.ivViewerDockHubIcon.rotation = 0f
                        binding.ivViewerDockCloseIcon.alpha = 0f
                        binding.ivViewerDockCloseIcon.rotation = -90f
                        for (view in dockItems) {
                            MotionTokens.cancelAllSprings(view)
                            view.visibility = View.INVISIBLE
                            view.alpha = 0f
                            view.translationX = 0f
                            view.translationY = 0f
                            view.scaleX = 0.3f
                            view.scaleY = 0.3f
                        }
                    } else {
                        MotionTokens.springFade(binding.ivViewerDockHubIcon, 1f)
                        MotionTokens.springTo(binding.ivViewerDockHubIcon, DynamicAnimation.ROTATION, 0f, MotionTokens.SPATIAL_STIFFNESS, 0.68f)
                        MotionTokens.springFade(binding.ivViewerDockCloseIcon, 0f)
                        MotionTokens.springTo(binding.ivViewerDockCloseIcon, DynamicAnimation.ROTATION, -90f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)

                        for (view in dockItems) {
                            MotionTokens.springFade(view, 0f) {
                                if (!isDockExpanded) {
                                    view.visibility = View.INVISIBLE
                                }
                            }
                            MotionTokens.springTo(view, DynamicAnimation.TRANSLATION_X, 0f, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
                            MotionTokens.springTo(view, DynamicAnimation.TRANSLATION_Y, 0f, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
                            MotionTokens.springTo(view, DynamicAnimation.SCALE_X, 0.3f, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
                            MotionTokens.springTo(view, DynamicAnimation.SCALE_Y, 0.3f, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
                        }
                    }
                }
            }
        }

        val setAllVisiblePagesInteractive: (Boolean) -> Unit = { enabled ->
            for (i in 0 until binding.rvViewerPager.childCount) {
                val child = binding.rvViewerPager.getChildAt(i)
                (child as? ZoomableImageView)?.isInteractionEnabled = enabled
            }
        }

        val renderPanelViewMode: (NotePanelMode) -> Unit = { mode ->
            val isSolution = mode == NotePanelMode.SOLUTION
            val rawText = if (isSolution) currentItem.solutionText.trim() else currentItem.content.trim()
            isPanelEditing = false
            hideKeyboard()
            binding.layoutViewerPanelEdit.visibility = View.GONE
            binding.svViewerPanelView.visibility = View.VISIBLE
            binding.btnViewerPanelEdit.visibility = View.VISIBLE
            binding.btnViewerPanelSave.visibility = View.GONE
            binding.btnViewerPanelCancel.text = "Close"
            binding.tvViewerPanelBody.text = SolutionTextFormatter.format(rawText, darkSurface = true)
            binding.svViewerPanelView.scrollTo(0, 0)
        }

        val enterPanelEditMode: (NotePanelMode, Boolean) -> Unit = { mode, requestFocusKeyboard ->
            val isSolution = mode == NotePanelMode.SOLUTION
            val rawText = if (isSolution) currentItem.solutionText else currentItem.content
            isPanelEditing = true
            binding.svViewerPanelView.visibility = View.GONE
            binding.layoutViewerPanelEdit.visibility = View.VISIBLE
            binding.btnViewerPanelEdit.visibility = View.GONE
            binding.btnViewerPanelSave.visibility = View.VISIBLE
            binding.btnViewerPanelCancel.text = "Cancel"
            binding.etViewerPanelText.hint = if (isSolution) {
                "Add a formula, trick, shortcut, or solution..."
            } else {
                "Write your full doubt note here..."
            }
            panelEditorController.loadMarkup(rawText)
            panelOriginalText = panelEditorController.exportMarkup()
            if (requestFocusKeyboard) {
                showKeyboard()
            }
        }

        val closeNotePanel: () -> Unit = {
            hideKeyboard()
            panelHeightAnim?.cancel()
            panelHeightAnim = null
            activePanelMode = null
            isPanelEditing = false
            openedEmptyIntoEdit = false
            isPanelExpanded = false
            setAllVisiblePagesInteractive(!isCropMode)
            val panel = binding.layoutViewerNotePanel
            if (MotionTokens.isReducedMotion(context)) {
                MotionTokens.cancelAllSprings(panel)
                panel.visibility = View.GONE
            } else {
                MotionTokens.springFade(panel, 0f) {
                    if (activePanelMode == null) {
                        panel.visibility = View.GONE
                    }
                }
                MotionTokens.springTo(panel, DynamicAnimation.TRANSLATION_Y, 44f * density, MotionTokens.SNAPPY_STIFFNESS, 0.88f)
            }
            binding.viewerChromeBottom.visibility = View.VISIBLE
            binding.tvViewerZoomHint.visibility = if (!isDockExpanded && !isCropMode) View.VISIBLE else View.GONE
            binding.vViewerDockBackdrop.visibility = if (isDockExpanded && !isCropMode) View.VISIBLE else View.GONE
            showControlsAndResetTimer()
        }

        val requestCancelNotePanel: () -> Unit = {
            val mode = activePanelMode
            if (mode == null) {
                closeNotePanel()
            } else if (!isPanelEditing) {
                closeNotePanel()
            } else {
                val currentText = panelEditorController.exportMarkup()
                val existingText = if (mode == NotePanelMode.SOLUTION) currentItem.solutionText else currentItem.content
                val exitAction: () -> Unit = {
                    if (!openedEmptyIntoEdit && existingText.isNotBlank()) {
                        renderPanelViewMode(mode)
                    } else {
                        closeNotePanel()
                    }
                }
                if (currentText != panelOriginalText) {
                    val label = if (mode == NotePanelMode.SOLUTION) "solution" else "doubt note"
                    discardDialog?.dismiss()
                    val dlg = AppThemeManager.showStyledDialog(
                        MaterialAlertDialogBuilder(context)
                            .setTitle("Discard changes?")
                            .setMessage("Your unsaved edits to this $label will be lost.")
                            .setPositiveButton("Discard") { _, _ -> exitAction() }
                            .setNegativeButton("Keep Editing", null),
                        viewerPalette
                    )
                    discardDialog = dlg
                    dlg.setOnDismissListener {
                        if (discardDialog === dlg) discardDialog = null
                    }
                } else {
                    exitAction()
                }
            }
        }

        val openNotePanel: (NotePanelMode) -> Unit = { mode ->
            setDockExpanded(false, true)
            cancelAutoHide()
            setControlsVisible(true, true)
            activePanelMode = mode
            setAllVisiblePagesInteractive(false)
            binding.vViewerDockBackdrop.visibility = View.GONE
            binding.viewerChromeBottom.visibility = View.GONE

            val fresh = repository.getDoubtById(pageItems[currentIndex].id) ?: pageItems[currentIndex]
            pageItems[currentIndex] = fresh
            currentItem = fresh

            val isSolution = mode == NotePanelMode.SOLUTION
            val accentColor = if (isSolution) {
                Color.parseColor("#5CE0A0")
            } else {
                viewerAccent
            }

            binding.ivViewerPanelIcon.setImageResource(
                if (isSolution) R.drawable.ic_bulb else R.drawable.ic_note_text
            )
            binding.ivViewerPanelIcon.imageTintList = ColorStateList.valueOf(accentColor)
            binding.tvViewerPanelTitle.text = if (isSolution) "SOLUTION / TRICK / FORMAT" else "DOUBT NOTE"
            binding.tvViewerPanelTitle.setTextColor(accentColor)
            binding.btnViewerPanelEdit.setTextColor(accentColor)
            binding.btnViewerPanelEdit.iconTint = ColorStateList.valueOf(accentColor)
            binding.btnViewerPanelSave.backgroundTintList = ColorStateList.valueOf(accentColor)
            binding.btnViewerPanelSave.setTextColor(AppThemeManager.contrastInkFor(accentColor))

            val initialText = if (isSolution) currentItem.solutionText else currentItem.content
            if (initialText.isBlank()) {
                openedEmptyIntoEdit = true
                enterPanelEditMode(mode, true)
            } else {
                openedEmptyIntoEdit = false
                renderPanelViewMode(mode)
            }
            applyPanelExpandedState(false, false)

            val panel = binding.layoutViewerNotePanel
            panel.visibility = View.VISIBLE
            if (MotionTokens.isReducedMotion(context)) {
                panel.alpha = 1f
                panel.translationY = 0f
                panel.scaleX = 1f
                panel.scaleY = 1f
            } else {
                panel.alpha = 0f
                panel.translationY = 56f * density
                panel.scaleX = 0.96f
                panel.scaleY = 0.96f
                MotionTokens.springFade(panel, 1f)
                MotionTokens.springTo(panel, DynamicAnimation.TRANSLATION_Y, 0f, MotionTokens.SPATIAL_STIFFNESS, MotionTokens.SPATIAL_DAMPING)
                MotionTokens.springTo(panel, DynamicAnimation.SCALE_X, 1f, MotionTokens.SPATIAL_STIFFNESS, MotionTokens.SPATIAL_DAMPING)
                MotionTokens.springTo(panel, DynamicAnimation.SCALE_Y, 1f, MotionTokens.SPATIAL_STIFFNESS, MotionTokens.SPATIAL_DAMPING)
            }
        }

        val setCropMode: (Boolean) -> Unit = { enabled ->
            isCropMode = enabled
            if (enabled) {
                cancelAutoHide()
                setControlsVisible(true, true)
                setDockExpanded(false, false)
            }
            setAllVisiblePagesInteractive(!enabled && activePanelMode == null)
            if (enabled) {
                val targetIv = activeZoomView()
                targetIv?.resetZoom()
                binding.tvViewerTitle.text = "Crop Screenshot"
                binding.tvViewerPosition.visibility = View.GONE
                binding.tvViewerZoomHint.visibility = View.GONE
                binding.layoutViewerDockStage.visibility = View.GONE
                binding.vViewerDockBackdrop.visibility = View.GONE
                binding.layoutViewerCropActions.visibility = View.VISIBLE
                binding.cropOverlayView.visibility = View.VISIBLE
                val targetForBounds = targetIv ?: binding.rvViewerPager
                targetForBounds.post {
                    if (!dialog.isShowing || isClosing || !isCropMode) return@post
                    activeZoomView()?.getDisplayedImageRect()?.let { bounds ->
                        binding.cropOverlayView.setImageBounds(bounds)
                    }
                }
            } else {
                binding.cropOverlayView.visibility = View.GONE
                binding.layoutViewerCropActions.visibility = View.GONE
                binding.layoutViewerDockStage.visibility = View.VISIBLE
                binding.tvViewerZoomHint.visibility = View.VISIBLE
                syncHeaderForCurrentItem()
                showControlsAndResetTimer()
            }
        }

        val closeWithAnimation: () -> Unit = {
            if (!isClosing) {
                isClosing = true
                cancelAutoHide()
                binding.viewerChromeTop.animate().cancel()
                binding.viewerChromeBottom.animate().cancel()
                hideKeyboard()
                if (MotionTokens.isReducedMotion(context)) {
                    safeDismiss()
                } else {
                    MotionTokens.springFade(binding.vViewerScrim, 0f)
                    MotionTokens.springFade(binding.viewerChromeTop, 0f)
                    MotionTokens.springFade(binding.viewerChromeBottom, 0f)
                    if (currentIndex == initialFilteredIndex &&
                        sourceRect != null && !sourceRect.isEmpty &&
                        binding.viewerRoot.width > 0
                    ) {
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
                            binding.rvViewerPager, DynamicAnimation.TRANSLATION_X, tx,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.rvViewerPager, DynamicAnimation.TRANSLATION_Y, ty,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.rvViewerPager, DynamicAnimation.SCALE_X, targetScale,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        )
                        MotionTokens.springTo(
                            binding.rvViewerPager, DynamicAnimation.SCALE_Y, targetScale,
                            MotionTokens.SNAPPY_STIFFNESS, 0.85f
                        ) {
                            safeDismiss()
                        }
                    } else {
                        val exitY = binding.rvViewerPager.translationY + 180f * density
                        MotionTokens.springFade(binding.rvViewerPager, 0f)
                        MotionTokens.springTo(
                            binding.rvViewerPager, DynamicAnimation.TRANSLATION_Y, exitY,
                            MotionTokens.SNAPPY_STIFFNESS, 0.9f
                        ) {
                            safeDismiss()
                        }
                    }
                }
            }
        }
        closeWithAnimationRef[0] = closeWithAnimation

        binding.btnViewerClose.setOnClickListener {
            when {
                activePanelMode != null -> requestCancelNotePanel()
                isCropMode && !isProcessing -> setCropMode(false)
                isDockExpanded && !isProcessing -> setDockExpanded(false, true)
                !isProcessing -> closeWithAnimation()
            }
        }

        binding.vViewerDockBackdrop.setOnClickListener {
            if (activePanelMode == null && isDockExpanded && !isProcessing) {
                setDockExpanded(false, true)
            }
        }

        binding.btnViewerDockHub.setOnClickListener {
            if (isClosing || isProcessing || isCropMode || activePanelMode != null) return@setOnClickListener
            setDockExpanded(!isDockExpanded, true)
        }

        binding.actionViewerDoubt.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            openNotePanel(NotePanelMode.DOUBT)
        }

        binding.actionViewerSolution.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            openNotePanel(NotePanelMode.SOLUTION)
        }

        binding.actionViewerEditCrop.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            if (onEditClick != null) {
                setEditSubVisible(!isEditSubOpen)
            } else {
                setCropMode(true)
            }
        }

        binding.btnViewerSubCrop.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            setEditSubVisible(false)
            setCropMode(true)
        }

        binding.btnViewerSubDetails.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            isClosing = true
            safeDismiss()
            onEditClick?.invoke(currentItem)
        }

        binding.actionViewerShare.setOnClickListener {
            if (isClosing || isProcessing) return@setOnClickListener
            setDockExpanded(false, true)
            onShareClick(currentItem)
        }

        binding.actionViewerRotate.setOnClickListener {
            if (isClosing || isProcessing || imageExecutor.isShutdown) return@setOnClickListener
            val targetPath = currentItem.imagePath ?: return@setOnClickListener
            if (!File(targetPath).exists()) {
                Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val itemId = currentItem.id
            val targetIndex = currentIndex
            isProcessing = true
            binding.actionViewerRotate.isEnabled = false
            binding.actionViewerRotate.alpha = 0.5f
            binding.actionViewerEditCrop.isEnabled = false
            binding.actionViewerEditCrop.alpha = 0.5f
            try {
                imageExecutor.execute {
                    val oldFile = File(targetPath)
                    val oldExt = oldFile.extension.lowercase()
                    val isShared = repository.isImagePathShared(targetPath)
                    val needsNewFile = isShared || (oldExt != "jpg" && oldExt != "jpeg")
                    val destFile = if (needsNewFile) {
                        val dir = oldFile.parentFile
                        if (dir != null) {
                            File(
                                dir,
                                "edit_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.jpg"
                            )
                        } else {
                            null
                        }
                    } else {
                        oldFile
                    }
                    val rotated = if (oldFile.exists() && destFile != null) {
                        rotateImageFileClockwise90(oldFile, destFile)
                    } else {
                        null
                    }
                    val committedFile = if (rotated != null && destFile != null && needsNewFile) {
                        if (repository.replaceImagePathIfMatches(itemId, targetPath, destFile.absolutePath)) {
                            if (!isShared && oldFile.absolutePath != destFile.absolutePath && oldFile.exists()) {
                                runCatching { oldFile.delete() }
                            }
                            destFile
                        } else {
                            runCatching { destFile.delete() }
                            null
                        }
                    } else if (rotated != null && destFile != null) {
                        destFile
                    } else {
                        if (needsNewFile && destFile != null && destFile.exists()) {
                            runCatching { destFile.delete() }
                        }
                        null
                    }
                    mainHandler.post {
                        isProcessing = false
                        val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                        if (!dialog.isShowing || !hostAlive || isClosing) {
                            if (rotated != null && !rotated.isRecycled) rotated.recycle()
                            return@post
                        }
                        binding.actionViewerRotate.isEnabled = isDockExpanded
                        binding.actionViewerRotate.alpha = if (isDockExpanded) 1f else 0f
                        binding.actionViewerEditCrop.isEnabled = isDockExpanded
                        binding.actionViewerEditCrop.alpha = if (isDockExpanded) 1f else 0f
                        if (rotated != null && committedFile != null) {
                            val newPath = committedFile.absolutePath
                            val baseItem = repository.getDoubtById(itemId) ?: pageItems[targetIndex]
                            val updatedItem = baseItem.copy(imagePath = newPath, ocrText = "")
                            pageItems[targetIndex] = updatedItem
                            if (currentIndex == targetIndex) {
                                currentItem = updatedItem
                            }
                            repository.updateOcrText(updatedItem.id, "")
                            OcrHelper.scanItemAsync(context, updatedItem.id, newPath)
                            evictCacheForPath(targetPath)
                            evictCacheForPath(newPath)
                            val newKey = cacheKeyForFile(committedFile)
                            bitmapCache.put(newKey, rotated)
                            pagerAdapter.notifyItemChanged(targetIndex)
                            onImageRotated?.invoke(newPath)
                        } else {
                            if (rotated != null && !rotated.isRecycled) rotated.recycle()
                            Toast.makeText(context, "Could not rotate screenshot", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                isProcessing = false
                binding.actionViewerRotate.isEnabled = isDockExpanded
                binding.actionViewerRotate.alpha = if (isDockExpanded) 1f else 0f
                binding.actionViewerEditCrop.isEnabled = isDockExpanded
                binding.actionViewerEditCrop.alpha = if (isDockExpanded) 1f else 0f
            }
        }

        binding.btnViewerPanelEdit.setOnClickListener {
            val mode = activePanelMode ?: return@setOnClickListener
            enterPanelEditMode(mode, true)
        }

        binding.btnViewerPanelExpand.setOnClickListener {
            if (activePanelMode == null) return@setOnClickListener
            applyPanelExpandedState(!isPanelExpanded, true)
        }

        binding.btnViewerPanelCancel.setOnClickListener {
            requestCancelNotePanel()
        }

        binding.btnViewerPanelSave.setOnClickListener {
            val mode = activePanelMode ?: return@setOnClickListener
            val trimmed = panelEditorController.exportMarkup().trim()
            val latest = repository.getDoubtById(currentItem.id)
            if (latest == null) {
                Toast.makeText(context, "Item no longer exists", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            when (mode) {
                NotePanelMode.DOUBT -> {
                    if (latest.content != trimmed && !repository.updateScreenshotDoubtNote(latest.id, trimmed)) {
                        Toast.makeText(context, repository.lastWriteError ?: "Could not save doubt note", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    currentItem = latest.copy(content = trimmed)
                    Toast.makeText(context, "Doubt note saved", Toast.LENGTH_SHORT).show()
                }
                NotePanelMode.SOLUTION -> {
                    if (latest.solutionText != trimmed && !repository.updateSolutionText(latest.id, trimmed)) {
                        Toast.makeText(context, repository.lastWriteError ?: "Could not save solution", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    currentItem = latest.copy(solutionText = trimmed)
                    Toast.makeText(context, "Solution saved", Toast.LENGTH_SHORT).show()
                }
            }
            pageItems[currentIndex] = currentItem
            syncDockDots()
            openedEmptyIntoEdit = false
            if (trimmed.isNotBlank()) {
                renderPanelViewMode(mode)
            } else {
                closeNotePanel()
            }
        }

        binding.btnViewerCropCancel.setOnClickListener {
            if (isProcessing) return@setOnClickListener
            setCropMode(false)
        }
        binding.btnViewerCropSave.setOnClickListener {
            if (isClosing || isProcessing || imageExecutor.isShutdown) return@setOnClickListener
            val targetPath = currentItem.imagePath ?: return@setOnClickListener
            if (!File(targetPath).exists()) {
                Toast.makeText(context, "Screenshot file not found", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val normRect = binding.cropOverlayView.getNormalizedCropRect()
            if (normRect == null || normRect.width() < 0.04f || normRect.height() < 0.04f) {
                Toast.makeText(context, "Adjust crop box first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val itemId = currentItem.id
            val targetIndex = currentIndex
            isProcessing = true
            binding.btnViewerCropSave.isEnabled = false
            binding.btnViewerCropCancel.isEnabled = false
            try {
                imageExecutor.execute {
                    val oldFile = File(targetPath)
                    val oldExt = oldFile.extension.lowercase()
                    val isShared = repository.isImagePathShared(targetPath)
                    val needsNewFile = isShared || (oldExt != "jpg" && oldExt != "jpeg")
                    val destFile = if (needsNewFile) {
                        val dir = oldFile.parentFile
                        if (dir != null) {
                            File(
                                dir,
                                "edit_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.jpg"
                            )
                        } else {
                            null
                        }
                    } else {
                        oldFile
                    }
                    val cropped = if (oldFile.exists() && destFile != null) {
                        cropImageFileNormalized(oldFile, destFile, normRect)
                    } else {
                        null
                    }
                    val committedFile = if (cropped != null && destFile != null && needsNewFile) {
                        if (repository.replaceImagePathIfMatches(itemId, targetPath, destFile.absolutePath)) {
                            if (!isShared && oldFile.absolutePath != destFile.absolutePath && oldFile.exists()) {
                                runCatching { oldFile.delete() }
                            }
                            destFile
                        } else {
                            runCatching { destFile.delete() }
                            null
                        }
                    } else if (cropped != null && destFile != null) {
                        destFile
                    } else {
                        if (needsNewFile && destFile != null && destFile.exists()) {
                            runCatching { destFile.delete() }
                        }
                        null
                    }
                    mainHandler.post {
                        isProcessing = false
                        val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
                        if (!dialog.isShowing || !hostAlive || isClosing) {
                            if (cropped != null && !cropped.isRecycled) cropped.recycle()
                            return@post
                        }
                        binding.btnViewerCropSave.isEnabled = true
                        binding.btnViewerCropCancel.isEnabled = true
                        if (cropped != null && committedFile != null) {
                            val newPath = committedFile.absolutePath
                            val baseItem = repository.getDoubtById(itemId) ?: pageItems[targetIndex]
                            val updatedItem = baseItem.copy(imagePath = newPath, ocrText = "")
                            pageItems[targetIndex] = updatedItem
                            if (currentIndex == targetIndex) {
                                currentItem = updatedItem
                            }
                            repository.updateOcrText(updatedItem.id, "")
                            OcrHelper.scanItemAsync(context, updatedItem.id, newPath)
                            evictCacheForPath(targetPath)
                            evictCacheForPath(newPath)
                            val newKey = cacheKeyForFile(committedFile)
                            bitmapCache.put(newKey, cropped)
                            setCropMode(false)
                            pagerAdapter.notifyItemChanged(targetIndex)
                            onImageRotated?.invoke(newPath)
                            Toast.makeText(context, "Screenshot cropped", Toast.LENGTH_SHORT).show()
                        } else {
                            if (cropped != null && !cropped.isRecycled) cropped.recycle()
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

        val hostLifecycle = (context as? ComponentActivity)?.lifecycle
        val hostObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if ((context as? Activity)?.isChangingConfigurations == true) {
                    isConfigChangeDestroying = true
                }
                try {
                    discardDialog?.dismiss()
                } catch (_: Exception) {
                }
                discardDialog = null
                quickTagLadder?.dismiss(animate = false)
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (_: Exception) {
                }
            }
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                when {
                    quickTagLadder?.handleBackPress() == true -> Unit
                    activePanelMode != null -> requestCancelNotePanel()
                    isCropMode && !isProcessing -> setCropMode(false)
                    isDockExpanded && !isProcessing -> setDockExpanded(false, true)
                    !isProcessing -> closeWithAnimation()
                }
                true
            } else {
                false
            }
        }

        dialog.setOnDismissListener {
            hostLifecycle?.removeObserver(hostObserver)
            dialog.window?.decorView?.viewTreeObserver?.let { vto ->
                if (vto.isAlive) vto.removeOnWindowFocusChangeListener(windowFocusListener)
            }
            ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot, null)
            try {
                discardDialog?.dismiss()
            } catch (_: Exception) {
            }
            discardDialog = null
            quickTagHold?.cancel()
            quickTagLadder?.dismiss(animate = false)
            cancelAutoHide()
            mainHandler.removeCallbacksAndMessages(null)
            imageExecutor.shutdownNow()
            panelHeightAnim?.cancel()
            panelHeightAnim = null
            binding.viewerChromeTop.animate().cancel()
            binding.viewerChromeBottom.animate().cancel()
            binding.viewerRoot.removeOnLayoutChangeListener(layoutChangeListener)
            MotionTokens.cancelAllSprings(binding.vViewerScrim)
            MotionTokens.cancelAllSprings(binding.viewerChromeTop)
            MotionTokens.cancelAllSprings(binding.viewerChromeBottom)
            MotionTokens.cancelAllSprings(binding.rvViewerPager)
            MotionTokens.cancelAllSprings(binding.btnViewerDockHub)
            MotionTokens.cancelAllSprings(binding.ivViewerDockHubIcon)
            MotionTokens.cancelAllSprings(binding.ivViewerDockCloseIcon)
            MotionTokens.cancelAllSprings(binding.layoutViewerEditSubChoice)
            MotionTokens.cancelAllSprings(binding.layoutViewerNotePanel)
            for (view in dockItems) {
                MotionTokens.cancelAllSprings(view)
            }
            binding.rvViewerPager.adapter = null
            panelEditorController.detach()
            bitmapCache.evictAll()
            binding.cropOverlayView.visibility = View.GONE
            if (!isConfigChangeDestroying && !notifiedUserDismiss) {
                notifiedUserDismiss = true
                onSnapshotProviderReady(null)
                onUserDismiss?.invoke()
            }
        }

        // Hero entrance morph from tapped thumbnail Rect (skipped when restoring after rotation)
        if (skipEntranceAnimation) {
            binding.vViewerScrim.alpha = 1f
            setControlsVisible(initialControlsVisible, false)
        } else if (!MotionTokens.isReducedMotion(context)) {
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
                    binding.rvViewerPager.scaleX = startScale
                    binding.rvViewerPager.scaleY = startScale
                    binding.rvViewerPager.translationX = startTx
                    binding.rvViewerPager.translationY = startTy
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_Y, 1f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.TRANSLATION_X, 0f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.TRANSLATION_Y, 0f)
                } else {
                    binding.rvViewerPager.scaleX = 0.9f
                    binding.rvViewerPager.scaleY = 0.9f
                    binding.rvViewerPager.alpha = 0f
                    MotionTokens.springFade(binding.rvViewerPager, 1f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_X, 1f)
                    MotionTokens.springTo(binding.rvViewerPager, DynamicAnimation.SCALE_Y, 1f)
                }
            }
        }

        val hostAliveBeforeShow = context !is Activity || (!context.isFinishing && !context.isDestroyed)
        if (!hostAliveBeforeShow) {
            imageExecutor.shutdownNow()
            panelEditorController.detach()
            bitmapCache.evictAll()
            return
        }
        hostLifecycle?.addObserver(hostObserver)
        dialog.show()
        applyImmersiveFullscreen()
        ViewCompat.requestApplyInsets(binding.viewerRoot)
        onSnapshotProviderReady {
            ViewerSnapshot(
                itemIds = pageItems.map { it.id },
                currentItemId = currentItem.id,
                rotationDeg = activeZoomView()?.getSnappedRotationDeg() ?: pendingRestoreRotationDeg,
                controlsVisible = areControlsVisible
            )
        }
        scheduleAutoHide()
    }

    private class PageViewHolder(
        val imageView: ZoomableImageView
    ) : RecyclerView.ViewHolder(imageView) {
        var boundKey: String? = null
    }

    private fun cropImageFileNormalized(srcFile: File, destFile: File, normRect: RectF): Bitmap? {
        val parent = destFile.parentFile ?: return null
        val tmpFile = File(parent, "${destFile.name}.tmp")
        var source: Bitmap? = null
        var cropped: Bitmap? = null
        return try {
            source = decodeSampledBitmap(srcFile, MAX_DIMENSION_PX)
                ?: decodeSampledBitmap(srcFile, FALLBACK_DIMENSION_PX)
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
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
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

    private fun rotateImageFileClockwise90(srcFile: File, destFile: File): Bitmap? {
        val parent = destFile.parentFile ?: return null
        val tmpFile = File(parent, "${destFile.name}.tmp")
        var source: Bitmap? = null
        var rotated: Bitmap? = null
        return try {
            source = decodeSampledBitmap(srcFile, MAX_DIMENSION_PX)
                ?: decodeSampledBitmap(srcFile, FALLBACK_DIMENSION_PX)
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
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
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

    private fun decodeSampledBitmap(file: File, maxDim: Int): Bitmap? =
        ImageDecodeHelper.decodeSampledBitmap(
            file = file,
            maxWidthPx = maxDim,
            maxHeightPx = maxDim,
            preferredConfig = Bitmap.Config.ARGB_8888
        )

    private const val MAX_DIMENSION_PX = 2048
    private const val FALLBACK_DIMENSION_PX = 1280
    private const val ROTATE_JPEG_QUALITY = 90
    private const val AUTO_HIDE_DELAY_MS = 2500L
    private const val CONTROLS_FADE_DURATION_MS = 250L
}
