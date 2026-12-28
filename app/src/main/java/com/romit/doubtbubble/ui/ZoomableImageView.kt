package com.romit.doubtbubble.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import androidx.dynamicanimation.animation.DynamicAnimation
import kotlin.math.abs
import kotlin.math.atan2

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    interface SwipeDownListener {
        fun onSwipeStart() {}
        fun onSwipeDrag(deltaY: Float)
        fun onSwipeRelease(deltaY: Float, velocityY: Float)
    }

    var swipeDownListener: SwipeDownListener? = null
    var onSingleTapListener: (() -> Unit)? = null
    var onZoomOrPanListener: (() -> Unit)? = null
    var onMultiTouchListener: (() -> Unit)? = null
    var onRawTouchListener: ((MotionEvent) -> Unit)? = null
    var isInteractionEnabled: Boolean = true

    private val matrixValues = FloatArray(9)
    private val imgMatrix = Matrix()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var baseScale = 1f
    private var currentScaleFactor = 1f
    private var currentRotationDeg = 0f
    private var snappedRotationDeg = 0
    private var prevFingerAngleDeg = 0f
    private var liveTwistDeg = 0f
    private var appliedLiveTwistDeg = 0f
    private var isRotating = false
    private var hasPassedRotationDeadzone = false
    private var rotationSnapAnimator: ValueAnimator? = null
    private val minScaleFactor = 1f
    private val maxScaleFactor = 4f
    private val doubleTapScaleFactor = 2.5f
    private val mappedRect = RectF()

    private val lastTouch = PointF()
    private var downRawX = 0f
    private var downRawY = 0f
    private var swipeOriginRawY = 0f
    private var isDragging = false
    private var isSwipeDownActive = false
    private var hasNotifiedPanThisGesture = false
    private var velocityTracker: VelocityTracker? = null

    fun isAtBaseZoom(): Boolean = currentScaleFactor <= 1.05f

    fun isZoomedIn(): Boolean = currentScaleFactor > 1.05f

    fun isRotated(): Boolean = snappedRotationDeg != 0 || abs(appliedLiveTwistDeg) > 0.5f

    fun isTransformed(): Boolean = isZoomedIn() || isRotated()

    private var pendingRestoreRotationDeg: Int? = null

    fun getSnappedRotationDeg(): Int = snappedRotationDeg

    fun setInitialCardinalRotation(deg: Int) {
        val norm = normalizeToCardinalInt(deg)
        pendingRestoreRotationDeg = if (norm != 0) norm else null
        snappedRotationDeg = norm
        currentRotationDeg = norm.toFloat()
        if (drawable != null && width > 0 && height > 0) {
            pendingRestoreRotationDeg = null
            if (norm != 0) fitToCardinalRotation(norm) else fitToScreen()
        }
    }

    fun resetZoom() {
        pendingRestoreRotationDeg = null
        fitToScreen()
    }

    fun getDisplayedImageRect(): RectF? {
        val d = drawable ?: return null
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (dw <= 0f || dh <= 0f) return null
        val rect = RectF(0f, 0f, dw, dh)
        imgMatrix.mapRect(rect)
        rect.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        return rect
    }

    private fun availWidth(): Float = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()

    private fun availHeight(): Float = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                onZoomOrPanListener?.invoke()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScaleFactor * factor).coerceIn(minScaleFactor, maxScaleFactor)
                val applied = target / currentScaleFactor
                if (applied != 1f) {
                    onZoomOrPanListener?.invoke()
                    currentScaleFactor = target
                    val focusX = detector.focusX - paddingLeft
                    val focusY = detector.focusY - paddingTop
                    imgMatrix.postScale(applied, applied, focusX, focusY)
                    clampTranslation()
                    imageMatrix = imgMatrix
                }
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val listener = onSingleTapListener ?: return false
                listener.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (drawable == null || width <= 0 || height <= 0) return true
                // Complete any in-flight 90-degree snap before zooming/resetting so
                // snappedRotationDeg and imgMatrix stay consistent (gestureDetector runs
                // before ACTION_DOWN in onTouchEvent).
                cancelRotationSnapAnimation()
                if (currentScaleFactor > 1.2f) {
                    // Reset zoom while preserving the user's snapped cardinal rotation.
                    if (snappedRotationDeg != 0) {
                        fitToCardinalRotation(snappedRotationDeg)
                    } else {
                        fitToScreen()
                    }
                } else {
                    onZoomOrPanListener?.invoke()
                    val applied = doubleTapScaleFactor / currentScaleFactor
                    currentScaleFactor = doubleTapScaleFactor
                    val focusX = e.x - paddingLeft
                    val focusY = e.y - paddingTop
                    imgMatrix.postScale(applied, applied, focusX, focusY)
                    clampTranslation()
                    imageMatrix = imgMatrix
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        // super.setImageBitmap delegates to setImageDrawable, which cancels snap animation and fits.
        super.setImageBitmap(bm)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        cancelRotationSnapAnimation()
        super.setImageDrawable(drawable)
        post {
            val restoreDeg = pendingRestoreRotationDeg
            if (drawable != null && restoreDeg != null && restoreDeg != 0) {
                pendingRestoreRotationDeg = null
                fitToCardinalRotation(restoreDeg)
            } else {
                fitToScreen()
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelRotationSnapAnimation()
        if (snappedRotationDeg != 0) {
            fitToCardinalRotation(snappedRotationDeg)
        } else {
            fitToScreen()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isInteractionEnabled) return false
        onRawTouchListener?.invoke(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelRotationSnapAnimation()
                lastTouch.set(event.x, event.y)
                downRawX = event.rawX
                downRawY = event.rawY
                isDragging = true
                isSwipeDownActive = false
                isRotating = false
                hasPassedRotationDeadzone = false
                liveTwistDeg = 0f
                appliedLiveTwistDeg = 0f
                hasNotifiedPanThisGesture = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                if (isTransformed()) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelRotationSnapAnimation()
                parent?.requestDisallowInterceptTouchEvent(true)
                onMultiTouchListener?.invoke()
                if (event.pointerCount == 2) {
                    prevFingerAngleDeg = computePointerAngleDeg(event)
                    liveTwistDeg = 0f
                    appliedLiveTwistDeg = 0f
                    hasPassedRotationDeadzone = false
                    isRotating = true
                }
                if (isSwipeDownActive) {
                    isSwipeDownActive = false
                    swipeDownListener?.onSwipeRelease(0f, 0f)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (scaleDetector.isInProgress || event.pointerCount > 1) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (isSwipeDownActive) {
                        isSwipeDownActive = false
                        swipeDownListener?.onSwipeRelease(0f, 0f)
                    }
                    if (event.pointerCount >= 2 && isRotating) {
                        val currentAngle = computePointerAngleDeg(event)
                        val delta = normalizeAngleDelta(currentAngle - prevFingerAngleDeg)
                        prevFingerAngleDeg = currentAngle
                        val fx = (event.getX(0) + event.getX(1)) / 2f - paddingLeft
                        val fy = (event.getY(0) + event.getY(1)) / 2f - paddingTop
                        liveTwistDeg = (liveTwistDeg + delta).coerceIn(-115f, 115f)
                        if (!hasPassedRotationDeadzone) {
                            if (abs(liveTwistDeg) >= ROTATION_DEADZONE_DEG) {
                                hasPassedRotationDeadzone = true
                                onZoomOrPanListener?.invoke()
                                val applyDelta = liveTwistDeg - appliedLiveTwistDeg
                                appliedLiveTwistDeg = liveTwistDeg
                                currentRotationDeg = normalizeAngleDeg(snappedRotationDeg + appliedLiveTwistDeg)
                                imgMatrix.postRotate(applyDelta, fx, fy)
                                clampTranslation()
                                imageMatrix = imgMatrix
                            }
                        } else {
                            val clampedTarget = liveTwistDeg.coerceIn(-100f, 100f)
                            val applyDelta = clampedTarget - appliedLiveTwistDeg
                            if (abs(applyDelta) > 0.01f) {
                                onZoomOrPanListener?.invoke()
                                appliedLiveTwistDeg = clampedTarget
                                currentRotationDeg = normalizeAngleDeg(snappedRotationDeg + appliedLiveTwistDeg)
                                imgMatrix.postRotate(applyDelta, fx, fy)
                                clampTranslation()
                                imageMatrix = imgMatrix
                            }
                        }
                    }
                    return true
                }
                if (isDragging && isTransformed()) {
                    cancelRotationSnapAnimation()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    if (!hasNotifiedPanThisGesture && (abs(dx) > 2f || abs(dy) > 2f)) {
                        hasNotifiedPanThisGesture = true
                        onZoomOrPanListener?.invoke()
                    }
                    imgMatrix.postTranslate(dx, dy)
                    clampTranslation()
                    imageMatrix = imgMatrix
                    lastTouch.set(event.x, event.y)
                } else if (isDragging && isAtBaseZoom() && !isRotated() && event.pointerCount == 1 && swipeDownListener != null) {
                    val dyRaw = event.rawY - downRawY
                    val dxRaw = event.rawX - downRawX
                    if (!isSwipeDownActive && dyRaw > touchSlop && abs(dyRaw) > abs(dxRaw) * 1.2f) {
                        isSwipeDownActive = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        // Subtract touchSlop on activation so drag starts smoothly with zero jump.
                        swipeOriginRawY = downRawY + touchSlop
                        swipeDownListener?.onSwipeStart()
                    }
                    if (isSwipeDownActive) {
                        swipeDownListener?.onSwipeDrag((event.rawY - swipeOriginRawY).coerceAtLeast(0f))
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                if (isRotating) {
                    if (event.pointerCount <= 2) {
                        finishRotationAndSnap90()
                    } else {
                        // Recompute baseline angle from the first two remaining pointers so indices shifting cannot jump rotation.
                        val remaining = (0 until event.pointerCount).filter { it != upIndex }
                        if (remaining.size >= 2) {
                            val dx = (event.getX(remaining[1]) - event.getX(remaining[0])).toDouble()
                            val dy = (event.getY(remaining[1]) - event.getY(remaining[0])).toDouble()
                            prevFingerAngleDeg = Math.toDegrees(atan2(dy, dx)).toFloat()
                        }
                    }
                }
                val remainingIndex = if (upIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastTouch.set(event.getX(remainingIndex), event.getY(remainingIndex))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isRotating) {
                    finishRotationAndSnap90()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vy = velocityTracker?.yVelocity ?: 0f
                val adjustedDy = (event.rawY - swipeOriginRawY).coerceAtLeast(0f)
                if (isSwipeDownActive) {
                    isSwipeDownActive = false
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        swipeDownListener?.onSwipeRelease(0f, 0f)
                    } else {
                        swipeDownListener?.onSwipeRelease(adjustedDy, vy)
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false
                hasNotifiedPanThisGesture = false
            }
        }
        return true
    }

    private fun fitToScreen() {
        cancelRotationSnapAnimation()
        val d = drawable ?: return
        val vw = availWidth()
        val vh = availHeight()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (width <= 0 || height <= 0 || dw <= 0f || dh <= 0f) return

        val scale = minOf(vw / dw, vh / dh)
        baseScale = scale
        currentScaleFactor = 1f
        currentRotationDeg = 0f
        snappedRotationDeg = 0
        isRotating = false
        hasPassedRotationDeadzone = false
        liveTwistDeg = 0f
        appliedLiveTwistDeg = 0f

        val tx = (vw - dw * scale) / 2f
        val ty = (vh - dh * scale) / 2f

        imgMatrix.reset()
        imgMatrix.postScale(scale, scale)
        imgMatrix.postTranslate(tx, ty)
        imageMatrix = imgMatrix
    }

    private fun fitToCardinalRotation(cardinalDeg: Int) {
        val d = drawable ?: return
        val vw = availWidth()
        val vh = availHeight()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (width <= 0 || height <= 0 || dw <= 0f || dh <= 0f) return

        val norm = normalizeToCardinalInt(cardinalDeg)
        val swapped = abs(norm) == 90
        val effW = if (swapped) dh else dw
        val effH = if (swapped) dw else dh
        val scale = minOf(vw / effW, vh / effH)

        snappedRotationDeg = norm
        currentRotationDeg = norm.toFloat()
        baseScale = scale
        currentScaleFactor = 1f
        isRotating = false
        hasPassedRotationDeadzone = false
        liveTwistDeg = 0f
        appliedLiveTwistDeg = 0f

        imgMatrix.reset()
        imgMatrix.postTranslate(-dw / 2f, -dh / 2f)
        imgMatrix.postScale(scale, scale)
        imgMatrix.postRotate(norm.toFloat())
        imgMatrix.postTranslate(vw / 2f, vh / 2f)
        imageMatrix = imgMatrix
    }

    private fun cancelRotationSnapAnimation() {
        rotationSnapAnimator?.cancel()
        rotationSnapAnimator = null
    }

    private fun normalizeToCardinalInt(deg: Int): Int {
        val mod = ((deg % 360) + 360) % 360
        return when (mod) {
            90 -> 90
            180 -> 180
            270 -> -90
            else -> 0
        }
    }

    private fun computePointerAngleDeg(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = (event.getX(1) - event.getX(0)).toDouble()
        val dy = (event.getY(1) - event.getY(0)).toDouble()
        return Math.toDegrees(atan2(dy, dx)).toFloat()
    }

    private fun normalizeAngleDelta(delta: Float): Float {
        var d = delta
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return d
    }

    private fun normalizeAngleDeg(angle: Float): Float {
        var a = angle % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        return a
    }

    /**
     * Snaps the image strictly to the next/previous exact 90-degree step (0, 90, 180, 270)
     * or returns to the current 90-degree multiple if the twist was below threshold.
     */
    private fun finishRotationAndSnap90() {
        val d = drawable
        val wasPassed = hasPassedRotationDeadzone
        val twist = liveTwistDeg
        val currentApplied = appliedLiveTwistDeg
        isRotating = false
        hasPassedRotationDeadzone = false
        liveTwistDeg = 0f

        val stepDelta = when {
            !wasPassed -> 0
            twist >= SNAP_STEP_THRESHOLD_DEG -> 90
            twist <= -SNAP_STEP_THRESHOLD_DEG -> -90
            else -> 0
        }
        val startCardinal = snappedRotationDeg
        val targetCardinal = normalizeToCardinalInt(startCardinal + stepDelta)
        val totalAngleAdjust = stepDelta.toFloat() - currentApplied

        val recomputeBaseScaleForCardinal: (Int) -> Unit = { cardinal ->
            if (d != null && width > 0 && height > 0) {
                val swapped = abs(cardinal) == 90
                val effW = if (swapped) d.intrinsicHeight.toFloat() else d.intrinsicWidth.toFloat()
                val effH = if (swapped) d.intrinsicWidth.toFloat() else d.intrinsicHeight.toFloat()
                if (effW > 0f && effH > 0f) {
                    baseScale = minOf(availWidth() / effW, availHeight() / effH)
                }
            }
        }

        if (d == null || abs(totalAngleAdjust) < 0.05f || MotionTokens.isReducedMotion(context)) {
            appliedLiveTwistDeg = 0f
            snappedRotationDeg = targetCardinal
            currentRotationDeg = targetCardinal.toFloat()
            if (currentScaleFactor <= 1.05f) {
                fitToCardinalRotation(targetCardinal)
            } else if (d != null) {
                if (abs(totalAngleAdjust) >= 0.05f) {
                    mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
                    imgMatrix.mapRect(mappedRect)
                    imgMatrix.postRotate(totalAngleAdjust, mappedRect.centerX(), mappedRect.centerY())
                }
                recomputeBaseScaleForCardinal(targetCardinal)
                clampTranslation()
                imageMatrix = imgMatrix
            }
            return
        }

        cancelRotationSnapAnimation()
        // Commit targetCardinal immediately so canceling the snap animation (e.g. fast second twist
        // or tap) lands on the intended 90-degree orientation instead of reverting to the old one.
        snappedRotationDeg = targetCardinal
        var lastVal = 0f
        rotationSnapAnimator = ValueAnimator.ofFloat(0f, totalAngleAdjust).apply {
            duration = ROTATION_SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (drawable !== d) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val v = anim.animatedValue as Float
                val frameDelta = v - lastVal
                lastVal = v
                appliedLiveTwistDeg = currentApplied + v
                currentRotationDeg = normalizeAngleDeg(startCardinal + appliedLiveTwistDeg)
                mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
                imgMatrix.mapRect(mappedRect)
                imgMatrix.postRotate(frameDelta, mappedRect.centerX(), mappedRect.centerY())
                clampTranslation()
                imageMatrix = imgMatrix
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    if (rotationSnapAnimator === animation) {
                        rotationSnapAnimator = null
                        if (drawable !== d) return
                        val remainingDelta = totalAngleAdjust - lastVal
                        appliedLiveTwistDeg = 0f
                        currentRotationDeg = targetCardinal.toFloat()
                        if (currentScaleFactor <= 1.05f) {
                            fitToCardinalRotation(targetCardinal)
                        } else {
                            if (abs(remainingDelta) >= 0.05f) {
                                mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
                                imgMatrix.mapRect(mappedRect)
                                imgMatrix.postRotate(remainingDelta, mappedRect.centerX(), mappedRect.centerY())
                            }
                            recomputeBaseScaleForCardinal(targetCardinal)
                            clampTranslation()
                            imageMatrix = imgMatrix
                        }
                    }
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (rotationSnapAnimator !== animation) return
                    rotationSnapAnimator = null
                    if (drawable !== d) return
                    appliedLiveTwistDeg = 0f
                    currentRotationDeg = targetCardinal.toFloat()
                    if (currentScaleFactor <= 1.05f) {
                        fitToCardinalRotation(targetCardinal)
                    } else {
                        recomputeBaseScaleForCardinal(targetCardinal)
                        clampTranslation()
                        imageMatrix = imgMatrix
                    }
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        cancelRotationSnapAnimation()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    private fun clampTranslation() {
        val d = drawable ?: return
        val vw = availWidth()
        val vh = availHeight()
        mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        imgMatrix.mapRect(mappedRect)

        var dx = 0f
        var dy = 0f
        val mw = mappedRect.width()
        val mh = mappedRect.height()

        if (mw <= vw) {
            dx = (vw - mw) / 2f - mappedRect.left
        } else {
            if (mappedRect.left > 0f) dx = -mappedRect.left
            else if (mappedRect.right < vw) dx = vw - mappedRect.right
        }

        if (mh <= vh) {
            dy = (vh - mh) / 2f - mappedRect.top
        } else {
            if (mappedRect.top > 0f) dy = -mappedRect.top
            else if (mappedRect.bottom < vh) dy = vh - mappedRect.bottom
        }

        if (dx != 0f || dy != 0f) {
            imgMatrix.postTranslate(dx, dy)
        }
    }

    companion object {
        private const val ROTATION_DEADZONE_DEG = 3.5f
        private const val SNAP_STEP_THRESHOLD_DEG = 25.0f
        private const val ROTATION_SNAP_DURATION_MS = 180L
    }
}
