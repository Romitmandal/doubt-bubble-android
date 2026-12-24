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
import java.util.Locale

/**
 * Lightweight, offline, pure-Kotlin inline formatter for doubt & solution study notes.
 *
 * Supported plain-text tokens (100% JSON/copy/MCP backward compatible):
 * - Bold: `**text**`
 * - Underline: `__text__`
 * - Colors: `[red]...[/red]`, `[green]...[/green]`, `[yellow]...[/yellow]`, `[blue]...[/blue]`
 *
 * Also auto-styles common study-note prefixes (e.g., `Shortcut:`, `MCQ Shortcut:`, `Trick:`,
 * `Exact:`, `Step 1:`, `Ans:`, `Final Answer:`, `Formula:`, `Note:`) with bold + subtle accent color.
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
        val ssb = SpannableStringBuilder(raw)

        // 1. Apply inline color tags first (case-insensitive, supports nesting)
        applyColorTagSpan(ssb, "red", palette.red)
        applyColorTagSpan(ssb, "green", palette.green)
        applyColorTagSpan(ssb, "yellow", palette.yellow)
        applyColorTagSpan(ssb, "blue", palette.blue)

        // 2. Apply bold (**text**) and underline (__text__) tokens
        applyDelimitedSpan(ssb, "**") { StyleSpan(Typeface.BOLD) }
        applyDelimitedSpan(ssb, "__") { UnderlineSpan() }

        // 3. Auto-style common study-note prefixes at the start of lines
        applyStudyPrefixHighlights(ssb, palette)

        return ssb
    }

    /**
     * Wraps the current selection in [editText] with [prefix] and [suffix].
     * If the selected text is already wrapped with the exact pair, toggles it off.
     * If nothing is selected, inserts `prefix + suffix` and places the cursor inside.
     * Keeps keyboard focus active on [editText].
     */
    fun wrapSelection(editText: EditText, prefix: String, suffix: String) {
        val editable = editText.text ?: return
        val selStartRaw = editText.selectionStart
        val selEndRaw = editText.selectionEnd
        val rawStart = if (selStartRaw < 0 || selEndRaw < 0) editable.length else selStartRaw.coerceAtLeast(0)
        val rawEnd = if (selStartRaw < 0 || selEndRaw < 0) editable.length else selEndRaw.coerceAtLeast(0)
        val start = minOf(rawStart, rawEnd).coerceIn(0, editable.length)
        val end = maxOf(rawStart, rawEnd).coerceIn(start, editable.length)

        if (end > start) {
            val selected = editable.subSequence(start, end).toString()
            val candidateInner = if (selected.length >= prefix.length + suffix.length &&
                selected.startsWith(prefix, ignoreCase = true) &&
                selected.endsWith(suffix, ignoreCase = true)
            ) {
                selected.substring(prefix.length, selected.length - suffix.length)
            } else {
                null
            }
            // Guard against falsely unwrapping multi-span selections like "**a** **b**".
            val alreadyWrappedInside = candidateInner != null &&
                (if (prefix.equals(suffix, ignoreCase = true)) {
                    !candidateInner.contains(prefix, ignoreCase = true)
                } else {
                    !candidateInner.contains(suffix, ignoreCase = true) ||
                        candidateInner.indexOf(prefix, ignoreCase = true) in 0 until candidateInner.indexOf(suffix, ignoreCase = true)
                })
            val alreadyWrappedOutside = start >= prefix.length &&
                end + suffix.length <= editable.length &&
                editable.subSequence(start - prefix.length, start).toString()
                    .equals(prefix, ignoreCase = true) &&
                editable.subSequence(end, end + suffix.length).toString()
                    .equals(suffix, ignoreCase = true)

            when {
                alreadyWrappedInside -> {
                    val inner = selected.substring(prefix.length, selected.length - suffix.length)
                    editable.replace(start, end, inner)
                    editText.setSelection(start, (start + inner.length).coerceIn(0, editable.length))
                }
                alreadyWrappedOutside -> {
                    editable.delete(end, end + suffix.length)
                    editable.delete(start - prefix.length, start)
                    val newStart = (start - prefix.length).coerceAtLeast(0)
                    val newEnd = (end - prefix.length).coerceIn(newStart, editable.length)
                    editText.setSelection(newStart, newEnd)
                }
                else -> {
                    val wrapped = "$prefix$selected$suffix"
                    editable.replace(start, end, wrapped)
                    val selStart = (start + prefix.length).coerceIn(0, editable.length)
                    val selEnd = (selStart + selected.length).coerceIn(selStart, editable.length)
                    editText.setSelection(selStart, selEnd)
                }
            }
        } else {
            val pair = "$prefix$suffix"
            editable.replace(start, start, pair)
            val cursor = (start + prefix.length).coerceIn(0, editable.length)
            editText.setSelection(cursor)
        }

        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
    }

    private fun applyColorTagSpan(ssb: SpannableStringBuilder, tagName: String, color: Int) {
        val openToken = "[$tagName]"
        val closeToken = "[/$tagName]"
        val openLen = openToken.length
        val closeLen = closeToken.length

        var searchFrom = 0
        while (searchFrom < ssb.length) {
            val openIdx = indexOfAsciiIgnoreCase(ssb, openToken, searchFrom)
            if (openIdx < 0) break

            // Support nesting of identical tags by tracking open/close depth
            var depth = 1
            var scan = openIdx + openLen
            var matchCloseIdx = -1
            while (scan < ssb.length) {
                val nextOpen = indexOfAsciiIgnoreCase(ssb, openToken, scan)
                val nextClose = indexOfAsciiIgnoreCase(ssb, closeToken, scan)
                if (nextClose < 0) break
                if (nextOpen in 0 until nextClose) {
                    depth++
                    scan = nextOpen + openLen
                } else {
                    depth--
                    if (depth == 0) {
                        matchCloseIdx = nextClose
                        break
                    }
                    scan = nextClose + closeLen
                }
            }

            if (matchCloseIdx < 0) {
                // Unclosed tag: leave it literal and continue past it
                searchFrom = openIdx + openLen
                continue
            }

            val innerStart = openIdx + openLen
            if (matchCloseIdx > innerStart) {
                ssb.setSpan(
                    ForegroundColorSpan(color),
                    innerStart,
                    matchCloseIdx,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                // Remove closing tag first so opening index remains valid
                ssb.delete(matchCloseIdx, matchCloseIdx + closeLen)
                ssb.delete(openIdx, openIdx + openLen)
                // Keep searchFrom at openIdx so nested identical tags inside are also processed
                searchFrom = openIdx
            } else {
                // Empty pair like [red][/red]: skip without hanging
                searchFrom = matchCloseIdx + closeLen
            }
        }
    }

    private fun indexOfAsciiIgnoreCase(text: CharSequence, tokenLower: String, fromIndex: Int): Int {
        val tokenLen = tokenLower.length
        val lastStart = text.length - tokenLen
        if (fromIndex > lastStart || tokenLen == 0) return -1
        for (i in fromIndex.coerceAtLeast(0)..lastStart) {
            var matched = true
            for (j in 0 until tokenLen) {
                val ch = text[i + j]
                val folded = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
                if (folded != tokenLower[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun applyDelimitedSpan(
        ssb: SpannableStringBuilder,
        token: String,
        spanFactory: () -> Any
    ) {
        val tokenLen = token.length
        var searchFrom = 0
        while (searchFrom < ssb.length) {
            val text = ssb.toString()
            val openIdx = text.indexOf(token, searchFrom)
            if (openIdx < 0) break
            val closeIdx = text.indexOf(token, openIdx + tokenLen)
            if (closeIdx < 0) break

            val innerStart = openIdx + tokenLen
            if (closeIdx > innerStart) {
                ssb.setSpan(
                    spanFactory(),
                    innerStart,
                    closeIdx,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                ssb.delete(closeIdx, closeIdx + tokenLen)
                ssb.delete(openIdx, openIdx + tokenLen)
                searchFrom = closeIdx - tokenLen
            } else {
                // Empty token pair (e.g. **** or ____): skip safely
                searchFrom = closeIdx + tokenLen
            }
        }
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

            // Always bold the study prefix label (unless an empty match)
            ssb.setSpan(
                StyleSpan(Typeface.BOLD),
                spanStart,
                spanEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // Only apply auto-accent color if user didn't already apply an explicit color span there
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
