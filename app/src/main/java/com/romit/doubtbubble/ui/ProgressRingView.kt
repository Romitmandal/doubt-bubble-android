package com.romit.doubtbubble.ui

import android.animation.ArgbEvaluator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.romit.doubtbubble.R

/**
 * Pure Canvas circular progress ring displaying solved/total progress for Vault cards.
 * - Caches theme colors in init (no resource lookups in onDraw).
 * - Auto-fits label text inside the inner ring diameter across counts & font scales.
 * - Tracks bound animateKey so recycled ViewHolders jump cleanly when switching folders.
 */
class ProgressRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val strokePx = 3.5f * density
    private val arcBounds = RectF()
    private val argbEvaluator = ArgbEvaluator()

    private val initialPalette = AppThemeManager.palette(context)
    private var textPrimaryColor: Int = initialPalette.textPrimary
    private var successColor: Int = initialPalette.success
    private var accentColor: Int = initialPalette.primary

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = initialPalette.divider
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textPrimaryColor
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 10.5f * density
    }

    private var boundKey: String? = null
    private var solvedCount = 0
    private var totalCount = 0
    private var animatedFraction = 0f
    private var successBlend = 0f
    var onCompleted100: ((View) -> Unit)? = null

    private var progressSpring: SpringAnimation? = null
    private var colorSpring: SpringAnimation? = null

    private val fractionProp = object : FloatPropertyCompat<ProgressRingView>("fraction") {
        override fun getValue(view: ProgressRingView): Float = view.animatedFraction * 100f
        override fun setValue(view: ProgressRingView, value: Float) {
            view.animatedFraction = (value / 100f).coerceIn(0f, 1f)
            view.invalidate()
        }
    }

    private val blendProp = object : FloatPropertyCompat<ProgressRingView>("successBlend") {
        override fun getValue(view: ProgressRingView): Float = view.successBlend * 100f
        override fun setValue(view: ProgressRingView, value: Float) {
            view.successBlend = (value / 100f).coerceIn(0f, 1f)
            view.invalidate()
        }
    }

    fun setAccentColor(color: Int) {
        accentColor = color
        invalidate()
    }

    fun setRingColors(
        accent: Int,
        track: Int,
        text: Int,
        success: Int
    ) {
        accentColor = accent
        trackPaint.color = track
        textPrimaryColor = text
        successColor = success
        invalidate()
    }

    fun setProgress(
        solved: Int,
        total: Int,
        animate: Boolean = true,
        animateKey: String? = null,
        animateFromFraction: Float? = null,
        forceCompleteCelebration: Boolean = false
    ) {
        val safeTotal = total.coerceAtLeast(0)
        val safeSolved = solved.coerceIn(0, safeTotal)
        val isSameItem = animateKey != null && animateKey == boundKey
        val wasComplete = totalCount > 0 && solvedCount >= totalCount
        val willBeComplete = safeTotal > 0 && safeSolved >= safeTotal
        val shouldAnimate = animate && (animateKey == null || isSameItem || animateFromFraction != null) &&
            !MotionTokens.isReducedMotion(context)
        boundKey = animateKey

        solvedCount = safeSolved
        totalCount = safeTotal

        if (willBeComplete && ((isSameItem && !wasComplete) || forceCompleteCelebration)) {
            post {
                if (isAttachedToWindow) {
                    onCompleted100?.invoke(this)
                }
            }
        }

        val targetFraction = if (safeTotal > 0) safeSolved.toFloat() / safeTotal.toFloat() else 0f
        val targetBlend = if (safeTotal > 0 && safeSolved >= safeTotal) 1f else 0f

        if (!shouldAnimate) {
            progressSpring?.cancel()
            colorSpring?.cancel()
            animatedFraction = targetFraction
            successBlend = targetBlend
            invalidate()
            return
        }

        if (animateFromFraction != null) {
            progressSpring?.cancel()
            colorSpring?.cancel()
            animatedFraction = animateFromFraction.coerceIn(0f, 1f)
            successBlend = if (animatedFraction >= 1f) 1f else 0f
            invalidate()
        }

        val pSpring = progressSpring ?: SpringAnimation(this, fractionProp).apply {
            spring = SpringForce().apply {
                stiffness = MotionTokens.SPATIAL_STIFFNESS
                dampingRatio = MotionTokens.SPATIAL_DAMPING
            }
            progressSpring = this
        }
        pSpring.animateToFinalPosition(targetFraction * 100f)

        val cSpring = colorSpring ?: SpringAnimation(this, blendProp).apply {
            spring = SpringForce().apply {
                stiffness = MotionTokens.EFFECTS_STIFFNESS
                dampingRatio = MotionTokens.EFFECTS_DAMPING
            }
            colorSpring = this
        }
        cSpring.animateToFinalPosition(targetBlend * 100f)
    }

    override fun onDetachedFromWindow() {
        progressSpring?.cancel()
        colorSpring?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultPx = (42f * density).toInt()
        val w = resolveSize(defaultPx, widthMeasureSpec)
        val h = resolveSize(defaultPx, heightMeasureSpec)
        val size = minOf(w, h)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = strokePx * 0.5f + 2f * density
        arcBounds.set(pad, pad, width - pad, height - pad)

        canvas.drawOval(arcBounds, trackPaint)

        val blended = argbEvaluator.evaluate(successBlend, accentColor, successColor) as Int
        progressPaint.color = blended
        val sweep = animatedFraction * 360f
        if (sweep > 0.5f) {
            canvas.drawArc(arcBounds, -90f, sweep, false, progressPaint)
        }

        val label = if (totalCount == 0) "0" else "$solvedCount/$totalCount"
        val maxTextWidth = (width - (strokePx * 2f) - 10f * density).coerceAtLeast(10f * density)
        val baseSize = 10.5f * density
        textPaint.textSize = baseSize
        val measured = textPaint.measureText(label)
        if (measured > maxTextWidth && measured > 0f) {
            textPaint.textSize = (baseSize * (maxTextWidth / measured)).coerceAtLeast(7f * density)
        }
        textPaint.color = if (successBlend > 0.5f) successColor else textPrimaryColor
        val textY = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, width / 2f, textY, textPaint)
    }
}
