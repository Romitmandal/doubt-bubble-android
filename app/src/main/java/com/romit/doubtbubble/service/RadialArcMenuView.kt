package com.romit.doubtbubble.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.romit.doubtbubble.ui.MotionTokens
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure native Android Canvas View for the gaming-style Radial / Arc Menu anchored at the
 * floating bubble. Zero Material widgets — 100% safe inside WindowManager overlays.
 */
class RadialArcMenuView(context: Context) : View(context) {

    enum class ArcAction(
        val shortLabel: String,
        val fullLabel: String,
        val accentColor: Int,
        val bgTint: Int
    ) {
        SKIPPED_OR(
            shortLabel = "OR",
            fullLabel = "Skip (OR)",
            accentColor = Color.parseColor("#F6BC73"),
            bgTint = Color.parseColor("#E62D2011")
        ),
        DOUBT(
            shortLabel = "Doubt",
            fullLabel = "Doubt Shot",
            accentColor = Color.parseColor("#76A9FA"),
            bgTint = Color.parseColor("#E615253D")
        ),
        NOTE(
            shortLabel = "Note",
            fullLabel = "Quick Note",
            accentColor = Color.parseColor("#7FD6CE"),
            bgTint = Color.parseColor("#E6122929")
        ),
        VAULT(
            shortLabel = "Vault",
            fullLabel = "Capture to Vault",
            accentColor = Color.parseColor("#A78BFA"),
            bgTint = Color.parseColor("#E6221C35")
        )
    }

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val dp = { v: Float -> v * density }

    private val actions = ArcAction.entries
    private val nodeScales = FloatArray(actions.size) { 1f }
    private val nodeScaleSprings = arrayOfNulls<SpringAnimation>(actions.size)
    private val screenLoc = IntArray(2)

    private var anchorX = 0f
    private var anchorY = 0f
    private var fanRight = false
    private var expansion = 0f
    private var activeIndex = -1
    private var pointerX = 0f
    private var pointerY = 0f
    private var hasPointer = false

    private var expansionSpring: SpringAnimation? = null

    private val orbitRadius = dp(92f)
    private val nodeRadius = dp(24f)
    private val deadZoneRadius = dp(38f)
    private val maxSelectRadius = dp(175f)

