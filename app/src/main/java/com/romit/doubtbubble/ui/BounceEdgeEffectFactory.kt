package com.romit.doubtbubble.ui

import android.graphics.Canvas
import android.widget.EdgeEffect
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/**
 * Reusable rubber-band overscroll EdgeEffectFactory for vertical RecyclerViews.
 * Translates the list smoothly on boundary pulls and rebounds with a spatial spring.
 * Cancels any active rebound immediately on new pull to avoid jitter or stuck offsets.
 */
class BounceEdgeEffectFactory : RecyclerView.EdgeEffectFactory() {

    override fun createEdgeEffect(recyclerView: RecyclerView, direction: Int): EdgeEffect {
        return object : EdgeEffect(recyclerView.context) {

            private var reboundAnim: SpringAnimation? = null

            private fun ensureSpring(): SpringAnimation {
                val existing = reboundAnim
                if (existing != null) return existing
                return SpringAnimation(recyclerView, SpringAnimation.TRANSLATION_Y).apply {
                    spring = SpringForce(0f).apply {
                        stiffness = MotionTokens.SPATIAL_STIFFNESS
                        dampingRatio = MotionTokens.SPATIAL_DAMPING
                    }
                    reboundAnim = this
                }
            }

            override fun onPull(deltaDistance: Float) {
                handlePull(deltaDistance)
            }

            override fun onPull(deltaDistance: Float, displacement: Float) {
                handlePull(deltaDistance)
            }

            private fun handlePull(deltaDistance: Float) {
                if (direction != DIRECTION_TOP && direction != DIRECTION_BOTTOM) return
                if (MotionTokens.isReducedMotion(recyclerView.context)) return

                reboundAnim?.cancel()
                val sign = if (direction == DIRECTION_BOTTOM) -1f else 1f
                val maxPullPx = recyclerView.height.coerceAtLeast(1) * MAX_PULL_FRACTION
                val current = recyclerView.translationY
                val pullFactor = (1f - (abs(current) / maxPullPx).coerceIn(0f, 0.85f))
                val deltaPx = sign * recyclerView.width.coerceAtLeast(1) * deltaDistance * OVERSCROLL_MAGNITUDE * pullFactor
                recyclerView.translationY = (current + deltaPx).coerceIn(-maxPullPx, maxPullPx)
            }

            override fun onRelease() {
                super.onRelease()
                if (direction != DIRECTION_TOP && direction != DIRECTION_BOTTOM) return
                if (recyclerView.translationY == 0f) return
                if (MotionTokens.isReducedMotion(recyclerView.context)) {
                    recyclerView.translationY = 0f
                    return
                }
                ensureSpring().apply {
                    cancel()
                    animateToFinalPosition(0f)
                }
            }

            override fun onAbsorb(velocity: Int) {
                super.onAbsorb(velocity)
                if (direction != DIRECTION_TOP && direction != DIRECTION_BOTTOM) return
                if (MotionTokens.isReducedMotion(recyclerView.context)) return

                val sign = if (direction == DIRECTION_BOTTOM) -1f else 1f
                val translationVelocity = sign * velocity * FLING_TRANSLATION_MAGNITUDE
                ensureSpring().apply {
                    cancel()
                    setStartVelocity(translationVelocity)
                    animateToFinalPosition(0f)
                }
            }

            override fun draw(canvas: Canvas?): Boolean {
                // Suppress default stretch/glow draw; rubber-band translation handles feedback.
                return false
            }

            override fun isFinished(): Boolean {
                return reboundAnim?.isRunning != true && recyclerView.translationY == 0f
            }
        }
    }

    companion object {
        private const val OVERSCROLL_MAGNITUDE = 0.28f
        private const val FLING_TRANSLATION_MAGNITUDE = 0.35f
        private const val MAX_PULL_FRACTION = 0.14f
    }
}
