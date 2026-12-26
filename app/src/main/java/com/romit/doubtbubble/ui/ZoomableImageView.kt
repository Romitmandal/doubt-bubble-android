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
    var isInteractionEnabled: Boolean = true

    private val matrixValues = FloatArray(9)
    private val imgMatrix = Matrix()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var baseScale = 1f
    private var currentScaleFactor = 1f
    private val minScaleFactor = 1f
    private val maxScaleFactor = 4f
    private val doubleTapScaleFactor = 2.5f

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
                if (currentScaleFactor > 1.2f) {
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
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                downRawX = event.rawX
                downRawY = event.rawY
                isDragging = true
                isSwipeDownActive = false
                hasNotifiedPanThisGesture = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                if (isZoomedIn()) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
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
                    return true
                }
                if (isDragging && isZoomedIn()) {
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
                } else if (isDragging && isAtBaseZoom() && event.pointerCount == 1 && swipeDownListener != null) {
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
                val remainingIndex = if (upIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastTouch.set(event.getX(remainingIndex), event.getY(remainingIndex))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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

        val tx = (vw - dw * scale) / 2f
        val ty = (vh - dh * scale) / 2f

        imgMatrix.reset()
        imgMatrix.postScale(scale, scale)
        imgMatrix.postTranslate(tx, ty)
        imageMatrix = imgMatrix
    }

    private fun clampTranslation() {
        val d = drawable ?: return
        val vw = availWidth()
        val vh = availHeight()
        val contentW = d.intrinsicWidth * baseScale * currentScaleFactor
        val contentH = d.intrinsicHeight * baseScale * currentScaleFactor

        imgMatrix.getValues(matrixValues)
        var tx = matrixValues[Matrix.MTRANS_X]
        var ty = matrixValues[Matrix.MTRANS_Y]

        tx = if (contentW <= vw) {
            (vw - contentW) / 2f
        } else {
            tx.coerceIn(vw - contentW, 0f)
        }

        ty = if (contentH <= vh) {
            (vh - contentH) / 2f
        } else {
            ty.coerceIn(vh - contentH, 0f)
        }

        matrixValues[Matrix.MTRANS_X] = tx
        matrixValues[Matrix.MTRANS_Y] = ty
        imgMatrix.setValues(matrixValues)
    }
}
