package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.R
import com.romit.doubtbubble.model.DoubtItem
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Horizontal swipe callback restricted strictly to DoubtRow cards:
 * - Swipe RIGHT -> Toggle Solved (green sweep + check icon + haptic tick)
 * - Swipe LEFT  -> Save to Vault / Move (indigo sweep + bookmark icon + haptic tick)
 * Returns smoothly with a spatial spring instead of snapping abruptly to 0.
 */
class DoubtSwipeCallback(
    context: Context,
    private val getRowAt: (position: Int) -> DoubtAdapter.Row?,
    private val onToggleSolved: (DoubtItem) -> Unit,
    private val onSaveToVault: (DoubtItem) -> Unit,
    private val vaultActionLabel: String = "Vault",
    private val isSwipeEnabled: () -> Boolean = { true },
    private val canSwipeHolder: (RecyclerView.ViewHolder) -> Boolean = { true }
) : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {

    private val density = context.resources.displayMetrics.density
    private val dp = { v: Float -> v * density }

    private val solveBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.swipe_solve_bg)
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
    private val vaultIcon = ContextCompat.getDrawable(context, R.drawable.ic_bookmark)?.mutate()?.apply {
        setTint(Color.WHITE)
    }

    private var lastThresholdPosition = RecyclerView.NO_POSITION
    private var lastThresholdCrossed = false
    private val pendingSwipeActions = WeakHashMap<View, () -> Unit>()
    private val pendingResetRunnables = WeakHashMap<View, Runnable>()

    override fun getSwipeDirs(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder
    ): Int {
        if (!isSwipeEnabled() || !canSwipeHolder(viewHolder)) return 0
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return 0
        return if (getRowAt(pos) is DoubtAdapter.Row.DoubtRow) {
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
        } else {
            0
        }
    }

    override fun onMove(
        recyclerView: RecyclerView,
        viewHolder: RecyclerView.ViewHolder,
        target: RecyclerView.ViewHolder
    ): Boolean = false

    override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float = SWIPE_THRESHOLD

    override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return
        val row = getRowAt(pos) as? DoubtAdapter.Row.DoubtRow ?: return
        lastThresholdPosition = RecyclerView.NO_POSITION
        lastThresholdCrossed = false

        val itemView = viewHolder.itemView
        val adapter = viewHolder.bindingAdapter
        // Flush any prior unfinished swipe action on this same card before replacing it.
        pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
        pendingSwipeActions.remove(itemView)?.invoke()

        var dispatched = false
        val dispatchAction = {
            if (!dispatched) {
                dispatched = true
                pendingSwipeActions.remove(itemView)
                when (direction) {
                    ItemTouchHelper.RIGHT -> onToggleSolved(row.doubt)
                    ItemTouchHelper.LEFT -> onSaveToVault(row.doubt)
                }
            }
        }
        var finished = false
        val finishAndReset = {
            if (!finished) {
                finished = true
                pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
                MotionTokens.cancelViewSprings(itemView, DynamicAnimation.TRANSLATION_X)
                itemView.translationX = 0f
                itemView.translationY = 0f
                itemView.scaleX = 1f
                itemView.scaleY = 1f
                itemView.isEnabled = true
                itemView.isClickable = true
                val curPos = viewHolder.bindingAdapterPosition
                if (curPos != RecyclerView.NO_POSITION) {
                    adapter?.notifyItemChanged(curPos)
                }
                dispatchAction()
            }
        }

        // Smoothly spring the card back to 0 before notifying adapter reset so there is no snap/flicker.
        // Guard against canceled return springs (e.g. fast re-swipe or DiffUtil rebind) with a timeout
        // runnable so the card translation and touch state NEVER freeze.
        pendingSwipeActions[itemView] = dispatchAction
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

        val itemView = viewHolder.itemView
        if (isCurrentlyActive) {
            MotionTokens.cancelViewSprings(itemView, DynamicAnimation.TRANSLATION_X)
            pendingSwipeActions.remove(itemView)?.let { pending ->
                itemView.post { pending() }
            }
        }
        val maxSwipe = itemView.width * MAX_SWIPE_FRACTION
        val clampedDx = dX.coerceIn(-maxSwipe, maxSwipe)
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

        val radius = dp(16f)
        val insetBottom = dp(13f)
        val insetStart = dp(4f)
        val insetEnd = dp(4f)
        val progress = (abs(clampedDx) / dp(84f)).coerceIn(0f, 1f)
        val iconScale = if (crossed) 1.15f else 0.72f + 0.28f * progress
        val iconSize = (dp(22f) * iconScale).toInt()
        val cy = itemView.top + (itemView.height - insetBottom) / 2f

        if (clampedDx > 1f) {
            bgRect.set(
                itemView.left + insetStart,
                itemView.top.toFloat(),
                itemView.right - insetEnd,
                itemView.bottom - insetBottom
            )
            solveBgPaint.alpha = (progress * 255).toInt()
            c.drawRoundRect(bgRect, radius, radius, solveBgPaint)

            val iconLeft = (itemView.left + insetStart + dp(18f)).toInt()
            val iconTop = (cy - iconSize / 2f).toInt()
            checkIcon?.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            checkIcon?.alpha = (progress * 255).toInt()
            checkIcon?.draw(c)

            val row = if (pos != RecyclerView.NO_POSITION) getRowAt(pos) as? DoubtAdapter.Row.DoubtRow else null
            val text = if (row?.doubt?.isEffectivelySolved == true) "Unsolved" else "Solved"
            labelPaint.alpha = (progress * 255).toInt()
            labelPaint.textAlign = Paint.Align.LEFT
            val textY = cy - (labelPaint.descent() + labelPaint.ascent()) / 2f
            c.drawText(text, iconLeft + iconSize + dp(8f), textY, labelPaint)
        } else if (clampedDx < -1f) {
            bgRect.set(
                itemView.left + insetStart,
                itemView.top.toFloat(),
                itemView.right - insetEnd,
                itemView.bottom - insetBottom
            )
            vaultBgPaint.alpha = (progress * 255).toInt()
            c.drawRoundRect(bgRect, radius, radius, vaultBgPaint)

            val iconRight = (itemView.right - insetEnd - dp(18f)).toInt()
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
        MotionTokens.cancelViewSprings(view, DynamicAnimation.TRANSLATION_X)
    }

    fun flushPendingForView(view: View) {
        pendingResetRunnables.remove(view)?.let { view.removeCallbacks(it) }
        MotionTokens.cancelViewSprings(view, DynamicAnimation.TRANSLATION_X)
        view.translationX = 0f
        view.translationY = 0f
        pendingSwipeActions.remove(view)?.let { pending ->
            view.post { pending() }
        }
    }

    override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
        super.clearView(recyclerView, viewHolder)
        val itemView = viewHolder.itemView
        pendingResetRunnables.remove(itemView)?.let { itemView.removeCallbacks(it) }
        itemView.translationX = 0f
        itemView.translationY = 0f
        itemView.scaleX = 1f
        itemView.scaleY = 1f
        itemView.isEnabled = true
        itemView.isClickable = true
        val pos = viewHolder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) {
            flushPendingForView(itemView)
        }
        val row = if (pos != RecyclerView.NO_POSITION) getRowAt(pos) as? DoubtAdapter.Row.DoubtRow else null
        itemView.alpha = if (row?.doubt?.isEffectivelySolved == true) 0.78f else 1.0f
        lastThresholdPosition = RecyclerView.NO_POSITION
        lastThresholdCrossed = false
    }

    companion object {
        private const val SWIPE_THRESHOLD = 0.28f
        private const val MAX_SWIPE_FRACTION = 0.42f
        private const val SWIPE_RESET_TIMEOUT_MS = 260L
    }
}
