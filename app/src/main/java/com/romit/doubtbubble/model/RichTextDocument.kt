package com.romit.doubtbubble.model

/**
 * Pure-Kotlin WYSIWYG rich-text editing state machine (zero Android framework dependencies).
 *
 * Backs live styled editing inside Android `EditText` fields without ever inserting literal
 * `[blue]`, `[/blue]`, `**`, or `__` tokens into the visible text.
 * Serializes back to canonical [RichTextMarkup] for full backward compatibility with storage,
 * backups, cards, Vault, Trash, search, copy/share, and MCP Bridge.
 */
class RichTextDocument {

    data class ActiveStyle(
        val color: RichTextMarkup.ColorName? = null,
        val bold: Boolean = false,
        val underline: Boolean = false
    )

    var text: String = ""
        private set

    private var colorSpans: MutableList<RichTextMarkup.SpanRange> = mutableListOf()
    private var boldSpans: MutableList<RichTextMarkup.SpanRange> = mutableListOf()
    private var underlineSpans: MutableList<RichTextMarkup.SpanRange> = mutableListOf()

    var activeColor: RichTextMarkup.ColorName? = null
        private set
    var activeBold: Boolean = false
        private set
    var activeUnderline: Boolean = false
        private set

    fun currentActiveStyle(): ActiveStyle = ActiveStyle(
        color = activeColor,
        bold = activeBold,
        underline = activeUnderline
    )

    fun allSpans(): List<RichTextMarkup.SpanRange> {
        return buildList(colorSpans.size + boldSpans.size + underlineSpans.size) {
            addAll(colorSpans)
            addAll(boldSpans)
            addAll(underlineSpans)
        }
    }

    fun loadMarkup(raw: CharSequence?) {
        val parsed = RichTextMarkup.parse(raw)
        text = parsed.plainText
        colorSpans.clear()
        boldSpans.clear()
        underlineSpans.clear()
        for (span in parsed.spans) {
            when (span.style) {
                is RichTextMarkup.Style.Color -> colorSpans.add(span)
                RichTextMarkup.Style.Bold -> boldSpans.add(span)
                RichTextMarkup.Style.Underline -> underlineSpans.add(span)
            }
        }
        colorSpans = normalizeSpans(colorSpans, text.length)
        boldSpans = normalizeSpans(boldSpans, text.length)
        underlineSpans = normalizeSpans(underlineSpans, text.length)
        activeColor = null
        activeBold = false
        activeUnderline = false
    }

    fun serialize(): String = RichTextMarkup.serialize(text, allSpans())

    /**
     * Applies or toggles [color] on `[selStartRaw, selEndRaw)`.
     * - With a selection: if the entire selection already has [color], clears color (toggle off);
     *   otherwise replaces any existing color on that selection while preserving outer neighbors.
     * - With an empty cursor: toggles the active typing color without inserting literal tags.
     * Returns `true` if document spans changed (selection formatting), `false` if only typing state changed.
     */
    fun toggleColor(selStartRaw: Int, selEndRaw: Int, color: RichTextMarkup.ColorName): Boolean {
        val (start, end) = normalizeSelection(selStartRaw, selEndRaw)
        if (start == end) {
            activeColor = if (activeColor == color) null else color
            return false
        }

        val targetStyle = RichTextMarkup.Style.Color(color)
        val fullyCovered = isRangeCoveredBy(colorSpans, start, end, targetStyle)
        // Always strip existing color on [start, end) first so conflicting colors never stack.
        colorSpans = removeRange(colorSpans, start, end)
        if (fullyCovered) {
            activeColor = null
        } else {
            colorSpans.add(RichTextMarkup.SpanRange(start, end, targetStyle))
            colorSpans = normalizeSpans(colorSpans, text.length)
            activeColor = color
        }
        return true
    }

    /**
     * Toggles Bold on `[selStartRaw, selEndRaw)`, or toggles active typing Bold for an empty cursor.
     */
    fun toggleBold(selStartRaw: Int, selEndRaw: Int): Boolean {
        val (start, end) = normalizeSelection(selStartRaw, selEndRaw)
        if (start == end) {
            activeBold = !activeBold
            return false
        }
        val fullyCovered = isRangeCoveredBy(boldSpans, start, end, RichTextMarkup.Style.Bold)
        boldSpans = removeRange(boldSpans, start, end)
        if (fullyCovered) {
            activeBold = false
        } else {
            boldSpans.add(RichTextMarkup.SpanRange(start, end, RichTextMarkup.Style.Bold))
            boldSpans = normalizeSpans(boldSpans, text.length)
            activeBold = true
        }
        return true
    }

