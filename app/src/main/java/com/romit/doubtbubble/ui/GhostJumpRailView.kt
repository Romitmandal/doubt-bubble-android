package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Nearly-invisible scrubbable Ghost Quick Jump Rail sitting along the right gutter.
 * - Idle: ultra-subtle hairline capsule so the UI stays calm and uncluttered.
 * - Scrubbing: lights up gently, emits crisp CLOCK_TICK haptics per jumped item,
 *   updates a floating index bubble callback (`#01`, `#02`, `#15`, etc.), and jumps
 *   smoothly via LinearLayoutManager.scrollToPositionWithOffset.
 */
class GhostJumpRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class TargetItem(
        val adapterPosition: Int,
        val indexLabel: String
    )

    var onBubbleUpdate: ((visible: Boolean, centerYInRail: Float, label: String) -> Unit)? = null
    private var attachedRecyclerView: RecyclerView? = null
    private var targetsProvider: (() -> List<TargetItem>)? = null

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackRect = RectF()
    private val thumbRect = RectF()

    private var idleColor = 0xFFFFFFFF.toInt()
    private var activeColor = 0xFF6B9EFF.toInt()
    private var currentGlow = 0f
    private var scrollFraction = 0f
    private var isScrubbing = false
    private var lastJumpedIndex = -1
    private var glowAnim: SpringAnimation? = null

    private val glowProp = object : FloatPropertyCompat<GhostJumpRailView>("railGlow") {
        override fun getValue(view: GhostJumpRailView): Float = view.currentGlow * 100f
        override fun setValue(view: GhostJumpRailView, value: Float) {
            view.currentGlow = (value / 100f).coerceIn(0f, 1f)
            view.invalidate()
        }
    }

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (!isScrubbing) {
                syncScrollFraction(rv)
            }
        }
    }

    init {
        isClickable = true
        isFocusable = false
        isHapticFeedbackEnabled = true
        visibility = GONE
    }

    fun applyColors(mutedTrackColor: Int, accentColor: Int) {
        idleColor = mutedTrackColor
        activeColor = accentColor
        invalidate()
    }

    fun attach(
        recyclerView: RecyclerView,
        provider: () -> List<TargetItem>
    ) {
        attachedRecyclerView?.removeOnScrollListener(scrollListener)
        attachedRecyclerView = recyclerView
        targetsProvider = provider
        recyclerView.addOnScrollListener(scrollListener)
        refreshAvailability()
    }

    fun refreshAvailability(enabled: Boolean = true) {
        val count = targetsProvider?.invoke()?.size ?: 0
        val shouldShow = enabled && count >= MIN_ITEMS_FOR_RAIL
        if (!shouldShow && isScrubbing) {
            finishScrub()
        }
        visibility = if (shouldShow) VISIBLE else GONE
        if (shouldShow) {
            attachedRecyclerView?.let { syncScrollFraction(it) }
        }
    }

    private fun syncScrollFraction(rv: RecyclerView) {
        val range = (rv.computeVerticalScrollRange() - rv.computeVerticalScrollExtent()).coerceAtLeast(0)
        scrollFraction = if (range > 0) {
            (rv.computeVerticalScrollOffset().toFloat() / range.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padV = 12f * density
        val usableH = (h - padV * 2f).coerceAtLeast(24f * density)
        val centerX = w - 5f * density

        val trackW = (2f + 1f * currentGlow) * density
        trackRect.set(centerX - trackW / 2f, padV, centerX + trackW / 2f, padV + usableH)
        val trackAlpha = (22 + (currentGlow * 55f).toInt()).coerceIn(0, 120)
        trackPaint.color = ColorUtils.setAlphaComponent(idleColor, trackAlpha)
        canvas.drawRoundRect(trackRect, trackW / 2f, trackW / 2f, trackPaint)

        val thumbW = (2.8f + 1.8f * currentGlow) * density
        val thumbH = (44f + 8f * currentGlow) * density
        val maxTop = padV + (usableH - thumbH).coerceAtLeast(0f)
        val thumbTop = padV + (maxTop - padV) * scrollFraction
        thumbRect.set(centerX - thumbW / 2f, thumbTop, centerX + thumbW / 2f, thumbTop + thumbH)
        val thumbAlpha = (42 + (currentGlow * 195f).toInt()).coerceIn(0, 240)
        val thumbBaseColor = ColorUtils.blendARGB(idleColor, activeColor, currentGlow)
        thumbPaint.color = ColorUtils.setAlphaComponent(thumbBaseColor, thumbAlpha)
        canvas.drawRoundRect(thumbRect, thumbW / 2f, thumbW / 2f, thumbPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val targets = targetsProvider?.invoke().orEmpty()
        if (visibility != VISIBLE || targets.size < MIN_ITEMS_FOR_RAIL) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isScrubbing = true
                lastJumpedIndex = -1
                parent?.requestDisallowInterceptTouchEvent(true)
                animateGlowTo(1f)
                handleScrubY(event.y, targets)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isScrubbing) {
                    handleScrubY(event.y, targets)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isScrubbing) {
                    finishScrub()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleScrubY(y: Float, targets: List<TargetItem>) {
        val padV = 12f * density
        val usableH = (height - padV * 2f).coerceAtLeast(1f)
        val clampedY = y.coerceIn(padV, padV + usableH)
        val frac = ((clampedY - padV) / usableH).coerceIn(0f, 1f)
        scrollFraction = frac
        invalidate()

        val targetIdx = (frac * (targets.size - 1)).toInt().coerceIn(0, targets.lastIndex)
        val item = targets[targetIdx]
        if (targetIdx != lastJumpedIndex) {
            lastJumpedIndex = targetIdx
            performHapticFeedback(
                HapticFeedbackConstants.CLOCK_TICK,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
            )
            (attachedRecyclerView?.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(item.adapterPosition, 0)
        }
        onBubbleUpdate?.invoke(true, clampedY, item.indexLabel)
    }

    private fun finishScrub() {
        isScrubbing = false
        lastJumpedIndex = -1
        parent?.requestDisallowInterceptTouchEvent(false)
        animateGlowTo(0f)
        onBubbleUpdate?.invoke(false, 0f, "")
    }

    private fun animateGlowTo(target: Float) {
        if (MotionTokens.isReducedMotion(context)) {
            glowAnim?.cancel()
            currentGlow = target
            invalidate()
            return
        }
        val anim = glowAnim ?: MotionTokens.createFloatAnimation(
            target = this,
            property = glowProp,
            finalValue = target * 100f,
            stiffness = MotionTokens.EFFECTS_STIFFNESS,
            dampingRatio = MotionTokens.EFFECTS_DAMPING
        ).also { glowAnim = it }
        anim.animateToFinalPosition(target * 100f)
    }

    override fun onDetachedFromWindow() {
        glowAnim?.cancel()
        if (isScrubbing) {
            isScrubbing = false
            lastJumpedIndex = -1
            currentGlow = 0f
            parent?.requestDisallowInterceptTouchEvent(false)
            onBubbleUpdate?.invoke(false, 0f, "")
        }
        attachedRecyclerView?.removeOnScrollListener(scrollListener)
        super.onDetachedFromWindow()
    }

    companion object {
        const val MIN_ITEMS_FOR_RAIL = 6
    }
}
