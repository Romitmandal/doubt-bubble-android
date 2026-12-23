package com.romit.doubtbubble.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.romit.doubtbubble.R

/**
 * Compact, theme-matched horizontal quick-insert bar for Math/Trig and Chem/Sci Unicode symbols.
 * Inserts directly at the focused EditText cursor position while preserving keyboard focus.
 */
class SymbolsStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class Tab {
        MATH,
        CHEM
    }

    private val density = resources.displayMetrics.density
    private var darkGlassStyle = false
    private var activeTab = Tab.MATH
    private var attachedTarget: EditText? = null
    private var targetProvider: (() -> EditText?)? = null

    private val tabContainer: LinearLayout
    private val tabMath: TextView
    private val tabChem: TextView
    private val dividerView: View
    private val scrollView: HorizontalScrollView
    private val chipsRow: LinearLayout

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padH = dp(4)
        val padV = dp(4)
        setPadding(padH, padV, padH, padV)

        tabContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val innerPad = dp(2)
            setPadding(innerPad, innerPad, innerPad, innerPad)
        }

        tabMath = buildTabView("Math") { selectTab(Tab.MATH) }
        tabChem = buildTabView("Chem") { selectTab(Tab.CHEM) }
        tabContainer.addView(tabMath)
        tabContainer.addView(tabChem)
        addView(
            tabContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        dividerView = View(context).apply {
            val lp = LayoutParams(dp(1), dp(20)).apply {
                marginStart = dp(6)
                marginEnd = dp(4)
            }
            layoutParams = lp
        }
        addView(dividerView)

        scrollView = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isFillViewport = false
            isFocusable = false
            isFocusableInTouchMode = false
        }

        chipsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(4), 0)
        }
        scrollView.addView(
            chipsRow,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )
        addView(
            scrollView,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )

        applyPalette()
        renderSymbols()
    }

    fun attachTarget(editText: EditText) {
        attachedTarget = editText
        targetProvider = null
    }

    fun setTargetProvider(provider: () -> EditText?) {
        targetProvider = provider
    }

    fun setDarkGlassStyle(enabled: Boolean) {
        if (darkGlassStyle == enabled) return
        darkGlassStyle = enabled
        applyPalette()
        renderSymbols()
    }

    fun selectTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        applyTabStyles()
        renderSymbols()
        scrollView.scrollTo(0, 0)
    }

    private fun buildTabView(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            minHeight = dp(28)
            isClickable = true
            isFocusable = false
            setOnClickListener {
                onClick()
                MotionTokens.popView(this, 0.92f)
            }
        }
    }

    private fun applyPalette() {
        val barBg = if (darkGlassStyle) {
            Color.parseColor("#CC0A0F1A")
        } else {
            ContextCompat.getColor(context, R.color.surface_container_low)
        }
        val barStroke = if (darkGlassStyle) {
            Color.parseColor("#2ED0DAE8")
        } else {
            ContextCompat.getColor(context, R.color.card_stroke)
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(barBg)
            setStroke(dp(1), barStroke)
        }

        val trackBg = if (darkGlassStyle) {
            Color.parseColor("#33FFFFFF")
        } else {
            ContextCompat.getColor(context, R.color.chip_bg)
        }
        tabContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(trackBg)
        }

        dividerView.setBackgroundColor(
            if (darkGlassStyle) Color.parseColor("#2EFFFFFF")
            else ContextCompat.getColor(context, R.color.divider_subtle)
        )
        applyTabStyles()
    }

    private fun applyTabStyles() {
        val activeBg = if (darkGlassStyle) {
            Color.parseColor("#2E6BA4FF")
        } else {
            ContextCompat.getColor(context, R.color.primary_container)
        }
        val activeText = if (darkGlassStyle) {
            Color.parseColor("#A8CCFF")
        } else {
            ContextCompat.getColor(context, R.color.on_primary_container)
        }
        val inactiveText = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_secondary)
        } else {
            ContextCompat.getColor(context, R.color.text_secondary)
        }

        val isMath = activeTab == Tab.MATH
        tabMath.background = if (isMath) pillBg(activeBg) else null
        tabMath.setTextColor(if (isMath) activeText else inactiveText)
        tabChem.background = if (!isMath) pillBg(activeBg) else null
        tabChem.setTextColor(if (!isMath) activeText else inactiveText)
    }

    private fun pillBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999).toFloat()
        setColor(color)
    }

    private fun renderSymbols() {
        chipsRow.removeAllViews()
        val symbols = if (activeTab == Tab.MATH) MATH_SYMBOLS else CHEM_SYMBOLS

        val chipBgColor = if (darkGlassStyle) {
            Color.parseColor("#1FE8EEF7")
        } else {
            ContextCompat.getColor(context, R.color.card_surface)
        }
        val chipStrokeColor = if (darkGlassStyle) {
            Color.parseColor("#33D0DAE8")
        } else {
            ContextCompat.getColor(context, R.color.card_stroke)
        }
        val chipTextColor = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_primary)
        } else {
            ContextCompat.getColor(context, R.color.text_primary)
        }
        val rippleColor = if (darkGlassStyle) {
            Color.parseColor("#406BA4FF")
        } else {
            ContextCompat.getColor(context, R.color.ripple_subtle)
        }

        for (symbol in symbols) {
            val contentBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(chipBgColor)
                setStroke(maxOf(1, (0.75f * density).toInt()), chipStrokeColor)
            }
            val maskBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.WHITE)
            }
            val chip = TextView(context).apply {
                text = symbol
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (symbol.length > 2) 12.5f else 14f)
                setTextColor(chipTextColor)
                minWidth = dp(34)
                minHeight = dp(32)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
                isClickable = true
                isFocusable = false
                isSingleLine = true
                setOnClickListener { v ->
                    insertSymbol(symbol)
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    MotionTokens.popView(v, 0.88f)
                }
            }
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, dp(32)).apply {
                marginEnd = dp(5)
            }
            chipsRow.addView(chip, lp)
        }
    }

    private fun insertSymbol(symbol: String) {
        val target = targetProvider?.invoke() ?: attachedTarget ?: return
        val editable = target.text ?: return
        val start = target.selectionStart.coerceAtLeast(0)
        val end = target.selectionEnd.coerceAtLeast(0)
        val minIdx = minOf(start, end).coerceIn(0, editable.length)
        val maxIdx = maxOf(start, end).coerceIn(minIdx, editable.length)
        editable.replace(minIdx, maxIdx, symbol)
        val nextCursor = (minIdx + symbol.length).coerceIn(0, editable.length)
        target.setSelection(nextCursor)
        if (!target.hasFocus()) {
            target.requestFocus()
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        val MATH_SYMBOLS = listOf(
            "θ", "sin θ", "cos θ", "tan θ", "²", "³", "√", "π", "°", "±",
            "×", "÷", "≠", "≤", "≥", "≈", "∞", "⇒", "∴", "∵",
            "∠", "△", "⊥", "∥", "α", "β"
        )

        val CHEM_SYMBOLS = listOf(
            "→", "⇌", "↑", "↓", "Δ", "₂", "₃", "₄", "₅", "₆",
            "₇", "₈", "₉", "₀", "₁", "⁺", "⁻", "Ω", "µ", "λ"
        )
    }
}
