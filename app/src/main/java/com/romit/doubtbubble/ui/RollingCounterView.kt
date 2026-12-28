package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.romit.doubtbubble.R
import kotlin.math.ceil

/**
 * Compact mechanical odometer-style rolling text counter for tabular numeric readouts
 * (multi-select count, live exam pace remaining readout, Revise mode progress).
 */
class RollingCounterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, resources.displayMetrics)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        fontFeatureSettings = "tnum"
    }

    private var currentText = ""
    private var previousText = ""
    private var rollProgress = 1f
    private var rollDirection = 1f // +1 rolls upward (new enters from bottom), -1 downward
    private var rollSpring: SpringAnimation? = null

    private val rollProp = object : FloatPropertyCompat<RollingCounterView>("rollProgress") {
        override fun getValue(view: RollingCounterView): Float = view.rollProgress * 100f
        override fun setValue(view: RollingCounterView, value: Float) {
            view.rollProgress = (value / 100f).coerceIn(0f, 1.15f)
            view.invalidate()
        }
    }

    fun setTextColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidate()
        }
    }

    fun setTextSizeSp(sp: Float) {
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        requestLayout()
        invalidate()
    }

    fun setValue(newText: String, numericHint: Int? = null, previousNumericHint: Int? = null, animate: Boolean = true) {
        if (newText == currentText) return
        val old = currentText
        previousText = old
        currentText = newText
        contentDescription = newText
        requestLayout()

        val shouldAnimate = animate && old.isNotEmpty() && !MotionTokens.isReducedMotion(context)
        if (!shouldAnimate) {
            rollSpring?.cancel()
            previousText = ""
            rollProgress = 1f
            invalidate()
            return
        }

        rollDirection = if (numericHint != null && previousNumericHint != null && numericHint < previousNumericHint) {
            -1f
        } else {
            1f
        }
        rollProgress = 0f
        val spring = rollSpring ?: SpringAnimation(this, rollProp).apply {
            this.spring = SpringForce().apply {
                stiffness = MotionTokens.SNAPPY_STIFFNESS
                dampingRatio = 0.8f
            }
            addEndListener { _, canceled, _, _ ->
                if (!canceled && previousText.isNotEmpty()) {
                    previousText = ""
                    rollProgress = 1f
                    requestLayout()
                    invalidate()
                }
            }
            rollSpring = this
        }
        spring.cancel()
        spring.animateToFinalPosition(100f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val textW = paint.measureText(currentText).coerceAtLeast(paint.measureText(previousText))
        val desiredW = ceil(textW + paddingStart + paddingEnd + 2f * density).toInt()
        val fm = paint.fontMetrics
        val desiredH = ceil((fm.descent - fm.ascent) + paddingTop + paddingBottom + 4f * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val fm = paint.fontMetrics
        val baseline = height / 2f - (fm.descent + fm.ascent) / 2f
        val travel = (fm.descent - fm.ascent) * 0.95f
        val x = paddingStart.toFloat()

        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())

        val t = rollProgress.coerceIn(0f, 1f)
        if (rollProgress < 0.99f && previousText.isNotEmpty()) {
            // Outgoing text rolls out
            paint.alpha = ((1f - t) * 255f).toInt().coerceIn(0, 255)
            val oldY = baseline - rollDirection * travel * rollProgress
            canvas.drawText(previousText, x, oldY, paint)

            // Incoming text rolls in
            paint.alpha = (t * 255f).toInt().coerceIn(0, 255)
            val newY = baseline + rollDirection * travel * (1f - rollProgress)
            canvas.drawText(currentText, x, newY, paint)
        } else {
            paint.alpha = 255
            canvas.drawText(currentText, x, baseline, paint)
        }
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        rollSpring?.cancel()
        super.onDetachedFromWindow()
    }
}
