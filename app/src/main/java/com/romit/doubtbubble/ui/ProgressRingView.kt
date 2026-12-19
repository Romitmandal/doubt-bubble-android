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
 * Uses spatial SpringAnimation for arc sweep and critically-damped effects spring
 * when transitioning to the success tint at 100%.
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

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.divider_subtle)
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.primary)
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 10.5f * resources.displayMetrics.scaledDensity
    }

    private var accentColor: Int = ContextCompat.getColor(context, R.color.primary)
    private val successColor: Int = ContextCompat.getColor(context, R.color.success)

    private var solvedCount = 0
    private var totalCount = 0
    private var animatedFraction = 0f
    private var successBlend = 0f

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

    fun setProgress(solved: Int, total: Int, animate: Boolean = true) {
        val safeTotal = total.coerceAtLeast(0)
        val safeSolved = solved.coerceIn(0, safeTotal)
        solvedCount = safeSolved
        totalCount = safeTotal

        val targetFraction = if (safeTotal > 0) safeSolved.toFloat() / safeTotal.toFloat() else 0f
        val targetBlend = if (safeTotal > 0 && safeSolved >= safeTotal) 1f else 0f

        if (!animate || MotionTokens.isReducedMotion(context)) {
            progressSpring?.cancel()
            colorSpring?.cancel()
            animatedFraction = targetFraction
            successBlend = targetBlend
            invalidate()
            return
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
        textPaint.color = if (successBlend > 0.5f) {
            successColor
        } else {
            ContextCompat.getColor(context, R.color.text_primary)
        }
        val textY = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, width / 2f, textY, textPaint)
    }
}
