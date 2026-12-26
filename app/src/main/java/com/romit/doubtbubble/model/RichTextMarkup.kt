package com.romit.doubtbubble.model

/**
 * Pure-Kotlin inline markup parser, normalizer, editor wrapper, and plain-text stripper
 * for DoubtBubble study notes (zero Android framework dependencies).
 *
 * Supported syntax:
 * - Colors (case-insensitive ASCII): `[red]...[/red]`, `[green]...[/green]`,
 *   `[yellow]...[/yellow]`, `[blue]...[/blue]`
 * - Bold: `**...**`
 * - Underline: `__...__`
 *
 * Unknown bracketed text (such as `[Maths]`, `[Step 1]`, `[x+1]`) and unmatched standalone
 * tokens are always preserved verbatim.
 */
object RichTextMarkup {

    enum class ColorName(val tagName: String) {
        RED("red"),
        GREEN("green"),
        YELLOW("yellow"),
        BLUE("blue");

        companion object {
            fun fromTag(raw: String): ColorName? {
                return when (raw.lowercase()) {
                    "red" -> RED
                    "green" -> GREEN
                    "yellow" -> YELLOW
                    "blue" -> BLUE
                    else -> null
                }
            }
        }
    }

    sealed class Style {
        data object Bold : Style()
        data object Underline : Style()
        data class Color(val name: ColorName) : Style()
    }

    data class SpanRange(
        val start: Int,
        val end: Int,
        val style: Style
    )

    data class ParsedMarkup(
        val plainText: String,
        val spans: List<SpanRange>
    )

    data class WrapResult(
        val text: String,
        val selectionStart: Int,
        val selectionEnd: Int
    )

    private sealed class Token {
        abstract val raw: String

        data class Text(override val raw: String) : Token()
        data class OpenColor(val color: ColorName, override val raw: String) : Token()
        data class CloseColor(val color: ColorName, override val raw: String) : Token()
        data class Delim(val style: DelimKind, override val raw: String) : Token()
    }

    private enum class DelimKind(val marker: String) {
        BOLD("**"),
        UNDERLINE("__")
    }

    private data class RawColorSpan(
        val start: Int,
        val end: Int,
        val color: ColorName,
        val seq: Int
    )

    private val COLOR_TAG_OPEN_PREFIX = "["
    private val KNOWN_COLOR_TAGS = ColorName.entries.map { it.tagName }

    fun isColorWrapper(prefix: String, suffix: String): ColorName? {
        if (!prefix.startsWith("[") || !prefix.endsWith("]")) return null
        if (!suffix.startsWith("[/") || !suffix.endsWith("]")) return null
        val openName = prefix.substring(1, prefix.length - 1)
        val closeName = suffix.substring(2, suffix.length - 1)
        if (!openName.equals(closeName, ignoreCase = true)) return null
        return ColorName.fromTag(openName)
    }

