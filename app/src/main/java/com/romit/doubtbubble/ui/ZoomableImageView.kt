package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val matrixValues = FloatArray(9)
    private val imgMatrix = Matrix()

    private var baseScale = 1f
    private var currentScaleFactor = 1f
    private val minScaleFactor = 1f
    private val maxScaleFactor = 4f
    private val doubleTapScaleFactor = 2.5f

    private val lastTouch = PointF()
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScaleFactor * factor).coerceIn(minScaleFactor, maxScaleFactor)
                val applied = target / currentScaleFactor
                if (applied != 1f) {
                    currentScaleFactor = target
                    imgMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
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
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentScaleFactor > 1.2f) {
                    fitToScreen()
                } else {
                    val applied = doubleTapScaleFactor / currentScaleFactor
                    currentScaleFactor = doubleTapScaleFactor
                    imgMatrix.postScale(applied, applied, e.x, e.y)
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
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                isDragging = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && currentScaleFactor > 1.01f) {
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    imgMatrix.postTranslate(dx, dy)
                    clampTranslation()
                    imageMatrix = imgMatrix
                    lastTouch.set(event.x, event.y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return true
    }

    private fun fitToScreen() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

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
        val vw = width.toFloat()
        val vh = height.toFloat()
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
