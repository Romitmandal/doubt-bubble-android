package com.romit.doubtbubble.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure Canvas non-interactive micro-spark / confetti burst overlay.
 * Stays GONE when idle and cancels cleanly when detached.
 */
class ConfettiBurstView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val size: Float,
        val color: Int,
        var angle: Float,
        val spin: Float,
        val isRect: Boolean,
        val maxLifeMs: Float,
        var ageMs: Float = 0f
    )

    private val density = resources.displayMetrics.density
    private val particles = mutableListOf<Particle>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val myLoc = IntArray(2)
    private var animator: ValueAnimator? = null
    private var lastFrameMs = 0L

    private val palette = intArrayOf(
        Color.parseColor("#63D69A"),
        Color.parseColor("#76A9FA"),
        Color.parseColor("#A78BFA"),
        Color.parseColor("#F6BC73"),
        Color.parseColor("#7FD6CE"),
        Color.parseColor("#ECEFF4")
    )

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun burstFromView(anchor: View, count: Int = 20) {
        if (!anchor.isAttachedToWindow || MotionTokens.isReducedMotion(context)) return
        val anchorLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        getLocationInWindow(myLoc)
        val cx = (anchorLoc[0] - myLoc[0]) + anchor.width / 2f
        val cy = (anchorLoc[1] - myLoc[1]) + anchor.height / 2f
        burstAtLocal(cx, cy, count)
    }

    fun burstAtScreen(screenX: Float, screenY: Float, count: Int = 20) {
        if (MotionTokens.isReducedMotion(context)) return
        getLocationInWindow(myLoc)
        burstAtLocal(screenX - myLoc[0], screenY - myLoc[1], count)
    }

    private fun burstAtLocal(cx: Float, cy: Float, count: Int) {
        if (MotionTokens.isReducedMotion(context)) return
        val safeCount = count.coerceIn(8, 36)
        val rng = Random(System.nanoTime())
        for (i in 0 until safeCount) {
            val baseAngle = (Math.PI * 2.0 * i) / safeCount
            val jitter = (rng.nextFloat() - 0.5f) * 0.48f
            val angle = baseAngle + jitter
            val speed = (140f + rng.nextFloat() * 190f) * density
            particles.add(
                Particle(
                    x = cx,
                    y = cy,
                    vx = (cos(angle) * speed).toFloat(),
                    vy = (sin(angle) * speed).toFloat() - 95f * density,
                    size = (3.5f + rng.nextFloat() * 3.5f) * density,
                    color = palette[i % palette.size],
                    angle = rng.nextFloat() * 360f,
                    spin = (rng.nextFloat() - 0.5f) * 480f,
                    isRect = i % 3 != 0,
                    maxLifeMs = 540f + rng.nextFloat() * 160f
                )
            )
        }
        visibility = VISIBLE
        startLoopIfNeeded()
    }

    private fun startLoopIfNeeded() {
        if (animator?.isRunning == true) return
        lastFrameMs = System.nanoTime() / 1_000_000L
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = System.nanoTime() / 1_000_000L
                val dtMs = (now - lastFrameMs).coerceIn(1L, 48L).toFloat()
                lastFrameMs = now
                val dt = dtMs / 1000f
                val gravity = 560f * density
                val drag = 0.96.pow(dt * 60.0).toFloat()

                val it = particles.iterator()
                while (it.hasNext()) {
                    val p = it.next()
                    p.ageMs += dtMs
                    if (p.ageMs >= p.maxLifeMs) {
                        it.remove()
                        continue
                    }
                    p.vx *= drag
                    p.vy = p.vy * drag + gravity * dt
                    p.x += p.vx * dt
                    p.y += p.vy * dt
                    p.angle += p.spin * dt
                }
                if (particles.isEmpty()) {
                    cancel()
                    visibility = GONE
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (particles.isEmpty()) return
        for (p in particles) {
            val t = (p.ageMs / p.maxLifeMs).coerceIn(0f, 1f)
            val alpha = ((1f - t * t) * 255f).toInt().coerceIn(0, 255)
            paint.color = p.color
            paint.alpha = alpha
            canvas.save()
            canvas.translate(p.x, p.y)
            canvas.rotate(p.angle)
            if (p.isRect) {
                val hw = p.size * 0.7f
                val hh = p.size * 0.42f
                rect.set(-hw, -hh, hw, hh)
                canvas.drawRoundRect(rect, hh * 0.4f, hh * 0.4f, paint)
            } else {
                canvas.drawCircle(0f, 0f, p.size * 0.48f, paint)
            }
            canvas.restore()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        particles.clear()
        visibility = GONE
        super.onDetachedFromWindow()
    }
}