    fun parse(raw: CharSequence?): ParsedMarkup {
        if (raw.isNullOrEmpty()) return ParsedMarkup("", emptyList())
        val source = raw.toString()
        val tokens = tokenize(source)
        if (tokens.isEmpty()) return ParsedMarkup("", emptyList())

        // Match opening and closing color tags per color name using independent stacks.
        val openColorStacks = mutableMapOf<ColorName, ArrayDeque<Int>>()
        val openToClose = mutableMapOf<Int, Int>()
        val closeToOpen = mutableMapOf<Int, Int>()
        val boldIndices = mutableListOf<Int>()
        val underlineIndices = mutableListOf<Int>()

        tokens.forEachIndexed { idx, token ->
            when (token) {
                is Token.OpenColor -> {
                    openColorStacks.getOrPut(token.color) { ArrayDeque() }.addLast(idx)
                }
                is Token.CloseColor -> {
                    val stack = openColorStacks[token.color]
                    if (stack != null && stack.isNotEmpty()) {
                        val openIdx = stack.removeLast()
                        openToClose[openIdx] = idx
                        closeToOpen[idx] = openIdx
                    }
                }
                is Token.Delim -> {
                    if (token.style == DelimKind.BOLD) boldIndices.add(idx)
                    else underlineIndices.add(idx)
                }
                is Token.Text -> Unit
            }
        }

        pairDelimiters(boldIndices, openToClose, closeToOpen)
        pairDelimiters(underlineIndices, openToClose, closeToOpen)

        val plain = StringBuilder(source.length)
        val openOffset = mutableMapOf<Int, Int>()
        val openSeq = mutableMapOf<Int, Int>()
        var nextSeq = 0

        val rawColorSpans = mutableListOf<RawColorSpan>()
        val boldSpans = mutableListOf<SpanRange>()
        val underlineSpans = mutableListOf<SpanRange>()

        tokens.forEachIndexed { idx, token ->
            when (token) {
                is Token.Text -> plain.append(token.raw)
                is Token.OpenColor -> {
                    if (idx in openToClose) {
                        openOffset[idx] = plain.length
                        openSeq[idx] = nextSeq++
                    } else {
                        plain.append(token.raw)
                    }
                }
                is Token.CloseColor -> {
                    val openIdx = closeToOpen[idx]
                    if (openIdx != null) {
                        val start = openOffset[openIdx] ?: plain.length
                        val end = plain.length
                        val seq = openSeq[openIdx] ?: 0
                        if (end > start) {
                            rawColorSpans.add(RawColorSpan(start, end, token.color, seq))
                        }
                    } else {
                        plain.append(token.raw)
                    }
                }
                is Token.Delim -> {
                    when {
                        idx in openToClose -> {
                            openOffset[idx] = plain.length
                        }
                        idx in closeToOpen -> {
                            val openIdx = closeToOpen[idx]!!
                            val start = openOffset[openIdx] ?: plain.length
                            val end = plain.length
                            if (end > start) {
                                val style = if (token.style == DelimKind.BOLD) Style.Bold else Style.Underline
                                val span = SpanRange(start, end, style)
                                if (token.style == DelimKind.BOLD) boldSpans.add(span)
                                else underlineSpans.add(span)
                            }
                        }
                        else -> plain.append(token.raw)
                    }
                }
            }
        }

        val resolvedColors = flattenColorSpans(rawColorSpans)
        val mergedSpans = buildList(resolvedColors.size + boldSpans.size + underlineSpans.size) {
            addAll(resolvedColors)
            addAll(mergeAdjacentSpans(boldSpans))
            addAll(mergeAdjacentSpans(underlineSpans))
        }
        return ParsedMarkup(plainText = plain.toString(), spans = mergedSpans)
    }

    /**
     * Returns visible plain text with only known, matched formatting tokens stripped.
     * Unknown bracketed text (e.g. `[Maths]`) and unmatched markers are preserved verbatim.
     */
    fun stripFormatting(raw: CharSequence?): String = parse(raw).plainText

    /**
     * Serializes visible [plainText] and [spans] into minimal, canonical, properly nested markup.
     * - Plain text with no spans is returned completely unchanged.
     * - Adjacent identical spans are merged.
     * - Empty or out-of-bounds spans are discarded.
     * - Nesting order is strictly `[color]` -> `**` -> `__` (innermost), guaranteeing lossless round-trip.
     */
    fun serialize(plainText: String, spans: List<SpanRange>): String {
        if (plainText.isEmpty() || spans.isEmpty()) return plainText
        val len = plainText.length
        val validSpans = spans.mapNotNull { span ->
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(s, len)
            if (e > s) SpanRange(s, e, span.style) else null
        }
        if (validSpans.isEmpty()) return plainText

        val breakpoints = sortedSetOf(0, len)
        for (s in validSpans) {
            breakpoints.add(s.start)
            breakpoints.add(s.end)
        }
        val coords = breakpoints.toList()

        val sb = StringBuilder(plainText.length + validSpans.size * 12)
        var openColor: ColorName? = null
        var openBold = false
        var openUnderline = false

        for (i in 0 until coords.lastIndex) {
            val segStart = coords[i]
            val segEnd = coords[i + 1]
            if (segEnd <= segStart) continue

            var segColor: ColorName? = null
            var segBold = false
            var segUnderline = false
            for (span in validSpans) {
                if (span.start <= segStart && span.end >= segEnd) {
                    when (val st = span.style) {
                        Style.Bold -> segBold = true
                        Style.Underline -> segUnderline = true
                        is Style.Color -> segColor = st.name
                    }
                }
            }

            // Close only down to the outermost layer that changed (LIFO order).
            val colorChanged = segColor != openColor
            val boldChanged = segBold != openBold
            val underlineChanged = segUnderline != openUnderline

            if (colorChanged || boldChanged || underlineChanged) {
                if (openUnderline) {
                    sb.append("__")
                    openUnderline = false
                }
                if (colorChanged || boldChanged) {
                    if (openBold) {
                        sb.append("**")
                        openBold = false
                    }
                }
                if (colorChanged && openColor != null) {
                    sb.append("[/").append(openColor.tagName).append(']')
                    openColor = null
                }

                // Reopen active layers strictly in canonical outer-to-inner order.
                if (segColor != null && openColor == null) {
                    sb.append('[').append(segColor.tagName).append(']')
                    openColor = segColor
                }
                if (segBold && !openBold) {
                    sb.append("**")
                    openBold = true
                }
                if (segUnderline && !openUnderline) {
                    sb.append("__")
                    openUnderline = true
                }
            }

            sb.append(plainText, segStart, segEnd)
        }

        if (openUnderline) sb.append("__")
        if (openBold) sb.append("**")
        if (openColor != null) sb.append("[/").append(openColor.tagName).append(']')
        return sb.toString()
    }

