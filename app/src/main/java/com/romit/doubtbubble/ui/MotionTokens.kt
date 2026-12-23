package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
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

    private val endListeners = java.util.WeakHashMap<SpringAnimation, DynamicAnimation.OnAnimationEndListener>()
    private val cascadeRunnables = java.util.WeakHashMap<RecyclerView, MutableList<Pair<View, Runnable>>>()
    private val cascadeAttached = java.util.WeakHashMap<RecyclerView, Boolean>()

    fun springTo(
        view: View,
        property: DynamicAnimation.ViewProperty,
        finalValue: Float,
        stiffness: Float = SPATIAL_STIFFNESS,
        dampingRatio: Float = SPATIAL_DAMPING,
        onEnd: (() -> Unit)? = null
    ): SpringAnimation? {
        if (isReducedMotion(view.context)) {
            cancelViewSprings(view, property)
            property.setValue(view, finalValue)
            onEnd?.invoke()
            return null
        }
        val tagKey = springTagKeyFor(property)
        val existing = if (tagKey != 0) view.getTag(tagKey) as? SpringAnimation else null
        val anim = existing ?: SpringAnimation(view, property).also {
            if (tagKey != 0) view.setTag(tagKey, it)
        }
        // Remove any previous end listener so reversed animations never trigger stale callbacks.
        endListeners.remove(anim)?.let { prev ->
            anim.removeEndListener(prev)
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
                    if (endListeners[anim] === this) {
                        endListeners.remove(anim)
                    }
                    if (!canceled) onEnd()
                }
            }
            endListeners[anim] = listener
            anim.addEndListener(listener)
        }
        anim.animateToFinalPosition(finalValue)
        return anim
    }

    private fun springTagKeyFor(property: DynamicAnimation.ViewProperty): Int = when (property) {
        DynamicAnimation.SCALE_X -> R.id.tag_spring_scale_x
        DynamicAnimation.SCALE_Y -> R.id.tag_spring_scale_y
        DynamicAnimation.TRANSLATION_X -> R.id.tag_spring_translation_x
        DynamicAnimation.TRANSLATION_Y -> R.id.tag_spring_translation_y
        DynamicAnimation.ROTATION -> R.id.tag_spring_rotation
        DynamicAnimation.ROTATION_Y -> R.id.tag_spring_rotation_y
        DynamicAnimation.ALPHA -> R.id.tag_spring_alpha
        else -> 0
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
    fun attachPressFeedback(
        view: View,
        pressedScale: Float = 0.97f,
        haptic: Boolean = true
    ) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (haptic) {
                        v.performHapticFeedback(
                            HapticFeedbackConstants.CLOCK_TICK,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                        )
                    }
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
        cancelViewSprings(view, DynamicAnimation.SCALE_X, DynamicAnimation.SCALE_Y)
    }

    fun cancelViewSprings(view: View, vararg properties: DynamicAnimation.ViewProperty) {
        for (prop in properties) {
            val tagKey = springTagKeyFor(prop)
            if (tagKey == 0) continue
            val anim = view.getTag(tagKey) as? SpringAnimation ?: continue
            endListeners.remove(anim)?.let { anim.removeEndListener(it) }
            anim.cancel()
        }
    }

    fun cancelAllSprings(view: View) {
        cancelViewSprings(
            view,
            DynamicAnimation.SCALE_X,
            DynamicAnimation.SCALE_Y,
            DynamicAnimation.TRANSLATION_X,
            DynamicAnimation.TRANSLATION_Y,
            DynamicAnimation.ROTATION,
            DynamicAnimation.ROTATION_Y,
            DynamicAnimation.ALPHA
        )
    }

    fun cancelStaggerCascade(recyclerView: RecyclerView) {
        val pending = cascadeRunnables.remove(recyclerView) ?: return
        for ((child, task) in pending) {
            child.removeCallbacks(task)
            cancelViewSprings(child, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
            child.translationY = 0f
            child.alpha = 1f
        }
    }

    fun runStaggerCascade(recyclerView: RecyclerView) {
        cancelStaggerCascade(recyclerView)
        if (isReducedMotion(recyclerView.context)) return
        if (cascadeAttached[recyclerView] != true) {
            cascadeAttached[recyclerView] = true
            recyclerView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    cancelStaggerCascade(recyclerView)
                }
            })
            recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                        cancelStaggerCascade(rv)
                    }
                }
            })
        }
        val density = recyclerView.resources.displayMetrics.density
        val startOffsetY = 14f * density
        recyclerView.post {
            if (!recyclerView.isAttachedToWindow || !recyclerView.isShown) return@post
            val count = minOf(recyclerView.childCount, 8)
            if (count <= 0) return@post
            val list = mutableListOf<Pair<View, Runnable>>()
            cascadeRunnables[recyclerView] = list
            for (i in 0 until count) {
                val child = recyclerView.getChildAt(i) ?: continue
                cancelViewSprings(child, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
                child.translationY = startOffsetY
                child.alpha = 0f
                val delayMs = i * 25L
                val task = Runnable {
                    if (!child.isAttachedToWindow || !recyclerView.isShown) {
                        child.translationY = 0f
                        child.alpha = 1f
                        return@Runnable
                    }
                    springTo(
                        view = child,
                        property = DynamicAnimation.TRANSLATION_Y,
                        finalValue = 0f,
                        stiffness = SPATIAL_STIFFNESS,
                        dampingRatio = SPATIAL_DAMPING
                    )
                    springFade(child, 1f)
                }
                list.add(child to task)
                child.postDelayed(task, delayMs)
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
