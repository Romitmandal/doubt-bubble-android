package com.romit.doubtbubble.ui

import android.graphics.Typeface
import android.text.Editable
import android.text.Selection
import android.text.SpanWatcher
import android.text.Spannable
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.widget.EditText
import com.romit.doubtbubble.R
import com.romit.doubtbubble.model.RichTextDocument
import com.romit.doubtbubble.model.RichTextMarkup

/**
 * Attaches live WYSIWYG rich-text editing to any standard [EditText] / `TextInputEditText`
 * without ever exposing literal `[blue]`, `[/blue]`, `**`, or `__` tokens in the editor.
 *
 * Uses dedicated span subclasses ([RichColorSpan], [RichBoldSpan], [RichUnderlineSpan])
 * so Android IME composing/spellcheck `UnderlineSpan`s are never confused with user formatting.
 */
class RichTextEditorController private constructor(
    private val editText: EditText,
    private val darkSurface: Boolean
) {
    class RichColorSpan(
        val colorName: RichTextMarkup.ColorName,
        colorInt: Int
    ) : ForegroundColorSpan(colorInt)

    class RichBoldSpan : StyleSpan(Typeface.BOLD)

    class RichUnderlineSpan : UnderlineSpan()

    private val document = RichTextDocument()
    private var isInternalUpdate = false
    private var isDetached = false
    private var suppressNextSelectionSync = false
    private var lastSelStart = 0
    private var lastSelEnd = 0

    private var pendingStart = 0
    private var pendingBefore = 0
    private var pendingInserted = 0
    private var hasPendingChange = false

    private var activeStyleListener: ((RichTextDocument.ActiveStyle) -> Unit)? = null

    private val textWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            if (isInternalUpdate || isDetached) return
            pendingStart = start
            pendingBefore = count
            pendingInserted = after
            hasPendingChange = true
        }

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (isInternalUpdate || isDetached) return
            pendingStart = start
            pendingBefore = before
            pendingInserted = count
            hasPendingChange = true
            suppressNextSelectionSync = true
            lastSelStart = start + count
            lastSelEnd = start + count
        }

        override fun afterTextChanged(s: Editable?) {
            if (isInternalUpdate || isDetached || s == null) return
            if (!hasPendingChange) return
            hasPendingChange = false

            document.onTextReplaced(
                newText = s.toString(),
                startRaw = pendingStart,
                beforeLenRaw = pendingBefore,
                insertedLenRaw = pendingInserted
            )
            applyDocumentSpansToEditable(s)
            ensureSelectionWatcherAttached(s)
        }
    }

    private val selectionWatcher = object : SpanWatcher {
        override fun onSpanAdded(text: Spannable?, what: Any?, start: Int, end: Int) = Unit
        override fun onSpanRemoved(text: Spannable?, what: Any?, start: Int, end: Int) = Unit
        override fun onSpanChanged(
            text: Spannable?,
            what: Any?,
            ostart: Int,
            oend: Int,
            nstart: Int,
            nend: Int
        ) {
            if (isInternalUpdate || isDetached || text == null) return
            if (what !== Selection.SELECTION_START && what !== Selection.SELECTION_END) return
            val curStart = Selection.getSelectionStart(text).coerceIn(0, text.length)
            val curEnd = Selection.getSelectionEnd(text).coerceIn(0, text.length)
            val minSel = minOf(curStart, curEnd)
            val maxSel = maxOf(curStart, curEnd)

            if (suppressNextSelectionSync) {
                suppressNextSelectionSync = false
                lastSelStart = minSel
                lastSelEnd = maxSel
                return
            }
            if (minSel == lastSelStart && maxSel == lastSelEnd) return
            lastSelStart = minSel
            lastSelEnd = maxSel
            document.syncActiveStyleFromSelection(minSel, maxSel)
            notifyActiveStyleChanged()
        }
    }

    init {
        editText.addTextChangedListener(textWatcher)
        editText.text?.let { ensureSelectionWatcherAttached(it) }
    }

    fun setActiveStyleListener(listener: ((RichTextDocument.ActiveStyle) -> Unit)?) {
        activeStyleListener = listener
    }

    fun currentActiveStyle(): RichTextDocument.ActiveStyle = document.currentActiveStyle()

    fun loadMarkup(raw: CharSequence?) {
        if (isDetached) return
        document.loadMarkup(raw)
        val editable = editText.text
        if (editable != null) {
            isInternalUpdate = true
            try {
                editable.replace(0, editable.length, document.text)
                applyDocumentSpansToEditable(editable)
                ensureSelectionWatcherAttached(editable)
                val end = editable.length
                Selection.setSelection(editable, end, end)
                lastSelStart = end
                lastSelEnd = end
                document.syncActiveStyleFromSelection(end, end)
            } finally {
                isInternalUpdate = false
            }
        }
        notifyActiveStyleChanged()
    }

    fun exportMarkup(): String {
        val editable = editText.text ?: return ""
        val currentText = editable.toString()
        if (currentText != document.text) {
            document.onTextReplaced(
                newText = currentText,
                startRaw = 0,
                beforeLenRaw = document.text.length,
                insertedLenRaw = currentText.length
            )
        }
        return document.serialize()
    }

    fun toggleColor(color: RichTextMarkup.ColorName) {
        if (isDetached) return
        val editable = editText.text ?: return
        val (selStart, selEnd) = currentSelection(editable)
        val spansChanged = document.toggleColor(selStart, selEnd, color)
        if (spansChanged) {
            applyDocumentSpansToEditable(editable)
        }
        lastSelStart = selStart
        lastSelEnd = selEnd
        suppressNextSelectionSync = false
        notifyActiveStyleChanged()
        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
    }

    fun toggleBold() {
        if (isDetached) return
        val editable = editText.text ?: return
        val (selStart, selEnd) = currentSelection(editable)
        val spansChanged = document.toggleBold(selStart, selEnd)
        if (spansChanged) {
            applyDocumentSpansToEditable(editable)
        }
        lastSelStart = selStart
        lastSelEnd = selEnd
        suppressNextSelectionSync = false
        notifyActiveStyleChanged()
        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
    }

    fun toggleUnderline() {
        if (isDetached) return
        val editable = editText.text ?: return
        val (selStart, selEnd) = currentSelection(editable)
        val spansChanged = document.toggleUnderline(selStart, selEnd)
        if (spansChanged) {
            applyDocumentSpansToEditable(editable)
        }
        lastSelStart = selStart
        lastSelEnd = selEnd
        suppressNextSelectionSync = false
        notifyActiveStyleChanged()
        if (!editText.hasFocus()) {
            editText.requestFocus()
        }
    }

    fun detach() {
        if (isDetached) return
        isDetached = true
        activeStyleListener = null
        editText.removeTextChangedListener(textWatcher)
        editText.text?.let { it.removeSpan(selectionWatcher) }
        if (editText.getTag(R.id.tag_rich_text_controller) === this) {
            editText.setTag(R.id.tag_rich_text_controller, null)
        }
    }

    private fun currentSelection(editable: Editable): Pair<Int, Int> {
        val rawStart = editText.selectionStart
        val rawEnd = editText.selectionEnd
        val len = editable.length
        val s = if (rawStart < 0 || rawEnd < 0) len else rawStart.coerceIn(0, len)
        val e = if (rawStart < 0 || rawEnd < 0) len else rawEnd.coerceIn(0, len)
        return minOf(s, e) to maxOf(s, e)
    }

    private fun applyDocumentSpansToEditable(editable: Editable) {
        val prev = isInternalUpdate
        isInternalUpdate = true
        try {
            val len = editable.length
            // Remove ONLY our own rich-text spans; never touch IME composing/spellcheck spans.
            for (span in editable.getSpans(0, len, RichColorSpan::class.java)) {
                editable.removeSpan(span)
            }
            for (span in editable.getSpans(0, len, RichBoldSpan::class.java)) {
                editable.removeSpan(span)
            }
            for (span in editable.getSpans(0, len, RichUnderlineSpan::class.java)) {
                editable.removeSpan(span)
            }

            val palette = SolutionTextFormatter.paletteFor(darkSurface)
            for (range in document.allSpans()) {
                val start = range.start.coerceIn(0, len)
                val end = range.end.coerceIn(start, len)
                if (end <= start) continue
                val span: Any = when (val style = range.style) {
                    RichTextMarkup.Style.Bold -> RichBoldSpan()
                    RichTextMarkup.Style.Underline -> RichUnderlineSpan()
                    is RichTextMarkup.Style.Color -> RichColorSpan(
                        colorName = style.name,
                        colorInt = colorIntFor(palette, style.name)
                    )
                }
                editable.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } finally {
            isInternalUpdate = prev
        }
    }

    private fun ensureSelectionWatcherAttached(spannable: Spannable) {
        val existing = spannable.getSpans(0, spannable.length, SpanWatcher::class.java)
        if (existing.none { it === selectionWatcher }) {
            spannable.setSpan(
                selectionWatcher,
                0,
                spannable.length,
                Spanned.SPAN_INCLUSIVE_INCLUSIVE
            )
        }
    }

    private fun notifyActiveStyleChanged() {
        activeStyleListener?.invoke(document.currentActiveStyle())
    }

    private fun colorIntFor(
        palette: SolutionTextFormatter.Palette,
        name: RichTextMarkup.ColorName
    ): Int = when (name) {
        RichTextMarkup.ColorName.RED -> palette.red
        RichTextMarkup.ColorName.GREEN -> palette.green
        RichTextMarkup.ColorName.YELLOW -> palette.yellow
        RichTextMarkup.ColorName.BLUE -> palette.blue
    }

    companion object {
        fun attach(editText: EditText, darkSurface: Boolean): RichTextEditorController {
            get(editText)?.detach()
            val controller = RichTextEditorController(editText, darkSurface)
            editText.setTag(R.id.tag_rich_text_controller, controller)
            return controller
        }

        fun get(editText: EditText?): RichTextEditorController? {
            if (editText == null) return null
            return editText.getTag(R.id.tag_rich_text_controller) as? RichTextEditorController
        }
    }
}