    /**
     * Applies, toggles, or replaces inline formatting tokens cleanly around the selection or cursor.
     *
     * Fixes duplicate/stacked color markup (e.g. `[blue][green][green][red]...`):
     * - For color tags: replaces any immediately surrounding (single or stacked) color tag pair
     *   with the newly chosen color, collapses duplicate stacks on repeat tap, and toggles off
     *   when only that exact color surrounds the cursor/selection.
     * - For bold/underline (`**`, `__`): toggles off cleanly when immediately wrapped inside or
     *   outside—including for an empty cursor between `****` or `____`—preventing runaway nesting.
     */
    fun applyWrapper(
        text: String,
        selStartRaw: Int,
        selEndRaw: Int,
        prefix: String,
        suffix: String
    ): WrapResult {
        val len = text.length
        val rawStart = if (selStartRaw < 0 || selEndRaw < 0) len else selStartRaw.coerceAtLeast(0)
        val rawEnd = if (selStartRaw < 0 || selEndRaw < 0) len else selEndRaw.coerceAtLeast(0)
        val start = minOf(rawStart, rawEnd).coerceIn(0, len)
        val end = maxOf(rawStart, rawEnd).coerceIn(start, len)

        val targetColor = isColorWrapper(prefix, suffix)
        if (targetColor != null) {
            return applyColorWrapper(text, start, end, targetColor, prefix, suffix)
        }
        return applySymmetricOrGenericWrapper(text, start, end, prefix, suffix)
    }

    private fun applyColorWrapper(
        text: String,
        start: Int,
        end: Int,
        targetColor: ColorName,
        prefix: String,
        suffix: String
    ): WrapResult {
        val selected = text.substring(start, end)

        // Step 1: peel any immediately matching color tag pairs wrapping INSIDE the selection.
        var innerStart = 0
        var innerEnd = selected.length
        val innerColors = mutableListOf<ColorName>()
        while (innerEnd > innerStart) {
            val match = matchWrappingColorPair(selected.substring(innerStart, innerEnd)) ?: break
            innerColors.add(match.color)
            innerStart += match.openLen
            innerEnd -= match.closeLen
        }

        // Step 2: peel any immediately matching color tag pairs wrapping OUTSIDE the selection.
        var outerStart = start
        var outerEnd = end
        val outerColors = mutableListOf<ColorName>()
        while (outerStart > 0 && outerEnd < text.length) {
            val match = matchSurroundingColorPair(text, outerStart, outerEnd) ?: break
            outerColors.add(match.color)
            outerStart -= match.openLen
            outerEnd += match.closeLen
        }

        val hasExisting = innerColors.isNotEmpty() || outerColors.isNotEmpty()
        if (hasExisting) {
            val core = selected.substring(innerStart, innerEnd)
            val totalLayers = innerColors.size + outerColors.size
            val singleMatchingColor = totalLayers == 1 &&
                (innerColors.singleOrNull() == targetColor || outerColors.singleOrNull() == targetColor)
            val head = text.substring(0, outerStart)
            val tail = text.substring(outerEnd)

            return if (singleMatchingColor) {
                // Toggle off cleanly
                val nextText = "$head$core$tail"
                WrapResult(
                    text = nextText,
                    selectionStart = outerStart,
                    selectionEnd = outerStart + core.length
                )
            } else {
                // Replace single conflicting color or collapse stacked duplicate colors
                val nextText = "$head$prefix$core$suffix$tail"
                val nextSelStart = outerStart + prefix.length
                WrapResult(
                    text = nextText,
                    selectionStart = nextSelStart,
                    selectionEnd = nextSelStart + core.length
                )
            }
        }

        val head = text.substring(0, start)
        val tail = text.substring(end)
        val nextText = "$head$prefix$selected$suffix$tail"
        val nextSelStart = start + prefix.length
        return WrapResult(
            text = nextText,
            selectionStart = nextSelStart,
            selectionEnd = nextSelStart + selected.length
        )
    }

