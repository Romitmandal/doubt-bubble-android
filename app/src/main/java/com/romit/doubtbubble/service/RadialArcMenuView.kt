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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    private val dp = { v: Float -> v * density }

    private val actions = ArcAction.entries
    private val nodeScales = FloatArray(actions.size) { 1f }
    private val nodeScaleSprings = arrayOfNulls<SpringAnimation>(actions.size)
    private val nodeCx = FloatArray(actions.size)
    private val nodeCy = FloatArray(actions.size)
    private val screenLoc = IntArray(2)

    private var anchorScreenX = 0f
    private var anchorScreenY = 0f
    private var anchorX = 0f
    private var anchorY = 0f
    private var fanRight = false
    private var expansion = 0f
    private var activeIndex = -1
    private var pointerX = 0f
    private var pointerY = 0f
    private var hasPointer = false
    private var hasPendingPointer = false
    private var pendingRawX = 0f
    private var pendingRawY = 0f

    private var expansionSpring: SpringAnimation? = null

    private val baseOrbitRadius = dp(96f)
    private val tiltedOrbitRadius = dp(112f)
    private val nodeRadius = dp(24f)
    private val activeNodeScale = 1.24f
    private val minNodeSeparation = 2f * nodeRadius * 1.18f
    private val deadZoneRadius = dp(38f)
    private val maxSelectRadius = dp(195f)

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
    // Use density (not unbounded scaledDensity) so node labels stay cleanly inside 24dp circles.
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECEFF4")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 9.5f * density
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
        textSize = 12f * density
    }

    private val trackPath = Path()
    private val badgeRect = RectF()
    private val iconPath = Path()

    private val expansionProp = object : FloatPropertyCompat<RadialArcMenuView>("expansion") {
        override fun getValue(view: RadialArcMenuView): Float = view.expansion * 100f
        override fun setValue(view: RadialArcMenuView, value: Float) {
            view.expansion = (value / 100f).coerceIn(0f, 1.18f)
            view.invalidate()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (visibility == VISIBLE && width > 0 && height > 0) {
            getLocationOnScreen(screenLoc)
            anchorX = anchorScreenX - screenLoc[0]
            anchorY = anchorScreenY - screenLoc[1]
            recomputeNodeCenters(1f)
            if (hasPendingPointer) {
                updatePointer(pendingRawX, pendingRawY)
            }
        }
    }

    fun showAt(
        bubbleCenterScreenX: Float,
        bubbleCenterScreenY: Float,
        fanToRight: Boolean,
        preservePointer: Boolean = false
    ) {
        anchorScreenX = bubbleCenterScreenX
        anchorScreenY = bubbleCenterScreenY
        fanRight = fanToRight
        if (!preservePointer) {
            activeIndex = -1
            hasPointer = false
            hasPendingPointer = false
            for (i in actions.indices) {
                nodeScaleSprings[i]?.cancel()
                nodeScales[i] = 1f
            }
        }
        visibility = VISIBLE
        getLocationOnScreen(screenLoc)
        anchorX = anchorScreenX - screenLoc[0]
        anchorY = anchorScreenY - screenLoc[1]
        recomputeNodeCenters(1f)

        if (MotionTokens.isReducedMotion(context)) {
            expansion = 1f
            if (preservePointer && hasPendingPointer) {
                updatePointer(pendingRawX, pendingRawY)
            }
            invalidate()
        } else {
            if (!preservePointer || expansion <= 0.01f) {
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
            if (preservePointer && hasPendingPointer) {
                updatePointer(pendingRawX, pendingRawY)
            }
        }
    }

    fun updatePointer(rawX: Float, rawY: Float) {
        pendingRawX = rawX
        pendingRawY = rawY
        hasPendingPointer = true

        if (!isLaidOut || width <= 0 || height <= 0) {
            return
        }

        getLocationOnScreen(screenLoc)
        anchorX = anchorScreenX - screenLoc[0]
        anchorY = anchorScreenY - screenLoc[1]
        pointerX = rawX - screenLoc[0]
        pointerY = rawY - screenLoc[1]
        hasPointer = true

        recomputeNodeCenters(1f)
        val dx = pointerX - anchorX
        val dy = pointerY - anchorY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        val nextIndex = if (dist < deadZoneRadius || dist > maxSelectRadius) {
            -1
        } else {
            val pointerDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            var bestIdx = -1
            var bestDelta = 44f
            for (i in actions.indices) {
                val nDx = nodeCx[i] - anchorX
                val nDy = nodeCy[i] - anchorY
                val nodeDeg = Math.toDegrees(atan2(nDy.toDouble(), nDx.toDouble())).toFloat()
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
                animateNodeScale(nextIndex, activeNodeScale)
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
        hasPendingPointer = false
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

    private fun safeInsets(): RectF {
        val rootInsets = ViewCompat.getRootWindowInsets(this)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val top = rootInsets?.top?.toFloat()?.takeIf { it > 0f } ?: dp(32f)
        val bottom = rootInsets?.bottom?.toFloat()?.takeIf { it > 0f } ?: dp(32f)
        val left = rootInsets?.left?.toFloat()?.takeIf { it > 0f } ?: dp(12f)
        val right = rootInsets?.right?.toFloat()?.takeIf { it > 0f } ?: dp(12f)
        return RectF(left, top, right, bottom)
    }

    private fun baseArcSpec(): Triple<Float, Float, Float> {
        val insets = safeInsets()
        val probeExtent = tiltedOrbitRadius + nodeRadius * activeNodeScale + dp(8f)
        val nearTop = anchorY - probeExtent < insets.top
        val nearBottom = anchorY + probeExtent > height - insets.bottom

        // Keep fanRight strictly inside [-85°, +85°] and !fanRight strictly inside [95°, 265°]
        // so nodes never curve backward behind the docked edge and overlap when clamped.
        return if (fanRight) {
            when {
                nearTop && !nearBottom -> Triple(-12f, 97f, tiltedOrbitRadius)
                nearBottom && !nearTop -> Triple(-85f, 97f, tiltedOrbitRadius)
                else -> Triple(-67.5f, 135f, baseOrbitRadius)
            }
        } else {
            when {
                nearTop && !nearBottom -> Triple(95f, 97f, tiltedOrbitRadius)
                nearBottom && !nearTop -> Triple(168f, 97f, tiltedOrbitRadius)
                else -> Triple(112.5f, 135f, baseOrbitRadius)
            }
        }
    }

    private fun recomputeNodeCenters(scaleFactor: Float) {
        val insets = safeInsets()
        val (startDeg, sweepDeg, targetRadius) = baseArcSpec()
        val radius = targetRadius * scaleFactor
        val pad = nodeRadius * activeNodeScale + dp(8f)
        val minX = insets.left + pad
        val maxX = (width - insets.right - pad).coerceAtLeast(minX)
        val minY = insets.top + pad
        val maxY = (height - insets.bottom - pad).coerceAtLeast(minY)

        for (i in actions.indices) {
            val t = if (actions.size > 1) i.toFloat() / (actions.size - 1).toFloat() else 0.5f
            val angleDeg = if (fanRight) {
                startDeg + t * sweepDeg
            } else {
                // Reverse ordering so OR stays on top and Vault on bottom on both left and right sides.
                startDeg + (1f - t) * sweepDeg
            }
            val angRad = Math.toRadians(angleDeg.toDouble())
            val rawCx = anchorX + (cos(angRad) * radius).toFloat()
            val rawCy = anchorY + (sin(angRad) * radius).toFloat()
            nodeCx[i] = if (width > 0) rawCx.coerceIn(minX, maxX) else rawCx
            nodeCy[i] = if (height > 0) rawCy.coerceIn(minY, maxY) else rawCy
        }

        // Fast pairwise separation pass so clamped/corner nodes never overlap.
        if (width > 0 && height > 0 && actions.size > 1) {
            val minDist = minNodeSeparation * scaleFactor.coerceIn(0.35f, 1.05f)
            val maxPushPasses = 10
            for (pass in 0 until maxPushPasses) {
                var moved = false
                for (i in 0 until actions.size - 1) {
                    for (j in i + 1 until actions.size) {
                        var dx = nodeCx[j] - nodeCx[i]
                        var dy = nodeCy[j] - nodeCy[i]
                        var dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (dist < minDist) {
                            if (dist < 0.01f) {
                                dx = 0f
                                dy = 1f
                                dist = 1f
                            }
                            val push = (minDist - dist) * 0.5f
                            val nx = dx / dist
                            val ny = dy / dist
                            nodeCx[i] = (nodeCx[i] - nx * push).coerceIn(minX, maxX)
                            nodeCy[i] = (nodeCy[i] - ny * push).coerceIn(minY, maxY)
                            nodeCx[j] = (nodeCx[j] + nx * push).coerceIn(minX, maxX)
                            nodeCy[j] = (nodeCy[j] + ny * push).coerceIn(minY, maxY)
                            moved = true
                        }
                    }
                }
                if (!moved) break
            }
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

    private fun shortestAngleDelta(a: Float, b: Float): Float {
        var diff = (a - b) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return diff
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (expansion <= 0.01f) return

        val insets = safeInsets()
        val clamped = expansion.coerceIn(0f, 1f)
        scrimPaint.alpha = (clamped * 110).toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        recomputeNodeCenters(1f)
        var finalMinNodeTop = Float.MAX_VALUE
        var finalMaxNodeBottom = -Float.MAX_VALUE
        var finalMinNodeLeft = Float.MAX_VALUE
        var finalMaxNodeRight = -Float.MAX_VALUE
        for (i in actions.indices) {
            val maxR = nodeRadius * activeNodeScale
            finalMinNodeTop = minOf(finalMinNodeTop, nodeCy[i] - maxR)
            finalMaxNodeBottom = maxOf(finalMaxNodeBottom, nodeCy[i] + maxR)
            finalMinNodeLeft = minOf(finalMinNodeLeft, nodeCx[i] - maxR)
            finalMaxNodeRight = maxOf(finalMaxNodeRight, nodeCx[i] + maxR)
        }

        recomputeNodeCenters(expansion)

        // Draw track rail matching the actual rendered node span (never an unclamped off-screen arc).
        trackPath.reset()
        if (actions.isNotEmpty()) {
            trackPath.moveTo(nodeCx[0], nodeCy[0])
            for (i in 1 until actions.size - 1) {
                val midX = (nodeCx[i] + nodeCx[i + 1]) * 0.5f
                val midY = (nodeCy[i] + nodeCy[i + 1]) * 0.5f
                trackPath.quadTo(nodeCx[i], nodeCy[i], midX, midY)
            }
            val last = actions.size - 1
            if (last >= 1) {
                trackPath.lineTo(nodeCx[last], nodeCy[last])
            }
        }
        trackPaint.alpha = (clamped * 68).toInt()
        canvas.drawPath(trackPath, trackPaint)

        // Anchor dead-zone ring
        canvas.drawCircle(anchorX, anchorY, dp(28f) * clamped, anchorFillPaint)
        canvas.drawCircle(anchorX, anchorY, dp(28f) * clamped, anchorRingPaint)

        // Optional guide ray when thumb is dragging toward an active node
        if (hasPointer && activeIndex in actions.indices) {
            val action = actions[activeIndex]
            rayPaint.color = action.accentColor
            rayPaint.alpha = (clamped * 170).toInt()
            canvas.drawLine(anchorX, anchorY, nodeCx[activeIndex], nodeCy[activeIndex], rayPaint)
        }

        // Draw 4 radial action nodes
        for (i in actions.indices) {
            val action = actions[i]
            val cx = nodeCx[i]
            val cy = nodeCy[i]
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

            // Shrink-to-fit label inside node circle so large font scales never overflow.
            val baseLabelSize = (if (isActive) 9.8f else 9.2f) * density
            labelTextPaint.textSize = baseLabelSize
            val maxLabelWidth = r * 1.65f
            val measuredW = labelTextPaint.measureText(action.shortLabel)
            if (measuredW > maxLabelWidth && measuredW > 0f) {
                labelTextPaint.textSize = (baseLabelSize * (maxLabelWidth / measuredW)).coerceAtLeast(6.5f * density)
            }
            labelTextPaint.color = if (isActive) Color.parseColor("#0E1116") else Color.parseColor("#ECEFF4")
            canvas.drawText(action.shortLabel, cx, cy + dp(12.5f) * clamped, labelTextPaint)
        }

        // Position floating status pill cleanly clear of ALL nodes (never overlapping OR/Vault).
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
        val clearance = dp(16f)

        // Anchor badge vertically from FINAL (expansion = 1f) bounds so it never jumps while opening.
        val aboveTop = finalMinNodeTop - clearance - badgeH
        val belowTop = finalMaxNodeBottom + clearance
        val minAllowedLeft = insets.left + dp(12f)
        val maxAllowedRight = (width - insets.right - dp(12f)).coerceAtLeast(minAllowedLeft + badgeW)

        val badgeCenterX: Float
        val badgeTop: Float
        if (aboveTop >= insets.top + dp(6f)) {
            badgeTop = aboveTop
            badgeCenterX = anchorX.coerceIn(minAllowedLeft + badgeW / 2f, maxAllowedRight - badgeW / 2f)
        } else if (belowTop + badgeH <= height - insets.bottom - dp(6f)) {
            badgeTop = belowTop
            badgeCenterX = anchorX.coerceIn(minAllowedLeft + badgeW / 2f, maxAllowedRight - badgeW / 2f)
        } else {
            // Cramped vertically (e.g., short landscape screen): place cleanly outside the fan & cutouts.
            badgeTop = (anchorY - badgeH / 2f).coerceIn(
                insets.top + dp(6f),
                (height - insets.bottom - badgeH - dp(6f)).coerceAtLeast(insets.top + dp(6f))
            )
            val desiredCenterX = if (fanRight) {
                minOf(anchorX - dp(42f) - badgeW / 2f, finalMinNodeLeft - clearance - badgeW / 2f)
            } else {
                maxOf(anchorX + dp(42f) + badgeW / 2f, finalMaxNodeRight + clearance + badgeW / 2f)
            }
            // If there is no room on the docked edge side, place clear on the opposite side of the fan.
            val fallbackOppositeX = if (fanRight) {
                finalMaxNodeRight + clearance + badgeW / 2f
            } else {
                finalMinNodeLeft - clearance - badgeW / 2f
            }
            val fitsDockedSide = if (fanRight) {
                desiredCenterX - badgeW / 2f >= minAllowedLeft
            } else {
                desiredCenterX + badgeW / 2f <= maxAllowedRight
            }
            badgeCenterX = (if (fitsDockedSide) desiredCenterX else fallbackOppositeX)
                .coerceIn(minAllowedLeft + badgeW / 2f, maxAllowedRight - badgeW / 2f)
        }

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
                iconPath.moveTo(cx - size * 0.65f, cy - size * 0.65f)
                iconPath.lineTo(cx, cy)
                iconPath.lineTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.moveTo(cx + size * 0.05f, cy - size * 0.65f)
                iconPath.lineTo(cx + size * 0.7f, cy)
                iconPath.lineTo(cx + size * 0.05f, cy + size * 0.65f)
                canvas.drawPath(iconPath, iconPaint)
            }
            ArcAction.DOUBT -> {
                canvas.drawCircle(cx, cy, size * 0.78f, iconPaint)
                canvas.drawCircle(cx, cy, size * 0.24f, iconPaint)
            }
            ArcAction.NOTE -> {
                iconPath.moveTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.lineTo(cx + size * 0.45f, cy - size * 0.45f)
                iconPath.moveTo(cx - size * 0.65f, cy + size * 0.65f)
                iconPath.lineTo(cx + size * 0.65f, cy + size * 0.65f)
                canvas.drawPath(iconPath, iconPaint)
            }
            ArcAction.VAULT -> {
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
