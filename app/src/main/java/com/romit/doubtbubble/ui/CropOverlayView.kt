package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Pure Canvas crop overlay with 4 draggable corner handles, dimmed exterior scrim,
 * and subtle rule-of-thirds guides.
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class Handle {
        NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, MOVE
    }

    private val density = context.resources.displayMetrics.density
    private val dp = { v: Float -> v * density }

    private val handleHitRadiusPx = dp(28f) // 56dp effective touch target (>= 48dp)
    private val minCropPx = dp(64f)
    private val bracketLengthPx = dp(22f)
    private val bracketStrokePx = dp(3.5f)

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(155, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 236, 239, 244)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 236, 239, 244)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = bracketStrokePx
        strokeCap = Paint.Cap.ROUND
    }
    private val handleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val imageBounds = RectF()
    private val cropRect = RectF()
    private var activeHandle = Handle.NONE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastX = 0f
    private var lastY = 0f

    fun setImageBounds(bounds: RectF) {
        activeHandle = Handle.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        imageBounds.set(bounds)
        if (imageBounds.width() <= 1f || imageBounds.height() <= 1f) {
            cropRect.setEmpty()
            invalidate()
            return
        }
        val insetX = (imageBounds.width() * 0.04f).coerceAtMost(dp(16f))
        val insetY = (imageBounds.height() * 0.04f).coerceAtMost(dp(16f))
        val maxInsetX = ((imageBounds.width() - minOf(minCropPx, imageBounds.width())) / 2f).coerceAtLeast(0f)
        val maxInsetY = ((imageBounds.height() - minOf(minCropPx, imageBounds.height())) / 2f).coerceAtLeast(0f)
        cropRect.set(
            imageBounds.left + insetX.coerceAtMost(maxInsetX),
            imageBounds.top + insetY.coerceAtMost(maxInsetY),
            imageBounds.right - insetX.coerceAtMost(maxInsetX),
            imageBounds.bottom - insetY.coerceAtMost(maxInsetY)
        )
        invalidate()
    }

    fun getNormalizedCropRect(): RectF? {
        if (imageBounds.width() <= 1f || imageBounds.height() <= 1f || cropRect.isEmpty) {
            return null
        }
        val iw = imageBounds.width()
        val ih = imageBounds.height()
        val left = ((cropRect.left - imageBounds.left) / iw).coerceIn(0f, 1f)
        val top = ((cropRect.top - imageBounds.top) / ih).coerceIn(0f, 1f)
        val right = ((cropRect.right - imageBounds.left) / iw).coerceIn(left, 1f)
        val bottom = ((cropRect.bottom - imageBounds.top) / ih).coerceIn(top, 1f)
        return RectF(left, top, right, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cropRect.isEmpty || imageBounds.isEmpty) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        val scrimLeft = cropRect.left.coerceIn(0f, vw)
        val scrimTop = cropRect.top.coerceIn(0f, vh)
        val scrimRight = cropRect.right.coerceIn(scrimLeft, vw)
        val scrimBottom = cropRect.bottom.coerceIn(scrimTop, vh)

        // Dim exterior using 4 rects (avoids clipOutRect differences across hardware layers)
        canvas.drawRect(0f, 0f, vw, scrimTop, scrimPaint)
        canvas.drawRect(0f, scrimBottom, vw, vh, scrimPaint)
        canvas.drawRect(0f, scrimTop, scrimLeft, scrimBottom, scrimPaint)
        canvas.drawRect(scrimRight, scrimTop, vw, scrimBottom, scrimPaint)

        // Subtle rule-of-thirds grid
        val thirdW = cropRect.width() / 3f
        val thirdH = cropRect.height() / 3f
        canvas.drawLine(cropRect.left + thirdW, cropRect.top, cropRect.left + thirdW, cropRect.bottom, gridPaint)
        canvas.drawLine(cropRect.left + thirdW * 2f, cropRect.top, cropRect.left + thirdW * 2f, cropRect.bottom, gridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + thirdH, cropRect.right, cropRect.top + thirdH, gridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + thirdH * 2f, cropRect.right, cropRect.top + thirdH * 2f, gridPaint)

        // Outer border
        canvas.drawRect(cropRect, borderPaint)

        // Crisp L-brackets at corners
        val bl = minOf(bracketLengthPx, cropRect.width() / 3f, cropRect.height() / 3f)
        // Top-left
        canvas.drawLine(cropRect.left, cropRect.top, cropRect.left + bl, cropRect.top, handlePaint)
        canvas.drawLine(cropRect.left, cropRect.top, cropRect.left, cropRect.top + bl, handlePaint)
        // Top-right
        canvas.drawLine(cropRect.right - bl, cropRect.top, cropRect.right, cropRect.top, handlePaint)
        canvas.drawLine(cropRect.right, cropRect.top, cropRect.right, cropRect.top + bl, handlePaint)
        // Bottom-left
        canvas.drawLine(cropRect.left, cropRect.bottom - bl, cropRect.left, cropRect.bottom, handlePaint)
        canvas.drawLine(cropRect.left, cropRect.bottom, cropRect.left + bl, cropRect.bottom, handlePaint)
        // Bottom-right
        canvas.drawLine(cropRect.right - bl, cropRect.bottom, cropRect.right, cropRect.bottom, handlePaint)
        canvas.drawLine(cropRect.right, cropRect.bottom - bl, cropRect.right, cropRect.bottom, handlePaint)

        val dotR = dp(4f)
        canvas.drawCircle(cropRect.left, cropRect.top, dotR, handleDotPaint)
        canvas.drawCircle(cropRect.right, cropRect.top, dotR, handleDotPaint)
        canvas.drawCircle(cropRect.left, cropRect.bottom, dotR, handleDotPaint)
        canvas.drawCircle(cropRect.right, cropRect.bottom, dotR, handleDotPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (cropRect.isEmpty || imageBounds.isEmpty) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeHandle = hitTestHandle(event.x, event.y)
                if (activeHandle != Handle.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    activePointerId = event.getPointerId(0)
                    lastX = event.x
                    lastY = event.y
                    return true
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == Handle.NONE || activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return true
                val currX = event.getX(pointerIndex)
                val currY = event.getY(pointerIndex)
                val dx = currX - lastX
                val dy = currY - lastY
                lastX = currX
                lastY = currY

                val minW = minOf(minCropPx, imageBounds.width())
                val minH = minOf(minCropPx, imageBounds.height())

                when (activeHandle) {
                    Handle.TOP_LEFT -> {
                        cropRect.left = (cropRect.left + dx).coerceIn(imageBounds.left, cropRect.right - minW)
                        cropRect.top = (cropRect.top + dy).coerceIn(imageBounds.top, cropRect.bottom - minH)
                    }
                    Handle.TOP_RIGHT -> {
                        cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minW, imageBounds.right)
                        cropRect.top = (cropRect.top + dy).coerceIn(imageBounds.top, cropRect.bottom - minH)
                    }
                    Handle.BOTTOM_LEFT -> {
                        cropRect.left = (cropRect.left + dx).coerceIn(imageBounds.left, cropRect.right - minW)
                        cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minH, imageBounds.bottom)
                    }
                    Handle.BOTTOM_RIGHT -> {
                        cropRect.right = (cropRect.right + dx).coerceIn(cropRect.left + minW, imageBounds.right)
                        cropRect.bottom = (cropRect.bottom + dy).coerceIn(cropRect.top + minH, imageBounds.bottom)
                    }
                    Handle.MOVE -> {
                        val safeDx = dx.coerceIn(imageBounds.left - cropRect.left, imageBounds.right - cropRect.right)
                        val safeDy = dy.coerceIn(imageBounds.top - cropRect.top, imageBounds.bottom - cropRect.bottom)
                        cropRect.offset(safeDx, safeDy)
                    }
                    Handle.NONE -> Unit
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (activeHandle == Handle.NONE) return false
                val actionIndex = event.actionIndex
                if (event.getPointerId(actionIndex) == activePointerId) {
                    val newIndex = if (actionIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(newIndex)
                        lastX = event.getX(newIndex)
                        lastY = event.getY(newIndex)
                    } else {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        activeHandle = Handle.NONE
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val handled = activeHandle != Handle.NONE
                activeHandle = Handle.NONE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP && handled) {
                    performClick()
                }
                return handled
            }
        }
        return false
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun hitTestHandle(x: Float, y: Float): Handle {
        val candidates = listOf(
            Handle.TOP_LEFT to hypot(x - cropRect.left, y - cropRect.top),
            Handle.TOP_RIGHT to hypot(x - cropRect.right, y - cropRect.top),
            Handle.BOTTOM_LEFT to hypot(x - cropRect.left, y - cropRect.bottom),
            Handle.BOTTOM_RIGHT to hypot(x - cropRect.right, y - cropRect.bottom)
        )
        val nearest = candidates.minByOrNull { it.second }
        if (nearest != null && nearest.second <= handleHitRadiusPx) {
            return nearest.first
        }
        if (cropRect.contains(x, y)) {
            return Handle.MOVE
        }
        return Handle.NONE
    }
}