    /**
     * Toggles Underline on `[selStartRaw, selEndRaw)`, or toggles active typing Underline for an empty cursor.
     */
    fun toggleUnderline(selStartRaw: Int, selEndRaw: Int): Boolean {
        val (start, end) = normalizeSelection(selStartRaw, selEndRaw)
        if (start == end) {
            activeUnderline = !activeUnderline
            return false
        }
        val fullyCovered = isRangeCoveredBy(underlineSpans, start, end, RichTextMarkup.Style.Underline)
        underlineSpans = removeRange(underlineSpans, start, end)
        if (fullyCovered) {
            activeUnderline = false
        } else {
            underlineSpans.add(RichTextMarkup.SpanRange(start, end, RichTextMarkup.Style.Underline))
            underlineSpans = normalizeSpans(underlineSpans, text.length)
            activeUnderline = true
        }
        return true
    }

    /**
     * Updates [text] and all span intervals after a text replacement at `[start, start + beforeLen)`
     * replaced by `insertedLen` characters. Stamps the active typing style onto inserted characters.
     */
    fun onTextReplaced(newText: String, startRaw: Int, beforeLenRaw: Int, insertedLenRaw: Int) {
        val start = startRaw.coerceAtLeast(0)
        val beforeLen = beforeLenRaw.coerceAtLeast(0)
        val insertedLen = insertedLenRaw.coerceAtLeast(0)
        val newLen = newText.length
        text = newText

        colorSpans = shiftSpans(colorSpans, start, beforeLen, insertedLen, newLen)
        boldSpans = shiftSpans(boldSpans, start, beforeLen, insertedLen, newLen)
        underlineSpans = shiftSpans(underlineSpans, start, beforeLen, insertedLen, newLen)

        if (insertedLen > 0) {
            val insStart = start.coerceIn(0, newLen)
            val insEnd = (start + insertedLen).coerceIn(insStart, newLen)
            if (insEnd > insStart) {
                val color = activeColor
                if (color != null) {
                    colorSpans.add(RichTextMarkup.SpanRange(insStart, insEnd, RichTextMarkup.Style.Color(color)))
                }
                if (activeBold) {
                    boldSpans.add(RichTextMarkup.SpanRange(insStart, insEnd, RichTextMarkup.Style.Bold))
                }
                if (activeUnderline) {
                    underlineSpans.add(RichTextMarkup.SpanRange(insStart, insEnd, RichTextMarkup.Style.Underline))
                }
            }
        }

        colorSpans = normalizeSpans(colorSpans, newLen)
        boldSpans = normalizeSpans(boldSpans, newLen)
        underlineSpans = normalizeSpans(underlineSpans, newLen)
    }

    /**
     * Synchronizes active typing style indicators to match the formatting at `[selStartRaw, selEndRaw)`.
     */
    fun syncActiveStyleFromSelection(selStartRaw: Int, selEndRaw: Int) {
        val (start, end) = normalizeSelection(selStartRaw, selEndRaw)
        if (end > start) {
            activeColor = uniformColorInRange(start, end)
            activeBold = isRangeCoveredBy(boldSpans, start, end, RichTextMarkup.Style.Bold)
            activeUnderline = isRangeCoveredBy(underlineSpans, start, end, RichTextMarkup.Style.Underline)
            return
        }
        if (text.isEmpty()) {
            activeColor = null
            activeBold = false
            activeUnderline = false
            return
        }
        // Empty cursor inherits style from the immediately preceding character (or index 0 at start).
        val probe = if (start > 0) (start - 1).coerceIn(0, text.lastIndex) else 0
        activeColor = colorAt(probe)
        activeBold = boldSpans.any { it.start <= probe && probe < it.end }
        activeUnderline = underlineSpans.any { it.start <= probe && probe < it.end }
    }

    private fun colorAt(index: Int): RichTextMarkup.ColorName? {
        val match = colorSpans.firstOrNull { it.start <= index && index < it.end } ?: return null
        return (match.style as? RichTextMarkup.Style.Color)?.name
    }

