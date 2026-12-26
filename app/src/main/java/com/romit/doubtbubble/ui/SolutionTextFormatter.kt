package com.romit.doubtbubble.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.widget.EditText
import com.romit.doubtbubble.model.RichTextMarkup
import java.util.Locale

/**
 * Lightweight, offline inline formatter for doubt & solution study notes.
 * Delegates parsing and editing token management to pure-Kotlin [RichTextMarkup]
 * so display views, search, copy/share, and JVM unit tests share a single contract.
 */
object SolutionTextFormatter {

    data class Palette(
        val red: Int,
        val green: Int,
        val yellow: Int,
        val blue: Int
    )

    val DARK_PALETTE = Palette(
        red = Color.parseColor("#FF8A8A"),
        green = Color.parseColor("#5CE0A0"),
        yellow = Color.parseColor("#FFD166"),
        blue = Color.parseColor("#82B4FF")
    )

    val LIGHT_PALETTE = Palette(
        red = Color.parseColor("#C62828"),
        green = Color.parseColor("#147A4B"),
        yellow = Color.parseColor("#9A6700"),
        blue = Color.parseColor("#1F5FD6")
    )

    private val STUDY_PREFIX_REGEX = Regex(
        pattern = "(?im)^[ \\t]*(?:•|-|\\*)?[ \\t]*(MCQ\\s+Shortcut|Final\\s+Answer|Key\\s+Formula|Silly\\s+Mistake|Shortcut|Trick|Exact|Step\\s+\\d+|Answer|Ans|Formula|Remember|Warning|Mistake|Concept|Method|Hint|Tip|Note)\\s*:",
        options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    fun isDarkSurface(context: Context): Boolean {
        return try {
            AppThemeManager.palette(context).isDark
        } catch (_: Exception) {
            val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            nightMode == Configuration.UI_MODE_NIGHT_YES
        }
    }

    fun paletteFor(darkSurface: Boolean): Palette = if (darkSurface) DARK_PALETTE else LIGHT_PALETTE

    fun format(raw: CharSequence?, darkSurface: Boolean): CharSequence {
        if (raw.isNullOrEmpty()) return ""
        val palette = paletteFor(darkSurface)
        val parsed = RichTextMarkup.parse(raw)
        val ssb = SpannableStringBuilder(parsed.plainText)

        for (span in parsed.spans) {
            val start = span.start.coerceIn(0, ssb.length)
            val end = span.end.coerceIn(start, ssb.length)
            if (end <= start) continue
            when (val style = span.style) {
                RichTextMarkup.Style.Bold -> ssb.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                RichTextMarkup.Style.Underline -> ssb.setSpan(
                    UnderlineSpan(),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                is RichTextMarkup.Style.Color -> ssb.setSpan(
                    ForegroundColorSpan(colorFor(palette, style.name)),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        // Auto-style common study-note prefixes at the start of lines (without overriding explicit colors).
        applyStudyPrefixHighlights(ssb, palette)
        return ssb
    }

    fun stripFormatting(raw: CharSequence?): String = RichTextMarkup.stripFormatting(raw)

    /**
     * Wraps, toggles, or replaces inline formatting around the selection/cursor in [editText]
     * via [RichTextMarkup.applyWrapper], keeping keyboard focus active.
     */
    fun wrapSelection(editText: EditText, prefix: String, suffix: String) {
        val editable = editText.text ?: return
        val currentText = editable.toString()
        val result = RichTextMarkup.applyWrapper(
            text = currentText,
            selStartRaw = editText.selectionStart,
            selEndRaw = editText.selectionEnd,
            prefix = prefix,
            suffix = suffix
        )
        if (result.text != currentText) {
            editable.replace(0, editable.length, result.text)
        }
        val selStart = result.selectionStart.coerceIn(0, editable.length)
        val selEnd = result.selectionEnd.coerceIn(selStart, editable.length)
        editText.setSelection(selStart, selEnd)

        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
    }

    private fun colorFor(palette: Palette, name: RichTextMarkup.ColorName): Int = when (name) {
        RichTextMarkup.ColorName.RED -> palette.red
        RichTextMarkup.ColorName.GREEN -> palette.green
        RichTextMarkup.ColorName.YELLOW -> palette.yellow
        RichTextMarkup.ColorName.BLUE -> palette.blue
    }

    private fun applyStudyPrefixHighlights(ssb: SpannableStringBuilder, palette: Palette) {
        val text = ssb.toString()
        for (match in STUDY_PREFIX_REGEX.findAll(text)) {
            val fullMatch = match.value
            val labelGroup = match.groups[1] ?: continue
            val labelStart = labelGroup.range.first
            val colonIdx = match.range.last // ends at ':'
            val spanStart = labelStart.coerceIn(0, ssb.length)
            val spanEnd = (colonIdx + 1).coerceIn(spanStart, ssb.length)
            if (spanEnd <= spanStart) continue

            ssb.setSpan(
                StyleSpan(Typeface.BOLD),
                spanStart,
                spanEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // Only apply auto-accent color if user didn't already apply an explicit color span there.
            val existingColors = ssb.getSpans(spanStart, spanEnd, ForegroundColorSpan::class.java)
            if (existingColors.isEmpty()) {
                val key = labelGroup.value.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
                val accent = when {
                    key.startsWith("shortcut") ||
                        key == "mcq shortcut" ||
                        key == "trick" ||
                        key == "tip" ||
                        key == "ans" ||
                        key == "answer" ||
                        key == "final answer" -> palette.green
                    key == "warning" ||
                        key == "mistake" ||
                        key == "silly mistake" -> palette.red
                    key == "formula" ||
                        key == "key formula" ||
                        key == "remember" ||
                        key == "note" ||
                        key == "hint" -> palette.yellow
                    else -> palette.blue
                }
                ssb.setSpan(
                    ForegroundColorSpan(accent),
                    spanStart,
                    spanEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            if (fullMatch.isEmpty()) break
        }
    }
}
