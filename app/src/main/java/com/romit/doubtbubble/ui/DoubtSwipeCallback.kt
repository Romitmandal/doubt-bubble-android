package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.model.DoubtItem
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Horizontal swipe callback restricted strictly to DoubtRow cards:
 * - Swipe RIGHT -> Toggle Solved ("Mark solved" green sweep + check icon, or "Mark unsolved" muted sweep + close icon + haptic tick)
 * - Swipe LEFT  -> Save to Vault / Move (indigo sweep + bookmark icon + haptic tick)
 * Enforces strict horizontal gesture locking so vertical scrolling never triggers swipe,
 * triggers strictly once per completed drag past threshold, and resets cleanly on release.
 */
class DoubtSwipeCallback(
    context: Context,
    private val getRowAt: (position: Int) -> DoubtAdapter.Row?,
    private val onToggleSolved: (DoubtItem, targetSolved: Boolean) -> Unit,
    private val onSaveToVault: (DoubtItem) -> Unit,
    private val vaultActionLabel: String = "Vault",
    private val isSwipeEnabled: () -> Boolean = { true },
    private val canSwipeHolder: (RecyclerView.ViewHolder) -> Boolean = { true }
) : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {

    private data class SwipeKey(val itemId: String, val isSolved: Boolean)

    private val density = context.resources.displayMetrics.density
    private val dp = { v: Float -> v * density }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val solveBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.swipe_solve_bg)
    }
    private val unsolveBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val palette = AppThemeManager.palette(context)
        color = when {
            !palette.isDark -> Color.parseColor("#8A4A17")
            palette.baseTheme == SessionPrefs.BaseTheme.WARM_DARK -> Color.parseColor("#5C4430")
            else -> Color.parseColor("#475569")
        }
    }
    private val vaultBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.swipe_vault_bg)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 12f * context.resources.displayMetrics.scaledDensity
    }
    private val bgRect = RectF()
    private val checkIcon = ContextCompat.getDrawable(context, R.drawable.ic_check)?.mutate()?.apply {
        setTint(Color.WHITE)
    }
    private val unsolveIcon = ContextCompat.getDrawable(context, R.drawable.ic_close)?.mutate()?.apply {
        setTint(Color.WHITE)
    }
    private val vaultIcon = ContextCompat.getDrawable(context, R.drawable.ic_bookmark)?.mutate()?.apply {
        setTint(Color.WHITE)
    }

    private var lastThresholdPosition = RecyclerView.NO_POSITION
    private var lastThresholdCrossed = false
    private var attachedRecyclerView: RecyclerView? = null
    private val pendingSwipeActions = WeakHashMap<View, () -> Unit>()
    private val pendingResetRunnables = WeakHashMap<View, Runnable>()
    private val suppressedDrawViews = WeakHashMap<View, Boolean>()
    private val resettingViews = WeakHashMap<View, Boolean>()
    private val activeSwipeKeys = WeakHashMap<View, SwipeKey>()

    // Strict horizontal vs vertical gesture lock evaluated BEFORE ItemTouchHelper intercepts.
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var gestureLock = LOCK_UNDECIDED
    private var swipedInCurrentGesture = false
    private var lastDispatchedKeyForGesture: SwipeKey? = null

    /**
     * Register on the RecyclerView BEFORE attaching ItemTouchHelper so vertical drags and
     * diagonal scrolls lock to LOCK_VERTICAL before ItemTouchHelper queries getSwipeDirs().
     */
    val gestureGateListener: RecyclerView.OnItemTouchListener = object : RecyclerView.OnItemTouchListener {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = e.getPointerId(0)
                    downX = e.x
                    downY = e.y
                    gestureLock = LOCK_UNDECIDED
                    swipedInCurrentGesture = false
                    lastDispatchedKeyForGesture = null
                    lastThresholdPosition = RecyclerView.NO_POSITION
                    lastThresholdCrossed = false
                    // Clear stale suppressed state for the touched card once it is at rest so a
                    // fresh deliberate swipe works cleanly without replaying the old action.
                    rv.findChildViewUnder(e.x, e.y)?.let { child ->
                        if (resettingViews[child] != true && abs(child.translationX) <= 1f) {
                            suppressedDrawViews.remove(child)
                            activeSwipeKeys.remove(child)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (e.pointerCount > 1 && gestureLock == LOCK_UNDECIDED) {
                        gestureLock = LOCK_VERTICAL
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureLock == LOCK_UNDECIDED && activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        val idx = e.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val absDx = abs(e.getX(idx) - downX)
                            val absDy = abs(e.getY(idx) - downY)
                            if (absDx > touchSlop && absDx > absDy * HORIZONTAL_BIAS_RATIO) {
                                gestureLock = LOCK_HORIZONTAL
                            } else if (absDy > touchSlop) {
                                gestureLock = LOCK_VERTICAL
                            }
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = e.actionIndex
                    if (e.getPointerId(upIdx) == activePointerId) {
                        val nextIdx = if (upIdx == 0) 1 else 0
                        if (nextIdx < e.pointerCount) {
                            activePointerId = e.getPointerId(nextIdx)
                            downX = e.getX(nextIdx)
                            downY = e.getY(nextIdx)
                        } else {
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    gestureLock = LOCK_UNDECIDED
                    swipedInCurrentGesture = false
                    lastDispatchedKeyForGesture = null
                }
            }
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit

        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
    }

    override fun getSwipeDirs(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder
    ): Int {
        if (!isSwipeEnabled() || !canSwipeHolder(viewHolder)) return 0
        if (swipedInCurrentGesture || gestureLock != LOCK_HORIZONTAL) return 0
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return 0
        val row = getRowAt(pos) as? DoubtAdapter.Row.DoubtRow ?: return 0
        val key = SwipeKey(row.doubt.id, row.doubt.isEffectivelySolved)
        if (key == lastDispatchedKeyForGesture) return 0
        if (suppressedDrawViews[viewHolder.itemView] == true || resettingViews[viewHolder.itemView] == true) {
            return 0
        }
        return ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
    }

    override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean = false

    override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float = SWIPE_THRESHOLD

    override fun getSwipeEscapeVelocity(defaultValue: Float): Float =
        defaultValue * SWIPE_ESCAPE_VELOCITY_MULTIPLIER

    override fun getSwipeVelocityThreshold(defaultValue: Float): Float =
        defaultValue * SWIPE_VELOCITY_THRESHOLD_MULTIPLIER

    override fun getAnimationDuration(
        recyclerView: RecyclerView,
        animationType: Int,
        animateDx: Float,
        animateDy: Float
    ): Long {
        // Hand control straight to onSwiped() for non-dismissing card actions so ItemTouchHelper
        // never stalls the card displaced at maxSwipe showing the action background.
        if (animationType == ItemTouchHelper.ANIMATION_TYPE_SWIPE_SUCCESS) {
            return 1L
        }
        return super.getAnimationDuration(recyclerView, animationType, animateDx, animateDy)
    }

    private fun resetViewVisualState(itemView: View, viewHolder: RecyclerView.ViewHolder?) {
        itemView.animate().cancel()
        MotionTokens.cancelViewSprings(
            itemView,
            DynamicAnimation.TRANSLATION_X,
            DynamicAnimation.TRANSLATION_Y,
            DynamicAnimation.SCALE_X,
            DynamicAnimation.SCALE_Y,
            DynamicAnimation.ALPHA
        )
        itemView.translationX = 0f
        itemView.translationY = 0f
        itemView.scaleX = 1f
        itemView.scaleY = 1f
        itemView.isEnabled = true
        itemView.isClickable = true
        val pos = viewHolder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
        val row = if (pos != RecyclerView.NO_POSITION) getRowAt(pos) as? DoubtAdapter.Row.DoubtRow else null
        itemView.alpha = when {
            row?.doubt?.isEffectivelySolved == true && row.isSelected -> 0.94f
            row?.doubt?.isEffectivelySolved == true -> 0.78f
            else -> 1.0f
        }
    }

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return
        val row = getRowAt(pos) as? DoubtAdapter.Row.DoubtRow ?: return
        val doubt = row.doubt
        val key = SwipeKey(doubt.id, doubt.isEffectivelySolved)
        if (swipedInCurrentGesture || key == lastDispatchedKeyForGesture) {
            resetViewVisualState(viewHolder.itemView, viewHolder)
            return
        }
        swipedInCurrentGesture = true
        lastDispatchedKeyForGesture = key
        lastThresholdPosition = RecyclerView.NO_POSITION
        lastThresholdCrossed = false

        val itemView = viewHolder.itemView
        activeSwipeKeys[itemView] = key
        // Flush any prior unfinished swipe action and cancel competing animations before starting reset.
        pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
        itemView.animate().cancel()
        MotionTokens.cancelViewSprings(
            itemView,
            DynamicAnimation.TRANSLATION_X,
            DynamicAnimation.TRANSLATION_Y,
            DynamicAnimation.SCALE_X,
            DynamicAnimation.SCALE_Y
        )
        pendingSwipeActions.remove(itemView)?.invoke()

        // Suppress stale ItemTouchHelper RecoverAnimation redraws immediately so the green/indigo
        // background and clamped dX never stay stuck after a right or left swipe.
        suppressedDrawViews[itemView] = true
        resettingViews[itemView] = true
        attachedRecyclerView?.invalidate()

        val targetSolved = !doubt.isEffectivelySolved
        var dispatched = false
        val dispatchAction = {
            if (!dispatched) {
                dispatched = true
                pendingSwipeActions.remove(itemView)
                when (direction) {
                    ItemTouchHelper.RIGHT -> onToggleSolved(doubt, targetSolved)
                    ItemTouchHelper.LEFT -> onSaveToVault(doubt)
                }
            }
        }
        // Dispatch strictly once immediately so clearView(), rapid re-swipes, or external refreshes
        // can never drop or replay the action.
        dispatchAction()

        var finished = false
        val finishAndReset = {
            if (!finished) {
                finished = true
                pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
                resettingViews.remove(itemView)
                activeSwipeKeys.remove(itemView)
                resetViewVisualState(itemView, viewHolder)
                itemView.invalidate()
                attachedRecyclerView?.invalidate()
            }
        }

        // Smoothly spring the card back to 0 without drawing a stuck background underneath.
        // Guard against canceled return springs (e.g. fast re-swipe or DiffUtil rebind) with a timeout
        // runnable so the card translation and touch state NEVER freeze.
        val fallbackReset = Runnable { finishAndReset() }
        pendingResetRunnables[itemView] = fallbackReset
        itemView.postDelayed(fallbackReset, SWIPE_RESET_TIMEOUT_MS)
        val anim = MotionTokens.springTo(
            view = itemView,
            property = DynamicAnimation.TRANSLATION_X,
            finalValue = 0f,
            stiffness = MotionTokens.SNAPPY_STIFFNESS,
            dampingRatio = MotionTokens.SPATIAL_DAMPING
        ) {
            finishAndReset()
        }
        if (anim == null) {
            finishAndReset()
        }
    }

    override fun onChildDraw(
        c: Canvas,
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        dX: Float,
        dY: Float,
        actionState: Int,
        isCurrentlyActive: Boolean
    ) {
        if (actionState != ItemTouchHelper.ACTION_STATE_SWIPE) {
            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            return
        }

        attachedRecyclerView = recyclerView
        val itemView = viewHolder.itemView
        if (swipedInCurrentGesture || suppressedDrawViews[itemView] == true) {
            // Block stale ItemTouchHelper RecoverAnimation redraws and prevent the card from
            // snapping back to old dX during or immediately after a completed swipe.
            if (resettingViews[itemView] != true) {
                resetViewVisualState(itemView, viewHolder)
            }
            return
        }
        if (isCurrentlyActive) {
            if (gestureLock != LOCK_HORIZONTAL) {
                resetViewVisualState(itemView, viewHolder)
                return
            }
            pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
            resettingViews.remove(itemView)
            itemView.animate().cancel()
            MotionTokens.cancelViewSprings(
                itemView,
                DynamicAnimation.TRANSLATION_X,
                DynamicAnimation.TRANSLATION_Y
            )
            pendingSwipeActions.remove(itemView)?.let { pending ->
                itemView.post { pending() }
            }
        }
        if (itemView.width <= 0) {
            if (!isCurrentlyActive) resetViewVisualState(itemView, viewHolder)
            return
        }
        val maxSwipe = itemView.width * MAX_SWIPE_FRACTION
        val clampedDx = dX.coerceIn(-maxSwipe, maxSwipe)
        if (abs(clampedDx) <= 1f) {
            if (!isCurrentlyActive) {
                resetViewVisualState(itemView, viewHolder)
            } else {
                itemView.translationX = 0f
                itemView.translationY = 0f
            }
            return
        }
        val thresholdPx = itemView.width * SWIPE_THRESHOLD
        val crossed = abs(dX) >= thresholdPx
        val pos = viewHolder.bindingAdapterPosition

        if (isCurrentlyActive && pos != RecyclerView.NO_POSITION) {
            if (pos != lastThresholdPosition || crossed != lastThresholdCrossed) {
                if (crossed) {
                    val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        HapticFeedbackConstants.CLOCK_TICK
                    } else {
                        HapticFeedbackConstants.VIRTUAL_KEY
                    }
                    itemView.performHapticFeedback(haptic)
                }
                lastThresholdPosition = pos
                lastThresholdCrossed = crossed
            }
        }

        // Match the swipe background strictly to the MaterialCardView's exact layout bounds
        // (margins are outside left/top/right/bottom) and exact corner radius so no sharp
        // edges peek out behind the sliding card.
        val radius = (itemView as? MaterialCardView)?.radius
            ?: itemView.resources.getDimension(R.dimen.radius_lg)
        bgRect.set(
            itemView.left.toFloat(),
            itemView.top.toFloat(),
            itemView.right.toFloat(),
            itemView.bottom.toFloat()
        )
        val progress = (abs(clampedDx) / dp(84f)).coerceIn(0f, 1f)
        val iconScale = if (crossed) 1.15f else 0.72f + 0.28f * progress
        val iconSize = (dp(22f) * iconScale).toInt()
        val cy = itemView.top + itemView.height / 2f

        if (clampedDx > 1f) {
            val row = if (pos != RecyclerView.NO_POSITION) getRowAt(pos) as? DoubtAdapter.Row.DoubtRow else null
            val isSolved = row?.doubt?.isEffectivelySolved == true
            val bgPaint = if (isSolved) unsolveBgPaint else solveBgPaint
            val icon = if (isSolved) unsolveIcon else checkIcon
            val text = if (isSolved) "Mark unsolved" else "Mark solved"

            bgPaint.alpha = (progress * 255).toInt()
            c.drawRoundRect(bgRect, radius, radius, bgPaint)

            val iconLeft = (itemView.left + dp(16f)).toInt()
            val iconTop = (cy - iconSize / 2f).toInt()
            icon?.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            icon?.alpha = (progress * 255).toInt()
            icon?.draw(c)

            labelPaint.alpha = (progress * 255).toInt()
            labelPaint.textAlign = Paint.Align.LEFT
            val textY = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
            c.drawText(text, iconLeft + iconSize + dp(6f), textY, labelPaint)
        } else if (clampedDx < -1f) {
            vaultBgPaint.alpha = (progress * 255).toInt()
            c.drawRoundRect(bgRect, radius, radius, vaultBgPaint)

            val iconRight = (itemView.right - dp(18f)).toInt()
            val iconLeft = iconRight - iconSize
            val iconTop = (cy - iconSize / 2f).toInt()
            vaultIcon?.setBounds(iconLeft, iconTop, iconRight, iconTop + iconSize)
            vaultIcon?.alpha = (progress * 255).toInt()
            vaultIcon?.draw(c)

            labelPaint.alpha = (progress * 255).toInt()
            labelPaint.textAlign = Paint.Align.RIGHT
            val textY = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
            c.drawText(vaultActionLabel, iconLeft - dp(8f), textY, labelPaint)
        }

        itemView.translationX = clampedDx
    }

    fun clearPendingForView(view: View) {
        pendingResetRunnables.remove(view)?.let { view.removeCallbacks(it) }
        pendingSwipeActions.remove(view)
        resettingViews.remove(view)
        suppressedDrawViews.remove(view)
        activeSwipeKeys.remove(view)
        view.animate().cancel()
        MotionTokens.cancelViewSprings(
            view,
            DynamicAnimation.TRANSLATION_X,
            DynamicAnimation.TRANSLATION_Y,
            DynamicAnimation.SCALE_X,
            DynamicAnimation.SCALE_Y,
            DynamicAnimation.ALPHA
        )
    }

    fun flushPendingForView(view: View) {
        pendingResetRunnables.remove(view)?.let { view.removeCallbacks(it) }
        resettingViews.remove(view)
        suppressedDrawViews.remove(view)
        activeSwipeKeys.remove(view)
        view.animate().cancel()
        MotionTokens.cancelViewSprings(
            view,
            DynamicAnimation.TRANSLATION_X,
            DynamicAnimation.TRANSLATION_Y,
            DynamicAnimation.SCALE_X,
            DynamicAnimation.SCALE_Y,
            DynamicAnimation.ALPHA
        )
        view.translationX = 0f
        view.translationY = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 1f
        view.isEnabled = true
        view.isClickable = true
        pendingSwipeActions.remove(view)?.let { pending ->
            view.post { pending() }
        }
    }

    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
        super.clearView(recyclerView, viewHolder)
        attachedRecyclerView = recyclerView
        val itemView = viewHolder.itemView
        pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
        resettingViews.remove(itemView)
        suppressedDrawViews.remove(itemView)
        activeSwipeKeys.remove(itemView)
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) {
            flushPendingForView(itemView)
        }
        resetViewVisualState(itemView, viewHolder)
        recyclerView.invalidate()
        lastThresholdPosition = RecyclerView.NO_POSITION
        lastThresholdCrossed = false
    }

    companion object {
        private const val LOCK_UNDECIDED = 0
        private const val LOCK_HORIZONTAL = 1
        private const val LOCK_VERTICAL = 2
        private const val HORIZONTAL_BIAS_RATIO = 1.5f
        private const val SWIPE_THRESHOLD = 0.38f
        private const val SWIPE_ESCAPE_VELOCITY_MULTIPLIER = 4.5f
        private const val SWIPE_VELOCITY_THRESHOLD_MULTIPLIER = 1.6f
        private const val MAX_SWIPE_FRACTION = 0.48f
        private const val SWIPE_RESET_TIMEOUT_MS = 240L
    }
}