    private fun uniformColorInRange(start: Int, end: Int): RichTextMarkup.ColorName? {
        val firstColor = colorAt(start) ?: return null
        return if (isRangeCoveredBy(colorSpans, start, end, RichTextMarkup.Style.Color(firstColor))) {
            firstColor
        } else {
            null
        }
    }

    private fun normalizeSelection(selStartRaw: Int, selEndRaw: Int): Pair<Int, Int> {
        val len = text.length
        val sRaw = if (selStartRaw < 0 || selEndRaw < 0) len else selStartRaw.coerceAtLeast(0)
        val eRaw = if (selStartRaw < 0 || selEndRaw < 0) len else selEndRaw.coerceAtLeast(0)
        val start = minOf(sRaw, eRaw).coerceIn(0, len)
        val end = maxOf(sRaw, eRaw).coerceIn(start, len)
        return start to end
    }

    private fun isRangeCoveredBy(
        spans: List<RichTextMarkup.SpanRange>,
        start: Int,
        end: Int,
        target: RichTextMarkup.Style
    ): Boolean {
        if (end <= start) return false
        val matching = spans
            .filter { it.style == target && it.end > start && it.start < end }
            .sortedBy { it.start }
        var coveredUntil = start
        for (span in matching) {
            if (span.start > coveredUntil) return false
            if (span.end > coveredUntil) coveredUntil = span.end
            if (coveredUntil >= end) return true
        }
        return coveredUntil >= end
    }

    private fun removeRange(
        spans: List<RichTextMarkup.SpanRange>,
        cutStart: Int,
        cutEnd: Int
    ): MutableList<RichTextMarkup.SpanRange> {
        val out = mutableListOf<RichTextMarkup.SpanRange>()
        for (span in spans) {
            if (span.end <= cutStart || span.start >= cutEnd) {
                out.add(span)
                continue
            }
            if (span.start < cutStart) {
                out.add(span.copy(end = cutStart))
            }
            if (span.end > cutEnd) {
                out.add(span.copy(start = cutEnd))
            }
        }
        return out
    }

    private fun shiftSpans(
        spans: List<RichTextMarkup.SpanRange>,
        changeStart: Int,
        beforeLen: Int,
        insertedLen: Int,
        newLen: Int
    ): MutableList<RichTextMarkup.SpanRange> {
        val changeEnd = changeStart + beforeLen
        val delta = insertedLen - beforeLen
        val out = mutableListOf<RichTextMarkup.SpanRange>()

        for (span in spans) {
            val s = span.start
            val e = span.end
            when {
                // Completely before the edited region.
                e <= changeStart -> out.add(span)
                // Completely after the edited region.
                s >= changeEnd -> {
                    val ns = (s + delta).coerceIn(0, newLen)
                    val ne = (e + delta).coerceIn(ns, newLen)
                    if (ne > ns) out.add(span.copy(start = ns, end = ne))
                }
                else -> {
                    // Preserve left and right surviving halves outside the replaced region.
                    if (s < changeStart) {
                        val ls = s.coerceIn(0, newLen)
                        val le = changeStart.coerceIn(ls, newLen)
                        if (le > ls) out.add(span.copy(start = ls, end = le))
                    }
                    if (e > changeEnd) {
                        val rs = (changeEnd + delta).coerceIn(0, newLen)
                        val re = (e + delta).coerceIn(rs, newLen)
                        if (re > rs) out.add(span.copy(start = rs, end = re))
                    }
                }
            }
        }
        return out
    }

    private fun normalizeSpans(
        spans: List<RichTextMarkup.SpanRange>,
        maxLen: Int
    ): MutableList<RichTextMarkup.SpanRange> {
        if (spans.isEmpty() || maxLen <= 0) return mutableListOf()
        val sorted = spans.mapNotNull { span ->
            val s = span.start.coerceIn(0, maxLen)
            val e = span.end.coerceIn(s, maxLen)
            if (e > s) RichTextMarkup.SpanRange(s, e, span.style) else null
        }.sortedWith(compareBy<RichTextMarkup.SpanRange> { it.start }.thenBy { it.end })
        if (sorted.size <= 1) return sorted.toMutableList()

        val merged = mutableListOf<RichTextMarkup.SpanRange>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.style == cur.style && next.start <= cur.end) {
                cur = cur.copy(end = maxOf(cur.end, next.end))
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }
}
