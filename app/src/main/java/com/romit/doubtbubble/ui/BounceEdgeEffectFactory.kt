package com.romit.doubtbubble.ui

import android.graphics.Canvas
import android.widget.EdgeEffect
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import com.romit.doubtbubble.R
import kotlin.math.abs

/**
 * Reusable rubber-band overscroll EdgeEffectFactory for vertical RecyclerViews.
 * Shares ONE SpringAnimation per RecyclerView (tagged on R.id.tag_spring_translation_y)
 * across top and bottom EdgeEffects so opposite-direction pulls never fight each other.
 */
class BounceEdgeEffectFactory : RecyclerView.EdgeEffectFactory() {

    private fun getSharedSpring(recyclerView: RecyclerView): SpringAnimation {
        val existing = recyclerView.getTag(R.id.tag_spring_translation_y) as? SpringAnimation
        if (existing != null) return existing
        return SpringAnimation(recyclerView, SpringAnimation.TRANSLATION_Y).apply {
            spring = SpringForce(0f).apply {
                stiffness = MotionTokens.SPATIAL_STIFFNESS
                dampingRatio = MotionTokens.SPATIAL_DAMPING
            }
            recyclerView.setTag(R.id.tag_spring_translation_y, this)
        }
    }

    override fun createEdgeEffect(recyclerView: RecyclerView, direction: Int): EdgeEffect {
        return object : EdgeEffect(recyclerView.context) {

            override fun onPull(deltaDistance: Float) {
                handlePull(deltaDistance)
            }

            override fun onPull(deltaDistance: Float, displacement: Float) {
                handlePull(deltaDistance)
            }

            private fun handlePull(deltaDistance: Float) {
                if (direction != DIRECTION_TOP && direction != DIRECTION_BOTTOM) return
                if (MotionTokens.isReducedMotion(recyclerView.context)) return

                getSharedSpring(recyclerView).cancel()
                val sign = if (direction == DIRECTION_BOTTOM) -1f else 1f
                val viewHeight = recyclerView.height.coerceAtLeast(1)
                val maxPullPx = viewHeight * MAX_PULL_FRACTION
                val current = recyclerView.translationY
                val pullFactor = (1f - (abs(current) / maxPullPx).coerceIn(0f, 0.85f))
                val deltaPx = sign * viewHeight * deltaDistance * OVERSCROLL_MAGNITUDE * pullFactor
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
                getSharedSpring(recyclerView).apply {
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
                getSharedSpring(recyclerView).apply {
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
                val spring = recyclerView.getTag(R.id.tag_spring_translation_y) as? SpringAnimation
                return spring?.isRunning != true && recyclerView.translationY == 0f
            }
        }
    }

    companion object {
        private const val OVERSCROLL_MAGNITUDE = 0.22f
        private const val FLING_TRANSLATION_MAGNITUDE = 0.30f
        private const val MAX_PULL_FRACTION = 0.14f
    }
}