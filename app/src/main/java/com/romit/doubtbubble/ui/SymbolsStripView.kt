package com.romit.doubtbubble.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.romit.doubtbubble.R
import com.romit.doubtbubble.model.RichTextDocument
import com.romit.doubtbubble.model.RichTextMarkup

/**
 * Compact, theme-matched horizontal bar for inline formatting (Bold, Underline, 4 text colors)
 * plus Math/Trig and Chem/Sci Unicode symbols.
 * Operates directly on the focused EditText cursor/selection while preserving keyboard focus.
 */
class SymbolsStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class Tab {
        FORMAT,
        MATH,
        CHEM
    }

    private data class ColorAction(
        val label: String,
        val colorName: RichTextMarkup.ColorName,
        val tagName: String,
        val darkColor: Int,
        val lightColor: Int
    )

    private val density = resources.displayMetrics.density
    private var darkGlassStyle = false
    private var activeTab = Tab.FORMAT
    private var attachedTarget: EditText? = null
    private var targetProvider: (() -> EditText?)? = null
    private var boldButtonView: TextView? = null
    private var underlineButtonView: TextView? = null
    private val colorDotButtons = mutableMapOf<RichTextMarkup.ColorName, FrameLayout>()
    private val colorDotInnerViews = mutableMapOf<RichTextMarkup.ColorName, View>()

    private val tabContainer: LinearLayout
    private val tabFormat: TextView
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

        tabFormat = buildTabView("Format") { selectTab(Tab.FORMAT) }
        tabMath = buildTabView("Math") { selectTab(Tab.MATH) }
        tabChem = buildTabView("Chem") { selectTab(Tab.CHEM) }
        tabContainer.addView(tabFormat)
        tabContainer.addView(tabMath)
        tabContainer.addView(tabChem)
        addView(
            tabContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        dividerView = View(context).apply {
            val lp = LayoutParams(dp(1), dp(20)).apply {
                marginStart = dp(5)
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
        renderContent()
    }

    fun attachTarget(editText: EditText) {
        attachedTarget = editText
        targetProvider = null
        refreshActiveStates()
    }

    fun setTargetProvider(provider: () -> EditText?) {
        attachedTarget = null
        targetProvider = provider
        refreshActiveStates()
    }

    fun refreshActiveStates() {
        val target = targetProvider?.invoke() ?: attachedTarget
        val style = RichTextEditorController.get(target)?.currentActiveStyle()
            ?: RichTextDocument.ActiveStyle()
        applyActiveFormatIndicators(style)
    }

    fun setDarkGlassStyle(enabled: Boolean) {
        if (darkGlassStyle == enabled) return
        darkGlassStyle = enabled
        applyPalette()
        renderContent()
    }

    fun selectTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        applyTabStyles()
        renderContent()
        scrollView.scrollTo(0, 0)
    }

    private fun buildTabView(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            minHeight = dp(28)
            isSingleLine = true
            isClickable = true
            isFocusable = false
            setOnClickListener {
                onClick()
                MotionTokens.popView(this, 0.92f)
            }
        }
    }

    private fun applyPalette() {
        val palette = AppThemeManager.palette(context)
        val barBg = if (darkGlassStyle) {
            Color.parseColor("#CC0A0F1A")
        } else {
            palette.surfaceLow
        }
        val barStroke = if (darkGlassStyle) {
            Color.parseColor("#2ED0DAE8")
        } else {
            Color.TRANSPARENT
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(barBg)
            if (darkGlassStyle) setStroke(dp(1), barStroke)
        }

        val trackBg = if (darkGlassStyle) {
            Color.parseColor("#33FFFFFF")
        } else {
            palette.chipBg
        }
        tabContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(trackBg)
        }

        dividerView.setBackgroundColor(
            if (darkGlassStyle) Color.parseColor("#2EFFFFFF")
            else palette.divider
        )
        applyTabStyles()
    }

    private fun applyTabStyles() {
        val palette = AppThemeManager.palette(context)
        val darkAccent = AppThemeManager.accentPrimary(palette.accent, isDark = true)
        val activeBg = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.setAlphaComponent(darkAccent, 56)
        } else {
            palette.primaryContainer
        }
        val activeText = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.blendARGB(darkAccent, Color.WHITE, 0.45f)
        } else {
            palette.onPrimaryContainer
        }
        val inactiveText = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_secondary)
        } else {
            palette.textSecondary
        }

        val pairs = listOf(
            tabFormat to (activeTab == Tab.FORMAT),
            tabMath to (activeTab == Tab.MATH),
            tabChem to (activeTab == Tab.CHEM)
        )
        for ((tabView, selected) in pairs) {
            tabView.background = if (selected) pillBg(activeBg) else null
            tabView.setTextColor(if (selected) activeText else inactiveText)
        }
    }

    private fun pillBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999).toFloat()
        setColor(color)
    }

    private fun renderContent() {
        boldButtonView = null
        underlineButtonView = null
        colorDotButtons.clear()
        colorDotInnerViews.clear()
        chipsRow.removeAllViews()
        when (activeTab) {
            Tab.FORMAT -> renderFormatControls()
            Tab.MATH -> renderSymbols(MATH_SYMBOLS)
            Tab.CHEM -> renderSymbols(CHEM_SYMBOLS)
        }
    }

    private fun renderFormatControls() {
        val palette = AppThemeManager.palette(context)
        val chipBgColor = if (darkGlassStyle) {
            Color.parseColor("#1FE8EEF7")
        } else {
            palette.card
        }
        val chipStrokeColor = if (darkGlassStyle) {
            Color.parseColor("#33D0DAE8")
        } else {
            palette.stroke
        }
        val chipTextColor = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_primary)
        } else {
            palette.textPrimary
        }
        val rippleColor = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.setAlphaComponent(
                AppThemeManager.accentPrimary(palette.accent, isDark = true),
                68
            )
        } else {
            palette.rippleSubtle
        }
        val isDarkPalette = darkGlassStyle || palette.isDark

        // Bold (B)
        val boldBtn = buildFormatTextButton(
            label = "B",
            contentDesc = "Bold text",
            bold = true,
            underline = false,
            chipBgColor = chipBgColor,
            chipStrokeColor = chipStrokeColor,
            chipTextColor = chipTextColor,
            rippleColor = rippleColor
        ) {
            toggleBoldAction()
        }
        boldButtonView = boldBtn
        chipsRow.addView(
            boldBtn,
            LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(3) }
        )

        // Underline (U)
        val underlineBtn = buildFormatTextButton(
            label = "U",
            contentDesc = "Underline text",
            bold = false,
            underline = true,
            chipBgColor = chipBgColor,
            chipStrokeColor = chipStrokeColor,
            chipTextColor = chipTextColor,
            rippleColor = rippleColor
        ) {
            toggleUnderlineAction()
        }
        underlineButtonView = underlineBtn
        chipsRow.addView(
            underlineBtn,
            LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
        )

        // 4 Color Dots (Red, Green, Yellow, Blue)
        for ((index, action) in COLOR_ACTIONS.withIndex()) {
            val dotColor = if (isDarkPalette) action.darkColor else action.lightColor
            val (btn, dotView) = buildColorDotButton(
                dotColor = dotColor,
                contentDesc = "${action.label} text color",
                chipBgColor = chipBgColor,
                chipStrokeColor = chipStrokeColor,
                rippleColor = rippleColor
            ) {
                toggleColorAction(action)
            }
            colorDotButtons[action.colorName] = btn
            colorDotInnerViews[action.colorName] = dotView
            val lp = LayoutParams(dp(26), dp(26)).apply {
                if (index < COLOR_ACTIONS.lastIndex) marginEnd = dp(3)
            }
            chipsRow.addView(btn, lp)
        }
        refreshActiveStates()
    }

    private fun buildFormatTextButton(
        label: String,
        contentDesc: String,
        bold: Boolean,
        underline: Boolean,
        chipBgColor: Int,
        chipStrokeColor: Int,
        chipTextColor: Int,
        rippleColor: Int,
        onClick: () -> Unit
    ): TextView {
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
        return TextView(context).apply {
            text = label
            contentDescription = contentDesc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(chipTextColor)
            setTypeface(typeface, if (bold) Typeface.BOLD else Typeface.NORMAL)
            if (underline) {
                paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            }
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
            isClickable = true
            isFocusable = false
            setOnClickListener { v ->
                onClick()
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                MotionTokens.popView(v, 0.88f)
            }
        }
    }

    private fun buildColorDotButton(
        dotColor: Int,
        contentDesc: String,
        chipBgColor: Int,
        chipStrokeColor: Int,
        rippleColor: Int,
        onClick: () -> Unit
    ): Pair<FrameLayout, View> {
        val contentBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(chipBgColor)
            setStroke(maxOf(1, (0.75f * density).toInt()), chipStrokeColor)
        }
        val maskBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
                setStroke(maxOf(1, (1f * density).toInt()), Color.argb(65, 255, 255, 255))
            }
            isFocusable = false
            isClickable = false
        }
        val wrapper = FrameLayout(context).apply {
            this.contentDescription = contentDesc
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
            isClickable = true
            isFocusable = false
            addView(
                dot,
                FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER)
            )
            setOnClickListener { v ->
                onClick()
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                MotionTokens.popView(v, 0.86f)
            }
        }
        return wrapper to dot
    }

    private fun applyActiveFormatIndicators(style: RichTextDocument.ActiveStyle) {
        if (activeTab != Tab.FORMAT) return
        val palette = AppThemeManager.palette(context)
        val darkAccent = AppThemeManager.accentPrimary(palette.accent, isDark = true)
        val isDarkPalette = darkGlassStyle || palette.isDark

        val inactiveBg = if (darkGlassStyle) Color.parseColor("#1FE8EEF7") else palette.card
        val inactiveStroke = if (darkGlassStyle) Color.parseColor("#33D0DAE8") else palette.stroke
        val inactiveText = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_primary)
        } else {
            palette.textPrimary
        }
        val activeBg = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.setAlphaComponent(darkAccent, 86)
        } else {
            palette.primaryContainer
        }
        val activeStroke = if (darkGlassStyle) darkAccent else palette.primary
        val activeText = if (darkGlassStyle) Color.WHITE else palette.onPrimaryContainer
        val rippleColor = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.setAlphaComponent(darkAccent, 68)
        } else {
            palette.rippleSubtle
        }

        fun styleToggleButton(btn: TextView?, active: Boolean) {
            if (btn == null) return
            val contentBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(if (active) activeBg else inactiveBg)
                setStroke(
                    if (active) maxOf(2, (1.5f * density).toInt()) else maxOf(1, (0.75f * density).toInt()),
                    if (active) activeStroke else inactiveStroke
                )
            }
            val maskBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.WHITE)
            }
            btn.background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
            btn.setTextColor(if (active) activeText else inactiveText)
        }

        styleToggleButton(boldButtonView, style.bold)
        styleToggleButton(underlineButtonView, style.underline)

        val ringColor = if (darkGlassStyle) Color.WHITE else palette.textPrimary
        for (action in COLOR_ACTIONS) {
            val wrapper = colorDotButtons[action.colorName] ?: continue
            val dot = colorDotInnerViews[action.colorName] ?: continue
            val isSelected = style.color == action.colorName
            val dotColor = if (isDarkPalette) action.darkColor else action.lightColor
            val contentBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isSelected) androidx.core.graphics.ColorUtils.setAlphaComponent(dotColor, 64) else inactiveBg)
                setStroke(
                    if (isSelected) maxOf(2, (2f * density).toInt()) else maxOf(1, (0.75f * density).toInt()),
                    if (isSelected) ringColor else inactiveStroke
                )
            }
            val maskBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            wrapper.background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
            dot.scaleX = if (isSelected) 1.12f else 1f
            dot.scaleY = if (isSelected) 1.12f else 1f
        }
    }

    private fun renderSymbols(symbols: List<String>) {
        val palette = AppThemeManager.palette(context)
        val chipBgColor = if (darkGlassStyle) {
            Color.parseColor("#1FE8EEF7")
        } else {
            palette.card
        }
        val chipStrokeColor = if (darkGlassStyle) {
            Color.parseColor("#33D0DAE8")
        } else {
            palette.stroke
        }
        val chipTextColor = if (darkGlassStyle) {
            ContextCompat.getColor(context, R.color.viewer_text_primary)
        } else {
            palette.textPrimary
        }
        val rippleColor = if (darkGlassStyle) {
            androidx.core.graphics.ColorUtils.setAlphaComponent(
                AppThemeManager.accentPrimary(palette.accent, isDark = true),
                68
            )
        } else {
            palette.rippleSubtle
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
                minHeight = dp(30)
                setPadding(dp(9), dp(3), dp(9), dp(3))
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
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(5)
            }
            chipsRow.addView(chip, lp)
        }
    }

    private fun toggleBoldAction() {
        val target = targetProvider?.invoke() ?: attachedTarget ?: return
        val controller = RichTextEditorController.get(target)
        if (controller != null) {
            controller.toggleBold()
            refreshActiveStates()
        } else {
            SolutionTextFormatter.wrapSelection(target, "**", "**")
        }
    }

    private fun toggleUnderlineAction() {
        val target = targetProvider?.invoke() ?: attachedTarget ?: return
        val controller = RichTextEditorController.get(target)
        if (controller != null) {
            controller.toggleUnderline()
            refreshActiveStates()
        } else {
            SolutionTextFormatter.wrapSelection(target, "__", "__")
        }
    }

    private fun toggleColorAction(action: ColorAction) {
        val target = targetProvider?.invoke() ?: attachedTarget ?: return
        val controller = RichTextEditorController.get(target)
        if (controller != null) {
            controller.toggleColor(action.colorName)
            refreshActiveStates()
        } else {
            SolutionTextFormatter.wrapSelection(target, "[${action.tagName}]", "[/${action.tagName}]")
        }
    }

    private fun insertSymbol(symbol: String) {
        val target = targetProvider?.invoke() ?: attachedTarget ?: return
        val editable = target.text ?: return
        val rawStart = target.selectionStart
        val rawEnd = target.selectionEnd
        val start = if (rawStart < 0 || rawEnd < 0) editable.length else rawStart.coerceAtLeast(0)
        val end = if (rawStart < 0 || rawEnd < 0) editable.length else rawEnd.coerceAtLeast(0)
        val minIdx = minOf(start, end).coerceIn(0, editable.length)
        val maxIdx = maxOf(start, end).coerceIn(minIdx, editable.length)
        editable.replace(minIdx, maxIdx, symbol)
        val nextCursor = (minIdx + symbol.length).coerceIn(0, editable.length)
        target.setSelection(nextCursor)
        refreshActiveStates()
        if (!target.hasFocus()) {
            target.requestFocus()
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private val COLOR_ACTIONS = listOf(
            ColorAction("Red", RichTextMarkup.ColorName.RED, "red", SolutionTextFormatter.DARK_PALETTE.red, SolutionTextFormatter.LIGHT_PALETTE.red),
            ColorAction("Green", RichTextMarkup.ColorName.GREEN, "green", SolutionTextFormatter.DARK_PALETTE.green, SolutionTextFormatter.LIGHT_PALETTE.green),
            ColorAction("Yellow", RichTextMarkup.ColorName.YELLOW, "yellow", SolutionTextFormatter.DARK_PALETTE.yellow, SolutionTextFormatter.LIGHT_PALETTE.yellow),
            ColorAction("Blue", RichTextMarkup.ColorName.BLUE, "blue", SolutionTextFormatter.DARK_PALETTE.blue, SolutionTextFormatter.LIGHT_PALETTE.blue)
        )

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