    // Paints
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#660A0D12")
        style = Paint.Style.FILL
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33ECEFF4")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val anchorRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88ECEFF4")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val anchorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC12161E")
        style = Paint.Style.FILL
    }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val nodeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECEFF4")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 10.5f * scaledDensity
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EB12161E")
        style = Paint.Style.FILL
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECEFF4")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 12f * scaledDensity
    }

    private val trackRect = RectF()
    private val badgeRect = RectF()
    private val iconPath = Path()

    private val expansionProp = object : FloatPropertyCompat<RadialArcMenuView>("expansion") {
        override fun getValue(view: RadialArcMenuView): Float = view.expansion * 100f
        override fun setValue(view: RadialArcMenuView, value: Float) {
            view.expansion = (value / 100f).coerceIn(0f, 1.18f)
            view.invalidate()
        }
    }

    fun showAt(bubbleCenterScreenX: Float, bubbleCenterScreenY: Float, fanToRight: Boolean) {
        getLocationOnScreen(screenLoc)
        anchorX = bubbleCenterScreenX - screenLoc[0]
        anchorY = bubbleCenterScreenY - screenLoc[1]
        fanRight = fanToRight
        activeIndex = -1
        hasPointer = false
        for (i in actions.indices) {
            nodeScaleSprings[i]?.cancel()
            nodeScales[i] = 1f
        }
        visibility = VISIBLE

        if (MotionTokens.isReducedMotion(context)) {
            expansion = 1f
            invalidate()
        } else {
            expansion = 0.05f
            val spring = expansionSpring ?: SpringAnimation(this, expansionProp).apply {
                this.spring = SpringForce().apply {
                    stiffness = MotionTokens.SPATIAL_STIFFNESS
                    dampingRatio = MotionTokens.SPATIAL_DAMPING
                }
                expansionSpring = this
            }
            spring.cancel()
            spring.animateToFinalPosition(100f)
        }
    }

    fun updateAnchorWindowOffset(bubbleCenterScreenX: Float, bubbleCenterScreenY: Float) {
        getLocationOnScreen(screenLoc)
        anchorX = bubbleCenterScreenX - screenLoc[0]
        anchorY = bubbleCenterScreenY - screenLoc[1]
    }

    fun updatePointer(rawX: Float, rawY: Float) {
        getLocationOnScreen(screenLoc)
        pointerX = rawX - screenLoc[0]
        pointerY = rawY - screenLoc[1]
        hasPointer = true

        val dx = pointerX - anchorX
        val dy = pointerY - anchorY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        val nextIndex = if (dist < deadZoneRadius || dist > maxSelectRadius) {
            -1
        } else {
            val pointerDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            var bestIdx = -1
            var bestDelta = 42f
            for (i in actions.indices) {
                val nodeDeg = angleForIndex(i)
                val delta = abs(shortestAngleDelta(pointerDeg, nodeDeg))
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestIdx = i
                }
            }
            bestIdx
        }

        if (nextIndex != activeIndex) {
            val prev = activeIndex
            activeIndex = nextIndex
            if (prev >= 0) animateNodeScale(prev, 1f)
            if (nextIndex >= 0) {
                animateNodeScale(nextIndex, 1.24f)
                val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    HapticFeedbackConstants.CLOCK_TICK
                } else {
                    HapticFeedbackConstants.VIRTUAL_KEY
                }
                performHapticFeedback(haptic)
            }
        }
        invalidate()
    }

    fun finishDrag(): ArcAction? {
        val chosen = if (activeIndex in actions.indices) actions[activeIndex] else null
        collapseImmediately()
        return chosen
    }

    fun collapseImmediately() {
        cancelAnimations()
        activeIndex = -1
        hasPointer = false
        expansion = 0f
        for (i in nodeScales.indices) nodeScales[i] = 1f
        visibility = GONE
        invalidate()
    }

    fun cancelAnimations() {
        expansionSpring?.cancel()
        for (i in nodeScaleSprings.indices) {
            nodeScaleSprings[i]?.cancel()
        }
    }

    private fun animateNodeScale(index: Int, target: Float) {
        if (MotionTokens.isReducedMotion(context)) {
            nodeScales[index] = target
            invalidate()
            return
        }
        val existing = nodeScaleSprings[index]
        val anim = existing ?: SpringAnimation(
            this,
            object : FloatPropertyCompat<RadialArcMenuView>("nodeScale_$index") {
                override fun getValue(view: RadialArcMenuView): Float = view.nodeScales[index] * 100f
                override fun setValue(view: RadialArcMenuView, value: Float) {
                    view.nodeScales[index] = value / 100f
                    view.invalidate()
                }
            }
        ).apply {
            spring = SpringForce().apply {
                stiffness = MotionTokens.SNAPPY_STIFFNESS
                dampingRatio = MotionTokens.SNAPPY_DAMPING
            }
            nodeScaleSprings[index] = this
        }
        anim.animateToFinalPosition(target * 100f)
    }

    private fun angleForIndex(index: Int): Float {
        // Fan cleanly around the bubble without clipping off-screen edges.
        // 4 nodes evenly distributed across a 135° half-arc.
        val t = if (actions.size > 1) index.toFloat() / (actions.size - 1).toFloat() else 0.5f
        return if (fanRight) {
            -67.5f + t * 135f
        } else {
            -112.5f - t * 135f
        }
    }

    private fun shortestAngleDelta(a: Float, b: Float): Float {
        var diff = (a - b) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return diff
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (expansion <= 0.01f) return

        val clamped = expansion.coerceIn(0f, 1f)
        scrimPaint.alpha = (clamped * 110).toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        val currentRadius = orbitRadius * expansion

        // Subtle arc rail
        trackRect.set(
            anchorX - currentRadius,
            anchorY - currentRadius,
            anchorX + currentRadius,
            anchorY + currentRadius
        )
        trackPaint.alpha = (clamped * 65).toInt()
        val startAngle = if (fanRight) -67.5f else 112.5f
        canvas.drawArc(trackRect, startAngle, 135f, false, trackPaint)

        // Anchor dead-zone ring
        canvas.drawCircle(anchorX, anchorY, dp(28f) * clamped, anchorFillPaint)
        canvas.drawCircle(anchorX, anchorY, dp(28f) * clamped, anchorRingPaint)

        // Optional guide ray when thumb is dragging toward an active node
        if (hasPointer && activeIndex in actions.indices) {
            val action = actions[activeIndex]
            val angRad = Math.toRadians(angleForIndex(activeIndex).toDouble())
            val nx = anchorX + (cos(angRad) * currentRadius).toFloat()
            val ny = anchorY + (sin(angRad) * currentRadius).toFloat()
            rayPaint.color = action.accentColor
            rayPaint.alpha = (clamped * 170).toInt()
            canvas.drawLine(anchorX, anchorY, nx, ny, rayPaint)
        }

        // Draw 4 radial action nodes
        for (i in actions.indices) {
            val action = actions[i]
            val angRad = Math.toRadians(angleForIndex(i).toDouble())
            val cx = anchorX + (cos(angRad) * currentRadius).toFloat()
            val cy = anchorY + (sin(angRad) * currentRadius).toFloat()
            val isActive = i == activeIndex
            val r = nodeRadius * nodeScales[i] * clamped.coerceAtLeast(0.25f)

            if (isActive) {
                glowPaint.color = action.accentColor
                glowPaint.alpha = (clamped * 80).toInt()
                canvas.drawCircle(cx, cy, r + dp(8f), glowPaint)
            }

            nodeFillPaint.color = if (isActive) action.accentColor else action.bgTint
            nodeStrokePaint.color = action.accentColor
            nodeStrokePaint.strokeWidth = if (isActive) dp(2.5f) else dp(1.6f)
            canvas.drawCircle(cx, cy, r, nodeFillPaint)
            canvas.drawCircle(cx, cy, r, nodeStrokePaint)

            val iconColor = if (isActive) Color.parseColor("#0E1116") else action.accentColor
            drawActionIcon(canvas, action, cx, cy - dp(4f) * clamped, dp(8.5f) * clamped, iconColor)

            labelTextPaint.color = if (isActive) Color.parseColor("#0E1116") else Color.parseColor("#ECEFF4")
            labelTextPaint.textSize = (if (isActive) 9.8f else 9.2f) * scaledDensity
            canvas.drawText(action.shortLabel, cx, cy + dp(12.5f) * clamped, labelTextPaint)
        }

        // Crisp floating status badge above the bubble showing active action name or "Cancel"
        val badgeLabel = if (activeIndex in actions.indices) {
            actions[activeIndex].fullLabel
        } else {
            "Release to cancel"
        }
        val badgeAccent = if (activeIndex in actions.indices) {
            actions[activeIndex].accentColor
        } else {
            Color.parseColor("#8491A6")
        }
        val textW = badgeTextPaint.measureText(badgeLabel)
        val badgeW = textW + dp(28f)
        val badgeH = dp(30f)
        val badgeCenterX = anchorX.coerceIn(badgeW / 2f + dp(12f), (width - badgeW / 2f - dp(12f)).coerceAtLeast(badgeW / 2f))
        val badgeTop = (anchorY - dp(68f)).coerceIn(dp(44f), (height - badgeH - dp(24f)).coerceAtLeast(dp(44f)))
        badgeRect.set(badgeCenterX - badgeW / 2f, badgeTop, badgeCenterX + badgeW / 2f, badgeTop + badgeH)

        badgeStrokePaint.color = badgeAccent
        canvas.drawRoundRect(badgeRect, badgeH / 2f, badgeH / 2f, badgeBgPaint)
        canvas.drawRoundRect(badgeRect, badgeH / 2f, badgeH / 2f, badgeStrokePaint)
        badgeTextPaint.color = badgeAccent
        val by = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(badgeLabel, badgeRect.centerX(), by, badgeTextPaint)
    }

    private fun drawActionIcon(
        canvas: Canvas,
        action: ArcAction,
        cx: Float,
        cy: Float,
        size: Float,
        color: Int
    ) {
        iconPaint.color = color
        iconPath.reset()
        when (action) {
            ArcAction.SKIPPED_OR -> {
                // Skip chevron / arrow (>>)
                iconPath.moveTo(cx - size * 0.65f, cy - size * 0.65f)
                iconPath.lineTo(cx, cy)
                iconPath.lineTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.moveTo(cx + size * 0.05f, cy - size * 0.65f)
                iconPath.lineTo(cx + size * 0.7f, cy)
                iconPath.lineTo(cx + size * 0.05f, cy + size * 0.65f)
                canvas.drawPath(iconPath, iconPaint)
            }
            ArcAction.DOUBT -> {
                // Minimal camera/frame reticle with dot
                canvas.drawCircle(cx, cy, size * 0.78f, iconPaint)
                canvas.drawCircle(cx, cy, size * 0.24f, iconPaint)
            }
            ArcAction.NOTE -> {
                // Minimal pencil / note line
                iconPath.moveTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.lineTo(cx + size * 0.45f, cy - size * 0.45f)
                iconPath.moveTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.lineTo(cx + size * 0.65f, cy + size * 0.65f)
                canvas.drawPath(iconPath, iconPaint)
            }
            ArcAction.VAULT -> {
                // Minimal folder outline
                iconPath.moveTo(cx - size * 0.78f, cy - size * 0.45f)
                iconPath.lineTo(cx - size * 0.15f, cy - size * 0.45f)
                iconPath.lineTo(cx + size * 0.1f, cy - size * 0.18f)
                iconPath.lineTo(cx + size * 0.78f, cy - size * 0.18f)
                iconPath.lineTo(cx + size * 0.78f, cy + size * 0.6f)
                iconPath.lineTo(cx - size * 0.78f, cy + size * 0.6f)
                iconPath.close()
                canvas.drawPath(iconPath, iconPaint)
            }
        }
    }
}
