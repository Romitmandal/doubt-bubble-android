package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.romit.doubtbubble.R

/**
 * M3 Expressive motion physics presets shared across views, cards, dialogs, and overlays.
 * - Spatial springs are gently underdamped for physical movement, scaling, and expansion.
 * - Effects springs are critically damped (zero overshoot) for alpha/color/tint transitions.
 */
object MotionTokens {

    const val SPATIAL_STIFFNESS = 380f
    const val SPATIAL_DAMPING = 0.72f

    const val SNAPPY_STIFFNESS = 650f
    const val SNAPPY_DAMPING = 0.68f

    const val EFFECTS_STIFFNESS = 600f
    const val EFFECTS_DAMPING = SpringForce.DAMPING_RATIO_NO_BOUNCY

    fun isReducedMotion(context: Context): Boolean {
        return try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Exception) {
            false
        }
    }

    fun spatialForce(
        stiffness: Float = SPATIAL_STIFFNESS,
        dampingRatio: Float = SPATIAL_DAMPING
    ): SpringForce = SpringForce().apply {
        this.stiffness = stiffness
        this.dampingRatio = dampingRatio
    }

    fun effectsForce(
        stiffness: Float = EFFECTS_STIFFNESS
    ): SpringForce = SpringForce().apply {
        this.stiffness = stiffness
        this.dampingRatio = EFFECTS_DAMPING
    }

    fun springTo(
        view: View,
        property: DynamicAnimation.ViewProperty,
        finalValue: Float,
        stiffness: Float = SPATIAL_STIFFNESS,
        dampingRatio: Float = SPATIAL_DAMPING,
        onEnd: (() -> Unit)? = null
    ): SpringAnimation? {
        if (isReducedMotion(view.context)) {
            property.setValue(view, finalValue)
            onEnd?.invoke()
            return null
        }
        val tagKey = when (property) {
            DynamicAnimation.SCALE_X -> R.id.tag_spring_scale_x
            DynamicAnimation.SCALE_Y -> R.id.tag_spring_scale_y
            DynamicAnimation.TRANSLATION_X -> R.id.tag_spring_translation_x
            DynamicAnimation.TRANSLATION_Y -> R.id.tag_spring_translation_y
            DynamicAnimation.ROTATION -> R.id.tag_spring_rotation
            DynamicAnimation.ROTATION_Y -> R.id.tag_spring_rotation_y
            DynamicAnimation.ALPHA -> R.id.tag_spring_alpha
            else -> 0
        }
        val existing = if (tagKey != 0) view.getTag(tagKey) as? SpringAnimation else null
        val anim = existing ?: SpringAnimation(view, property).also {
            if (tagKey != 0) view.setTag(tagKey, it)
        }
        anim.spring = SpringForce(finalValue).apply {
            this.stiffness = stiffness
            this.dampingRatio = dampingRatio
        }
        if (onEnd != null) {
            val listener = object : DynamicAnimation.OnAnimationEndListener {
                override fun onAnimationEnd(
                    animation: DynamicAnimation<*>?,
                    canceled: Boolean,
                    value: Float,
                    velocity: Float
                ) {
                    anim.removeEndListener(this)
                    if (!canceled) onEnd()
                }
            }
            anim.addEndListener(listener)
        }
        anim.animateToFinalPosition(finalValue)
        return anim
    }

    fun springRotate(view: View, degrees: Float) {
        springTo(
            view = view,
            property = DynamicAnimation.ROTATION,
            finalValue = degrees,
            stiffness = SPATIAL_STIFFNESS,
            dampingRatio = SPATIAL_DAMPING
        )
    }

    fun springFade(view: View, targetAlpha: Float, onEnd: (() -> Unit)? = null) {
        springTo(
            view = view,
            property = DynamicAnimation.ALPHA,
            finalValue = targetAlpha,
            stiffness = EFFECTS_STIFFNESS,
            dampingRatio = EFFECTS_DAMPING,
            onEnd = onEnd
        )
    }

    fun popView(view: View, fromScale: Float = 0.91f) {
        if (isReducedMotion(view.context)) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.scaleX = fromScale
        view.scaleY = fromScale
        springTo(view, DynamicAnimation.SCALE_X, 1f, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
        springTo(view, DynamicAnimation.SCALE_Y, 1f, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachPressFeedback(view: View, pressedScale: Float = 0.97f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    springTo(v, DynamicAnimation.SCALE_X, pressedScale, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
                    springTo(v, DynamicAnimation.SCALE_Y, pressedScale, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    springTo(v, DynamicAnimation.SCALE_X, 1f, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
                    springTo(v, DynamicAnimation.SCALE_Y, 1f, SNAPPY_STIFFNESS, SNAPPY_DAMPING)
                }
            }
            false
        }
    }

    fun cancelScaleSprings(view: View) {
        (view.getTag(R.id.tag_spring_scale_x) as? SpringAnimation)?.cancel()
        (view.getTag(R.id.tag_spring_scale_y) as? SpringAnimation)?.cancel()
    }

    fun runStaggerCascade(recyclerView: androidx.recyclerview.widget.RecyclerView) {
        if (isReducedMotion(recyclerView.context)) return
        val density = recyclerView.resources.displayMetrics.density
        val startOffsetY = 18f * density
        recyclerView.post {
            val count = minOf(recyclerView.childCount, 8)
            for (i in 0 until count) {
                val child = recyclerView.getChildAt(i) ?: continue
                child.translationY = startOffsetY
                child.alpha = 0f
                val delayMs = i * 35L
                child.postDelayed({
                    if (!child.isAttachedToWindow) {
                        child.translationY = 0f
                        child.alpha = 1f
                        return@postDelayed
                    }
                    springTo(
                        view = child,
                        property = DynamicAnimation.TRANSLATION_Y,
                        finalValue = 0f,
                        stiffness = SPATIAL_STIFFNESS,
                        dampingRatio = SPATIAL_DAMPING
                    )
                    springFade(child, 1f)
                }, delayMs)
            }
        }
    }

    fun <T> createFloatAnimation(
        target: T,
        property: FloatPropertyCompat<T>,
        finalValue: Float,
        stiffness: Float = SPATIAL_STIFFNESS,
        dampingRatio: Float = SPATIAL_DAMPING
    ): SpringAnimation = SpringAnimation(target, property).apply {
        spring = SpringForce(finalValue).apply {
            this.stiffness = stiffness
            this.dampingRatio = dampingRatio
        }
    }
}