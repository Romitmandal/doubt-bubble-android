package com.romit.doubtbubble.ui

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
    private var prevFingerAngleDeg = 0f
    private var rotationAccumDelta = 0f
    private var isRotating = false
    private var hasPassedRotationDeadzone = false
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

    fun isRotated(): Boolean = abs(normalizeAngleDeg(currentRotationDeg)) > 0.5f

    fun isTransformed(): Boolean = isZoomedIn() || isRotated()

    fun resetZoom() {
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
                if (currentScaleFactor > 1.2f || isRotated()) {
                    fitToScreen()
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
        super.setImageBitmap(bm)
        post { fitToScreen() }
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        post { fitToScreen() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitToScreen()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isInteractionEnabled) return false
        onRawTouchListener?.invoke(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                downRawX = event.rawX
                downRawY = event.rawY
                isDragging = true
                isSwipeDownActive = false
                isRotating = false
                hasPassedRotationDeadzone = false
                rotationAccumDelta = 0f
                hasNotifiedPanThisGesture = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                if (isTransformed()) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onMultiTouchListener?.invoke()
                if (event.pointerCount == 2) {
                    prevFingerAngleDeg = computePointerAngleDeg(event)
                    rotationAccumDelta = 0f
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
                        if (!hasPassedRotationDeadzone) {
                            rotationAccumDelta += delta
                            if (abs(rotationAccumDelta) >= ROTATION_DEADZONE_DEG) {
                                hasPassedRotationDeadzone = true
                                onZoomOrPanListener?.invoke()
                                val applyDelta = rotationAccumDelta
                                rotationAccumDelta = 0f
                                currentRotationDeg = normalizeAngleDeg(currentRotationDeg + applyDelta)
                                imgMatrix.postRotate(applyDelta, fx, fy)
                                clampTranslation()
                                imageMatrix = imgMatrix
                            }
                        } else if (abs(delta) > 0.01f) {
                            onZoomOrPanListener?.invoke()
                            currentRotationDeg = normalizeAngleDeg(currentRotationDeg + delta)
                            imgMatrix.postRotate(delta, fx, fy)
                            clampTranslation()
                            imageMatrix = imgMatrix
                        }
                    }
                    return true
                }
                if (isDragging && isTransformed()) {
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
                if (isRotating && event.pointerCount <= 2) {
                    snapToCardinalIfClose()
                    isRotating = false
                    hasPassedRotationDeadzone = false
                    rotationAccumDelta = 0f
                }
                val upIndex = event.actionIndex
                val remainingIndex = if (upIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastTouch.set(event.getX(remainingIndex), event.getY(remainingIndex))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isRotating) {
                    snapToCardinalIfClose()
                    isRotating = false
                    hasPassedRotationDeadzone = false
                    rotationAccumDelta = 0f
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
        isRotating = false
        hasPassedRotationDeadzone = false
        rotationAccumDelta = 0f

        val tx = (vw - dw * scale) / 2f
        val ty = (vh - dh * scale) / 2f

        imgMatrix.reset()
        imgMatrix.postScale(scale, scale)
        imgMatrix.postTranslate(tx, ty)
        imageMatrix = imgMatrix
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

    private fun snapToCardinalIfClose() {
        if (!hasPassedRotationDeadzone) return
        val d = drawable ?: return
        val cur = normalizeAngleDeg(currentRotationDeg)
        var bestTarget = cur
        var bestDiff = Float.MAX_VALUE
        for (c in CARDINAL_ANGLES_DEG) {
            val diff = abs(normalizeAngleDelta(c - cur))
            if (diff < bestDiff) {
                bestDiff = diff
                bestTarget = c
            }
        }
        if (bestDiff in 0.05f..CARDINAL_SNAP_THRESHOLD_DEG) {
            val adjust = normalizeAngleDelta(bestTarget - cur)
            mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            imgMatrix.mapRect(mappedRect)
            currentRotationDeg = normalizeAngleDeg(bestTarget)
            imgMatrix.postRotate(adjust, mappedRect.centerX(), mappedRect.centerY())
            clampTranslation()
            imageMatrix = imgMatrix
        }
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
        private const val CARDINAL_SNAP_THRESHOLD_DEG = 5.0f
        private val CARDINAL_ANGLES_DEG = floatArrayOf(0f, 90f, 180f, -180f, -90f)
    }
}
