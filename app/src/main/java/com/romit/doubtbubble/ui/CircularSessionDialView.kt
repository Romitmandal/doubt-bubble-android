package com.romit.doubtbubble.ui

import android.animation.ArgbEvaluator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class CircularSessionDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Step { START, END }
    private enum class DragZone { NONE, HOUR, MINUTE, CENTER, AM_PM, OUTSIDE }

    var onSessionConfirmed: ((startMillis: Long, endMillis: Long) -> Unit)? = null
    var onCancelRequested: (() -> Unit)? = null
    var onStepChanged: ((Step) -> Unit)? = null

    private var currentStep: Step = Step.START
    private var startHour12: Int = 6
    private var startMinute: Int = 0
    private var startIsPm: Boolean = true

    private var endHour12: Int = 7
    private var endMinute: Int = 0
    private var endIsPm: Boolean = true
    private var hasUserEditedEnd: Boolean = false

    private var cx = 0f
    private var cy = 0f
    private var maxR = 0f
    private var outerR = 0f
    private var outerStroke = 0f
    private var hourRingR = 0f
    private var hourRingStroke = 0f
    private var centerR = 0f
    private var amPmCenterY = 0f
    private var amPmHitR = 0f

    private var activeZone = DragZone.NONE
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var dialTickSound: DialTickSound? = null
    private var lastStepChangeTimeMs: Long = 0L
    private val argbEvaluator = ArgbEvaluator()
    private val durationTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val outerArcRect = RectF()
    private val moonPath = Path()
    private val cutPath = Path()

    private val outerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#B80B1120")
    }
    private val ringHairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#38FFFFFF")
    }
    private val outerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#4DF97316")
    }
    private val outerProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#F97316")
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66E2E8F0")
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66000000")
    }
    private val thumbOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val thumbInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F97316")
    }

    private val hourRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#E3131B2E")
    }
    private val hourActiveBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#3DF97316")
    }
    private val hourActiveBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#F97316")
    }
    private val hourTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val centerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F5090D16")
    }
    private val centerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val stepLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#94A3B8")
    }
    private val mainTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#64748B")
    }
    private val amPmPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#24FFFFFF")
    }
    private val amPmTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#F8FAFC")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val celestialPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sunRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FBBF24")
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = true
        isHapticFeedbackEnabled = true
        setInitialSession(null, null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureTickSound().warmUp()
    }

    override fun onDetachedFromWindow() {
        lastStepChangeTimeMs = 0L
        dialTickSound?.release()
        dialTickSound = null
        super.onDetachedFromWindow()
    }

    fun setInitialSession(startMillis: Long?, endMillis: Long?) {
        val zone = ZoneId.systemDefault()
        val now = LocalTime.now()
        val startLocal = if (startMillis != null && startMillis > 0L) {
            Instant.ofEpochMilli(startMillis).atZone(zone).toLocalTime()
        } else {
            now
        }
        val endLocal = if (endMillis != null && endMillis > 0L) {
            Instant.ofEpochMilli(endMillis).atZone(zone).toLocalTime()
        } else {
            startLocal.plusHours(1)
        }

        val (sh12, sPm) = from24Hour(startLocal.hour)
        startHour12 = sh12
        startMinute = startLocal.minute
        startIsPm = sPm

        val (eh12, ePm) = from24Hour(endLocal.hour)
        endHour12 = eh12
        endMinute = endLocal.minute
        endIsPm = ePm

        hasUserEditedEnd = (startMillis != null && endMillis != null)
        currentStep = Step.START
        lastStepChangeTimeMs = 0L
        invalidate()
        onStepChanged?.invoke(currentStep)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val metrics = resources.displayMetrics
        val defaultSide = (min(metrics.widthPixels, metrics.heightPixels) * 0.78f).roundToInt()

        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)

        val desiredW = when (wMode) {
            MeasureSpec.EXACTLY -> wSize
            MeasureSpec.AT_MOST -> min(defaultSide, wSize)
            else -> defaultSide
        }
        val desiredH = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> min(defaultSide, hSize)
            else -> defaultSide
        }
        val side = min(desiredW, desiredH).coerceAtLeast(dp(220f).toInt())
        setMeasuredDimension(side, side)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        maxR = min(w, h) / 2f

        outerR = maxR * 0.875f
        outerStroke = maxR * 0.115f
        hourRingR = maxR * 0.585f
        hourRingStroke = maxR * 0.18f
        centerR = maxR * 0.455f
        amPmCenterY = cy + centerR * 0.54f
        amPmHitR = centerR * 0.34f

        outerArcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)

        outerTrackPaint.strokeWidth = outerStroke
        outerHaloPaint.strokeWidth = outerStroke * 1.85f
        outerGlowPaint.strokeWidth = outerStroke * 1.38f
        outerProgressPaint.strokeWidth = outerStroke
        outerProgressPaint.shader = null

        ringHairlinePaint.strokeWidth = dp(1f)
        hourRingPaint.strokeWidth = hourRingStroke
        hourActiveBorderPaint.strokeWidth = dp(1.5f)
        centerBorderPaint.strokeWidth = dp(1.6f)
        sunRayPaint.strokeWidth = dp(1.4f)

        hourTextPaint.textSize = maxR * 0.088f
        stepLabelPaint.textSize = centerR * 0.14f
        subTimePaint.textSize = centerR * 0.128f
        mainTimePaint.textSize = centerR * 0.34f
        durationTextPaint.textSize = centerR * 0.125f
        hintTextPaint.textSize = centerR * 0.118f
        amPmTextPaint.textSize = centerR * 0.17f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (maxR <= 0f) return

        val activeHour12 = if (currentStep == Step.START) startHour12 else endHour12
        val activeMinute = if (currentStep == Step.START) startMinute else endMinute
        val activeIsPm = if (currentStep == Step.START) startIsPm else endIsPm
        val durationMins = computeDurationMinutes()
        val liveAccent = resolveDurationGlowColor(durationMins)

        drawOuterMinuteRing(canvas, activeMinute, liveAccent)
        drawInnerHourRing(canvas, activeHour12, liveAccent)
        drawCenterCircle(canvas, activeHour12, activeMinute, activeIsPm, durationMins, liveAccent)
    }

    private fun drawOuterMinuteRing(canvas: Canvas, minute: Int, liveAccent: Int) {
        outerGlowPaint.color = ColorUtils.setAlphaComponent(liveAccent, 90)
        outerHaloPaint.color = ColorUtils.setAlphaComponent(liveAccent, 38)
        outerProgressPaint.color = liveAccent
        thumbInnerPaint.color = liveAccent

        canvas.drawCircle(cx, cy, outerR, outerTrackPaint)
        canvas.drawCircle(cx, cy, outerR + outerStroke / 2f, ringHairlinePaint)
        canvas.drawCircle(cx, cy, outerR - outerStroke / 2f, ringHairlinePaint)

        val tickR = dp(1.7f)
        for (i in 0 until 12) {
            val angleRad = Math.toRadians((i * 30.0) - 90.0)
            val tx = cx + outerR * cos(angleRad).toFloat()
            val ty = cy + outerR * sin(angleRad).toFloat()
            canvas.drawCircle(tx, ty, tickR, tickPaint)
        }

        val sweepDeg = minute * 6f
        if (sweepDeg > 0f) {
            canvas.save()
            canvas.rotate(-90f, cx, cy)
            canvas.drawArc(outerArcRect, 0f, sweepDeg, false, outerHaloPaint)
            canvas.drawArc(outerArcRect, 0f, sweepDeg, false, outerGlowPaint)
            canvas.drawArc(outerArcRect, 0f, sweepDeg, false, outerProgressPaint)
            canvas.restore()
        }

        val thumbAngleRad = Math.toRadians((minute * 6.0) - 90.0)
        val thumbX = cx + outerR * cos(thumbAngleRad).toFloat()
        val thumbY = cy + outerR * sin(thumbAngleRad).toFloat()
        val thumbRadius = outerStroke * 0.62f

        canvas.drawCircle(thumbX, thumbY + dp(1.5f), thumbRadius * 1.15f, thumbShadowPaint)
        canvas.drawCircle(thumbX, thumbY, thumbRadius, thumbOuterPaint)
        canvas.drawCircle(thumbX, thumbY, thumbRadius * 0.48f, thumbInnerPaint)
    }

    private fun drawInnerHourRing(canvas: Canvas, selectedHour12: Int, liveAccent: Int) {
        hourActiveBgPaint.color = ColorUtils.setAlphaComponent(liveAccent, 64)
        hourActiveBorderPaint.color = liveAccent

        canvas.drawCircle(cx, cy, hourRingR, hourRingPaint)
        canvas.drawCircle(cx, cy, hourRingR + hourRingStroke / 2f, ringHairlinePaint)

        val fm = hourTextPaint.fontMetrics
        val textCenterOffset = -(fm.ascent + fm.descent) / 2f

        for (h in 1..12) {
            val clockDeg = (h % 12) * 30.0 - 90.0
            val rad = Math.toRadians(clockDeg)
            val hx = cx + hourRingR * cos(rad).toFloat()
            val hy = cy + hourRingR * sin(rad).toFloat()

            val isSelected = (h == selectedHour12)
            if (isSelected) {
                val pillR = hourRingStroke * 0.40f
                canvas.drawCircle(hx, hy, pillR, hourActiveBgPaint)
                canvas.drawCircle(hx, hy, pillR, hourActiveBorderPaint)
                hourTextPaint.color = Color.WHITE
            } else {
                hourTextPaint.color = Color.parseColor("#94A3B8")
            }
            canvas.drawText(h.toString(), hx, hy + textCenterOffset, hourTextPaint)
        }
    }

    private fun drawCenterCircle(
        canvas: Canvas,
        hour12: Int,
        minute: Int,
        isPm: Boolean,
        durationMins: Int,
        liveAccent: Int
    ) {
        canvas.drawCircle(cx, cy, centerR, centerFillPaint)
        centerBorderPaint.color = ColorUtils.setAlphaComponent(liveAccent, 185)
        canvas.drawCircle(cx, cy, centerR, centerBorderPaint)

        stepLabelPaint.color = liveAccent
        val stepText = if (currentStep == Step.START) "START" else "END"
        canvas.drawText(stepText, cx, cy - centerR * 0.54f, stepLabelPaint)

        // Exact live range preview (e.g. "8:00 pm → 8:45 pm") while dragging either step
        val rangeText = "${formatCompactTime(startHour12, startMinute, startIsPm)} → ${formatCompactTime(endHour12, endMinute, endIsPm)}"
        val maxPreviewWidth = centerR * 1.66f
        val baseSubSize = centerR * 0.128f
        subTimePaint.textSize = baseSubSize
        val measuredRange = subTimePaint.measureText(rangeText)
        if (measuredRange > maxPreviewWidth && measuredRange > 0f) {
            subTimePaint.textSize = (baseSubSize * (maxPreviewWidth / measuredRange)).coerceAtLeast(dp(8.5f))
        }
        subTimePaint.color = Color.parseColor("#CBD5E1")
        canvas.drawText(rangeText, cx, cy - centerR * 0.34f, subTimePaint)

        val timeText = String.format("%02d:%02d", hour12, minute)
        val mFm = mainTimePaint.fontMetrics
        val mOffset = -(mFm.ascent + mFm.descent) / 2f
        canvas.drawText(timeText, cx, cy - centerR * 0.04f + mOffset, mainTimePaint)

        durationTextPaint.color = liveAccent
        val durationLabel = formatDuration(durationMins)
        val hint = if (currentStep == Step.START) "$durationLabel • Tap → End" else "$durationLabel • Tap → Lock"
        val baseHintSize = centerR * 0.118f
        durationTextPaint.textSize = baseHintSize
        val measuredHint = durationTextPaint.measureText(hint)
        if (measuredHint > maxPreviewWidth && measuredHint > 0f) {
            durationTextPaint.textSize = (baseHintSize * (maxPreviewWidth / measuredHint)).coerceAtLeast(dp(8.5f))
        }
        canvas.drawText(hint, cx, cy + centerR * 0.25f, durationTextPaint)

        drawAmPmToggle(canvas, isPm)
    }

    private fun computeDurationMinutes(): Int {
        val startTotal = to24Hour(startHour12, startIsPm) * 60 + startMinute
        val endTotal = to24Hour(endHour12, endIsPm) * 60 + endMinute
        val diff = if (endTotal > startTotal) endTotal - startTotal else (endTotal + 1440) - startTotal
        return diff.coerceIn(1, 1440)
    }

    private fun resolveDurationGlowColor(durationMins: Int): Int {
        val cyan = Color.parseColor("#38BDF8")     // ≤ 30 min (short focused sprint)
        val blueTeal = Color.parseColor("#60A5FA") // ~45–60 min
        val amber = Color.parseColor("#F5B041")    // ~90–120 min
        val warmOrange = Color.parseColor("#F97316") // ≥ 180 min
        return when {
            durationMins <= 30 -> cyan
            durationMins <= 60 -> {
                val t = (durationMins - 30f) / 30f
                argbEvaluator.evaluate(t, cyan, blueTeal) as Int
            }
            durationMins <= 120 -> {
                val t = (durationMins - 60f) / 60f
                argbEvaluator.evaluate(t, blueTeal, amber) as Int
            }
            else -> {
                val t = ((durationMins - 120f) / 90f).coerceIn(0f, 1f)
                argbEvaluator.evaluate(t, amber, warmOrange) as Int
            }
        }
    }

    private fun formatCompactTime(h12: Int, minute: Int, isPm: Boolean): String {
        val suffix = if (isPm) "pm" else "am"
        return String.format("%d:%02d %s", h12, minute, suffix)
    }

    private fun formatDuration(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    private fun drawAmPmToggle(canvas: Canvas, isPm: Boolean) {
        val pillW = centerR * 0.68f
        val pillH = centerR * 0.30f
        val pillLeft = cx - pillW / 2f
        val pillTop = amPmCenterY - pillH / 2f
        canvas.drawRoundRect(
            pillLeft,
            pillTop,
            pillLeft + pillW,
            pillTop + pillH,
            pillH / 2f,
            pillH / 2f,
            amPmPillPaint
        )

        val iconR = pillH * 0.27f
        val iconCx = cx - pillW * 0.19f
        val iconCy = amPmCenterY

        if (isPm) {
            celestialPaint.color = Color.parseColor("#93C5FD")
            moonPath.reset()
            cutPath.reset()
            val mr = iconR * 1.15f
            moonPath.addCircle(iconCx, iconCy, mr, Path.Direction.CW)
            cutPath.addCircle(iconCx + mr * 0.48f, iconCy - mr * 0.28f, mr * 0.88f, Path.Direction.CW)
            moonPath.op(cutPath, Path.Op.DIFFERENCE)
            canvas.drawPath(moonPath, celestialPaint)
        } else {
            celestialPaint.color = Color.parseColor("#FBBF24")
            canvas.drawCircle(iconCx, iconCy, iconR * 0.72f, celestialPaint)
            val rayInner = iconR * 0.98f
            val rayOuter = iconR * 1.32f
            for (i in 0 until 8) {
                val a = Math.toRadians(i * 45.0)
                val cosA = cos(a).toFloat()
                val sinA = sin(a).toFloat()
                canvas.drawLine(
                    iconCx + rayInner * cosA,
                    iconCy + rayInner * sinA,
                    iconCx + rayOuter * cosA,
                    iconCy + rayOuter * sinA,
                    sunRayPaint
                )
            }
        }

        val label = if (isPm) "PM" else "AM"
        val fm = amPmTextPaint.fontMetrics
        val textOffset = -(fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx + pillW * 0.02f, amPmCenterY + textOffset, amPmTextPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                activeZone = when {
                    dist <= centerR -> {
                        val dAmPm = hypot((x - cx).toDouble(), (y - amPmCenterY).toDouble()).toFloat()
                        if (dAmPm <= amPmHitR) DragZone.AM_PM else DragZone.CENTER
                    }
                    dist <= maxR * 0.745f -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        lastStepChangeTimeMs = 0L
                        updateHourFromPoint(dx, dy)
                        DragZone.HOUR
                    }
                    dist <= maxR * 1.07f -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        lastStepChangeTimeMs = 0L
                        updateMinuteFromPoint(dx, dy)
                        DragZone.MINUTE
                    }
                    else -> DragZone.OUTSIDE
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (activeZone) {
                    DragZone.HOUR -> updateHourFromPoint(dx, dy)
                    DragZone.MINUTE -> updateMinuteFromPoint(dx, dy)
                    DragZone.CENTER, DragZone.AM_PM, DragZone.OUTSIDE -> {
                        if (hypot((x - downX).toDouble(), (y - downY).toDouble()) > touchSlop) {
                            activeZone = DragZone.NONE
                        }
                    }
                    DragZone.NONE -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val moved = hypot((x - downX).toDouble(), (y - downY).toDouble())
                when (activeZone) {
                    DragZone.AM_PM -> {
                        if (moved <= touchSlop) toggleAmPm()
                    }
                    DragZone.CENTER -> {
                        if (moved <= touchSlop) handleCenterTap()
                    }
                    DragZone.OUTSIDE -> {
                        if (moved <= touchSlop) onCancelRequested?.invoke()
                    }
                    else -> Unit
                }
                activeZone = DragZone.NONE
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                activeZone = DragZone.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateHourFromPoint(dx: Float, dy: Float) {
        val deg = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 90.0 + 360.0) % 360.0).toFloat()
        val step = (deg / 30f).roundToInt() % 12
        val newHour12 = if (step == 0) 12 else step

        if (currentStep == Step.START) {
            if (newHour12 != startHour12) {
                startHour12 = newHour12
                syncDefaultEndFromStartIfNeeded()
                triggerStepFeedback(isHour = true)
                invalidate()
            }
        } else {
            if (newHour12 != endHour12) {
                hasUserEditedEnd = true
                endHour12 = newHour12
                triggerStepFeedback(isHour = true)
                invalidate()
            }
        }
    }

    private fun updateMinuteFromPoint(dx: Float, dy: Float) {
        val deg = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 90.0 + 360.0) % 360.0).toFloat()
        val newMinute = (deg / 6f).roundToInt() % 60

        if (currentStep == Step.START) {
            if (newMinute != startMinute) {
                startMinute = newMinute
                syncDefaultEndFromStartIfNeeded()
                triggerStepFeedback(isHour = false)
                invalidate()
            }
        } else {
            if (newMinute != endMinute) {
                hasUserEditedEnd = true
                endMinute = newMinute
                triggerStepFeedback(isHour = false)
                invalidate()
            }
        }
    }

    private fun toggleAmPm() {
        if (currentStep == Step.START) {
            startIsPm = !startIsPm
            syncDefaultEndFromStartIfNeeded()
        } else {
            hasUserEditedEnd = true
            endIsPm = !endIsPm
        }
        triggerTickHaptic()
        invalidate()
    }

    private fun handleCenterTap() {
        if (currentStep == Step.START) {
            syncDefaultEndFromStartIfNeeded()
            currentStep = Step.END
            lastStepChangeTimeMs = 0L
            triggerTickHaptic()
            invalidate()
            onStepChanged?.invoke(currentStep)
        } else {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val (startMs, endMs) = buildResolvedTimestamps()
            onSessionConfirmed?.invoke(startMs, endMs)
        }
    }

    private fun syncDefaultEndFromStartIfNeeded() {
        if (!hasUserEditedEnd) {
            val start24 = to24Hour(startHour12, startIsPm)
            val endLocal = LocalTime.of(start24, startMinute).plusHours(1)
            val (eh12, ePm) = from24Hour(endLocal.hour)
            endHour12 = eh12
            endMinute = endLocal.minute
            endIsPm = ePm
        }
    }

    private fun buildResolvedTimestamps(): Pair<Long, Long> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val sLocal = LocalTime.of(to24Hour(startHour12, startIsPm), startMinute)
        val eLocal = LocalTime.of(to24Hour(endHour12, endIsPm), endMinute)

        val startZdt = ZonedDateTime.of(today, sLocal, zone)
        val endDate = if (!eLocal.isAfter(sLocal)) today.plusDays(1) else today
        val endZdt = ZonedDateTime.of(endDate, eLocal, zone)

        return startZdt.toInstant().toEpochMilli() to endZdt.toInstant().toEpochMilli()
    }

    private fun ensureTickSound(): DialTickSound {
        return dialTickSound ?: DialTickSound(context.applicationContext).also {
            dialTickSound = it
        }
    }

    private fun triggerStepFeedback(isHour: Boolean) {
        triggerTickHaptic()

        val now = SystemClock.elapsedRealtime()
        val rawDelta = if (lastStepChangeTimeMs > 0L) now - lastStepChangeTimeMs else 300L
        lastStepChangeTimeMs = now

        val deltaTimeMs = rawDelta.coerceIn(20L, 300L)
        val speed = ((250f - deltaTimeMs) / (250f - 35f)).coerceIn(0f, 1f)

        val volume = 0.50f + speed * (1.0f - 0.50f)
        val pitchRate = 0.85f + speed * (1.25f - 0.85f)

        val sound = ensureTickSound()
        if (isHour) {
            sound.playTock(volume, pitchRate)
        } else {
            sound.playTick(volume, pitchRate)
        }
    }

    private fun triggerTickHaptic() {
        performHapticFeedback(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )
    }

    private fun from24Hour(hour24: Int): Pair<Int, Boolean> {
        val isPm = hour24 >= 12
        val h12 = when (val mod = hour24 % 12) {
            0 -> 12
            else -> mod
        }
        return h12 to isPm
    }

    private fun to24Hour(hour12: Int, isPm: Boolean): Int {
        val base = hour12 % 12
        return if (isPm) base + 12 else base
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