    private fun applySymmetricOrGenericWrapper(
        text: String,
        start: Int,
        end: Int,
        prefix: String,
        suffix: String
    ): WrapResult {
        val selected = text.substring(start, end)
        val head = text.substring(0, start)
        val tail = text.substring(end)

        if (end > start) {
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
                    val nextClose = candidateInner.indexOf(suffix, ignoreCase = true)
                    val nextOpen = candidateInner.indexOf(prefix, ignoreCase = true)
                    nextClose < 0 || nextOpen in 0 until nextClose
                })
            val alreadyWrappedOutside = start >= prefix.length &&
                end + suffix.length <= text.length &&
                text.substring(start - prefix.length, start).equals(prefix, ignoreCase = true) &&
                text.substring(end, end + suffix.length).equals(suffix, ignoreCase = true)

            return when {
                alreadyWrappedInside -> {
                    val inner = candidateInner!!
                    WrapResult(
                        text = "$head$inner$tail",
                        selectionStart = start,
                        selectionEnd = start + inner.length
                    )
                }
                alreadyWrappedOutside -> {
                    val outerHead = text.substring(0, start - prefix.length)
                    val outerTail = text.substring(end + suffix.length)
                    val newStart = start - prefix.length
                    WrapResult(
                        text = "$outerHead$selected$outerTail",
                        selectionStart = newStart,
                        selectionEnd = newStart + selected.length
                    )
                }
                else -> {
                    val nextSelStart = start + prefix.length
                    WrapResult(
                        text = "$head$prefix$selected$suffix$tail",
                        selectionStart = nextSelStart,
                        selectionEnd = nextSelStart + selected.length
                    )
                }
            }
        }

        // Empty cursor selection: toggle off if cursor sits immediately between prefix and suffix
        // (e.g., `**|**` or `__|__`) so repeated taps never create nested `********`.
        val alreadyEmptyWrapped = start >= prefix.length &&
            end + suffix.length <= text.length &&
            text.substring(start - prefix.length, start).equals(prefix, ignoreCase = true) &&
            text.substring(end, end + suffix.length).equals(suffix, ignoreCase = true)
        if (alreadyEmptyWrapped) {
            val outerHead = text.substring(0, start - prefix.length)
            val outerTail = text.substring(end + suffix.length)
            val cursor = start - prefix.length
            return WrapResult(text = "$outerHead$outerTail", selectionStart = cursor, selectionEnd = cursor)
        }

        val cursor = start + prefix.length
        return WrapResult(
            text = "$head$prefix$suffix$tail",
            selectionStart = cursor,
            selectionEnd = cursor
        )
    }

    private data class ColorPairMatch(
        val color: ColorName,
        val openLen: Int,
        val closeLen: Int
    )

    private fun matchWrappingColorPair(slice: String): ColorPairMatch? {
        for (colorName in ColorName.entries) {
            val open = "[${colorName.tagName}]"
            val close = "[/${colorName.tagName}]"
            if (slice.length < open.length + close.length) continue
            if (!slice.startsWith(open, ignoreCase = true) || !slice.endsWith(close, ignoreCase = true)) continue
            val inner = slice.substring(open.length, slice.length - close.length)
            // Ensure this opening tag truly pairs with the trailing close tag (not e.g. "[red]a[/red] [red]b[/red]").
            var depth = 1
            var pos = 0
            var closedEarly = false
            while (pos < inner.length) {
                val nextOpen = indexOfAsciiIgnoreCase(inner, open, pos)
                val nextClose = indexOfAsciiIgnoreCase(inner, close, pos)
                if (nextClose < 0) break
                if (nextOpen in 0 until nextClose) {
                    depth++
                    pos = nextOpen + open.length
                } else {
                    depth--
                    if (depth == 0) {
                        closedEarly = true
                        break
                    }
                    pos = nextClose + close.length
                }
            }
            if (!closedEarly) {
                return ColorPairMatch(colorName, open.length, close.length)
            }
        }
        return null
    }

    private fun matchSurroundingColorPair(text: String, start: Int, end: Int): ColorPairMatch? {
        for (colorName in ColorName.entries) {
            val open = "[${colorName.tagName}]"
            val close = "[/${colorName.tagName}]"
            if (start < open.length || end + close.length > text.length) continue
            if (text.substring(start - open.length, start).equals(open, ignoreCase = true) &&
                text.substring(end, end + close.length).equals(close, ignoreCase = true)
            ) {
                return ColorPairMatch(colorName, open.length, close.length)
            }
        }
        return null
    }

    private fun tokenize(source: String): List<Token> {
        val tokens = mutableListOf<Token>()
        val textBuf = StringBuilder()
        var i = 0
        val len = source.length
        while (i < len) {
            val ch = source[i]
            if (ch == '[') {
                val colorTok = tryMatchColorTag(source, i)
                if (colorTok != null) {
                    if (textBuf.isNotEmpty()) {
                        tokens.add(Token.Text(textBuf.toString()))
                        textBuf.setLength(0)
                    }
                    tokens.add(colorTok)
                    i += colorTok.raw.length
                    continue
                }
            } else if (ch == '*' && i + 1 < len && source[i + 1] == '*') {
                if (textBuf.isNotEmpty()) {
                    tokens.add(Token.Text(textBuf.toString()))
                    textBuf.setLength(0)
                }
                tokens.add(Token.Delim(DelimKind.BOLD, "**"))
                i += 2
                continue
            } else if (ch == '_' && i + 1 < len && source[i + 1] == '_') {
                if (textBuf.isNotEmpty()) {
                    tokens.add(Token.Text(textBuf.toString()))
                    textBuf.setLength(0)
                }
                tokens.add(Token.Delim(DelimKind.UNDERLINE, "__"))
                i += 2
                continue
            }
            textBuf.append(ch)
            i++
        }
        if (textBuf.isNotEmpty()) {
            tokens.add(Token.Text(textBuf.toString()))
        }
        return tokens
    }

    private fun tryMatchColorTag(source: String, start: Int): Token? {
        if (!source.startsWith(COLOR_TAG_OPEN_PREFIX, start)) return null
        val closeBracket = source.indexOf(']', start + 1)
        if (closeBracket < 0 || closeBracket - start > 10) return null
        val inside = source.substring(start + 1, closeBracket)
        if (inside.startsWith("/")) {
            val name = inside.substring(1)
            val color = KNOWN_COLOR_TAGS.firstOrNull { it.equals(name, ignoreCase = true) }
                ?.let { ColorName.fromTag(it) }
                ?: return null
            return Token.CloseColor(color, source.substring(start, closeBracket + 1))
        }
        val color = KNOWN_COLOR_TAGS.firstOrNull { it.equals(inside, ignoreCase = true) }
            ?.let { ColorName.fromTag(it) }
            ?: return null
        return Token.OpenColor(color, source.substring(start, closeBracket + 1))
    }

    private fun pairDelimiters(
        indices: List<Int>,
        openToClose: MutableMap<Int, Int>,
        closeToOpen: MutableMap<Int, Int>
    ) {
        var i = 0
        while (i + 1 < indices.size) {
            val openIdx = indices[i]
            val closeIdx = indices[i + 1]
            openToClose[openIdx] = closeIdx
            closeToOpen[closeIdx] = openIdx
            i += 2
        }
    }

    /**
     * Resolves potentially nested/overlapping color spans into non-overlapping segments
     * where the innermost / most recently opened color (`highest seq`) wins cleanly.
     */
    private fun flattenColorSpans(spans: List<RawColorSpan>): List<SpanRange> {
        if (spans.isEmpty()) return emptyList()
        val points = sortedSetOf<Int>()
        for (s in spans) {
            points.add(s.start)
            points.add(s.end)
        }
        val coords = points.toList()
        val rawOut = mutableListOf<SpanRange>()
        for (i in 0 until coords.lastIndex) {
            val segStart = coords[i]
            val segEnd = coords[i + 1]
            if (segEnd <= segStart) continue
            var winner: RawColorSpan? = null
            for (s in spans) {
                if (s.start <= segStart && s.end >= segEnd) {
                    if (winner == null || s.seq > winner.seq) {
                        winner = s
                    }
                }
            }
            if (winner != null) {
                rawOut.add(SpanRange(segStart, segEnd, Style.Color(winner.color)))
            }
        }
        return mergeAdjacentSpans(rawOut)
    }

    private fun mergeAdjacentSpans(spans: List<SpanRange>): List<SpanRange> {
        if (spans.size <= 1) return spans
        val sorted = spans.sortedWith(compareBy<SpanRange> { it.start }.thenBy { it.end })
        val out = mutableListOf<SpanRange>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.style == cur.style && next.start <= cur.end) {
                cur = cur.copy(end = maxOf(cur.end, next.end))
            } else {
                out.add(cur)
                cur = next
            }
        }
        out.add(cur)
        return out
    }

    private fun indexOfAsciiIgnoreCase(text: String, tokenLower: String, fromIndex: Int): Int {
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
}
