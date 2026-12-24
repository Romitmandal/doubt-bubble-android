package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import kotlin.math.abs

/**
 * Interactive 3D tilt & specular sheen flashcard stack view for Vault Revise Mode.
 * Drag horizontally:
 * - Right -> "Got It!" (green glow tint)
 * - Left  -> "Still Stuck" (amber glow tint)
 * Includes diagonal Canvas specular glare reflecting drag direction and spring launch/rebound.
 */
class ReviseCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onSwipeGotIt: (() -> Unit)? = null
    var onSwipeStuck: (() -> Unit)? = null
    var swipeEnabled: Boolean = true

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val cornerRadius = 16f * density

    private val clipPath = Path()
    private val boundsRect = RectF()
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedSheenShader: LinearGradient? = null
    private val sheenMatrix = Matrix()
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        isFakeBoldText = true
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var isDragging = false
    private var crossedThreshold = false
    private var isAnimatingOut = false
    private var velocityTracker: VelocityTracker? = null

    init {
        cameraDistance = 16000f * density
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(boundsRect, cornerRadius, cornerRadius, Path.Direction.CW)
        if (w > 0 && h > 0) {
            val band = w * 0.28f
            val center = w * 0.5f
            cachedSheenShader = LinearGradient(
                center - band, 0f,
                center + band * 0.8f, h * 0.65f,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb(60, 255, 255, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            sheenPaint.shader = cachedSheenShader
        } else {
            cachedSheenShader = null
            sheenPaint.shader = null
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeEnabled || isAnimatingOut) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                isDragging = false
                crossedThreshold = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                    isDragging = true
                    MotionTokens.cancelAllSprings(this)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!swipeEnabled || isAnimatingOut) return super.onTouchEvent(event)
        velocityTracker?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                MotionTokens.cancelAllSprings(this)
                downRawX = event.rawX
                downRawY = event.rawY
                isDragging = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                applyDragTransform(dx)
                val threshold = width * 0.28f
                val crossed = abs(dx) >= threshold
                if (crossed && !crossedThreshold) {
                    crossedThreshold = true
                    val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        HapticFeedbackConstants.CLOCK_TICK
                    } else {
                        HapticFeedbackConstants.VIRTUAL_KEY
                    }
                    performHapticFeedback(haptic)
                } else if (!crossed) {
                    crossedThreshold = false
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val dx = event.rawX - downRawX
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false

                val threshold = width * 0.28f
                val flingThreshold = 1100f * density
                when {
                    dx > threshold || (dx > width * 0.12f && vx > flingThreshold) -> {
                        launchOut(toRight = true)
                    }
                    dx < -threshold || (dx < -width * 0.12f && vx < -flingThreshold) -> {
                        launchOut(toRight = false)
                    }
                    else -> resetPosition(animated = true)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false
                crossedThreshold = false
                resetPosition(animated = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun launchOut(toRight: Boolean) {
        if (isAnimatingOut) return
        isAnimatingOut = true
        val callback = if (toRight) onSwipeGotIt else onSwipeStuck
        if (MotionTokens.isReducedMotion(context)) {
            isAnimatingOut = false
            resetPosition(animated = false)
            callback?.invoke()
            return
        }
        val targetX = (if (toRight) 1f else -1f) * (width.coerceAtLeast(320) * 1.35f)
        val targetRot = if (toRight) 12f else -12f
        val targetRotY = if (toRight) 14f else -14f
        MotionTokens.springTo(this, DynamicAnimation.ROTATION, targetRot, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
        MotionTokens.springTo(this, DynamicAnimation.ROTATION_Y, targetRotY, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
        MotionTokens.springFade(this, 0.15f)
        MotionTokens.springTo(
            this,
            DynamicAnimation.TRANSLATION_X,
            targetX,
            MotionTokens.SNAPPY_STIFFNESS,
            0.9f
        ) {
            isAnimatingOut = false
            callback?.invoke()
        }
    }

    fun resetPosition(animated: Boolean) {
        if (!animated || MotionTokens.isReducedMotion(context)) {
            MotionTokens.cancelAllSprings(this)
            translationX = 0f
            translationY = 0f
            rotation = 0f
            rotationY = 0f
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            invalidate()
            return
        }
        MotionTokens.springTo(this, DynamicAnimation.TRANSLATION_X, 0f)
        MotionTokens.springTo(this, DynamicAnimation.ROTATION, 0f)
        MotionTokens.springTo(this, DynamicAnimation.ROTATION_Y, 0f)
        MotionTokens.springFade(this, 1f)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        MotionTokens.cancelAllSprings(this)
        isAnimatingOut = false
        isDragging = false
        crossedThreshold = false
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    fun animateEntrance() {
        if (MotionTokens.isReducedMotion(context)) {
            resetPosition(animated = false)
            return
        }
        translationX = 0f
        rotation = 0f
        rotationY = 0f
        scaleX = 0.92f
        scaleY = 0.92f
        alpha = 0f
        MotionTokens.springTo(this, DynamicAnimation.SCALE_X, 1f)
        MotionTokens.springTo(this, DynamicAnimation.SCALE_Y, 1f)
        MotionTokens.springFade(this, 1f)
    }

    private fun applyDragTransform(dx: Float) {
        translationX = dx
        if (!MotionTokens.isReducedMotion(context)) {
            val fraction = (dx / width.coerceAtLeast(1)).coerceIn(-1f, 1f)
            rotation = (fraction * 11f).coerceIn(-11f, 11f)
            rotationY = (fraction * 14f).coerceIn(-14f, 14f)
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val fraction = (translationX / (w * 0.45f)).coerceIn(-1f, 1f)
        if (abs(fraction) < 0.02f) return

        canvas.save()
        canvas.clipPath(clipPath)

        // Semantic edge glow tint
        val tintAlpha = (abs(fraction) * 62f).toInt().coerceIn(0, 68)
        tintPaint.color = if (fraction > 0f) {
            Color.argb(tintAlpha, 0x63, 0xD6, 0x9A) // success green
        } else {
            Color.argb(tintAlpha, 0xF5, 0x9E, 0x42) // warm amber
        }
        canvas.drawRect(boundsRect, tintPaint)

        // Moving diagonal specular sheen reflecting drag direction (reuses cached shader via Matrix)
        val shader = cachedSheenShader
        if (shader != null) {
            sheenMatrix.setTranslate(fraction * w * 0.45f, 0f)
            shader.setLocalMatrix(sheenMatrix)
            sheenPaint.alpha = (abs(fraction) * 245f).toInt().coerceIn(0, 255)
            canvas.drawRect(boundsRect, sheenPaint)
        }

        // Crisp pill stamp when dragged noticeably
        val badgeAlpha = ((abs(fraction) - 0.18f) * 320f).toInt().coerceIn(0, 255)
        if (badgeAlpha > 10) {
            labelPaint.alpha = badgeAlpha
            if (fraction > 0f) {
                labelPaint.textAlign = Paint.Align.LEFT
                labelPaint.color = Color.argb(badgeAlpha, 0x63, 0xD6, 0x9A)
                canvas.drawText("GOT IT ✓", 22f * density, 38f * density, labelPaint)
            } else {
                labelPaint.textAlign = Paint.Align.RIGHT
                labelPaint.color = Color.argb(badgeAlpha, 0xF6, 0xBC, 0x73)
                canvas.drawText("STILL STUCK", w - 22f * density, 38f * density, labelPaint)
            }
        }
        canvas.restore()
    }
}
