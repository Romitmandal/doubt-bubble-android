package com.romit.doubtbubble.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RichTextDocumentTest {

    @Test
    fun screenshotRegression_emptyBlueTagsLoadCleanlyWithoutLiteralMarkup() {
        val doc = RichTextDocument()
        doc.loadMarkup("Jqif[blue][/blue]hdydyldudufix[blue][/blue]")

        assertEquals("Jqifhdydyldudufix", doc.text)
        assertFalse(doc.text.contains("[blue]"))
        assertFalse(doc.text.contains("[/blue]"))
        assertTrue(doc.allSpans().isEmpty())
        assertEquals("Jqifhdydyldudufix", doc.serialize())
    }

    @Test
    fun emptyCursorColorTyping_neverInsertsLiteralTagsAndStylesInsertedText() {
        val doc = RichTextDocument()
        doc.loadMarkup("")

        // Type plain "Jqif"
        doc.onTextReplaced("Jqif", startRaw = 0, beforeLenRaw = 0, insertedLenRaw = 4)
        assertEquals("Jqif", doc.text)
        assertNull(doc.activeColor)

        // Tap Blue with empty cursor -> activates BLUE without inserting tags
        val blueChanged = doc.toggleColor(4, 4, RichTextMarkup.ColorName.BLUE)
        assertFalse(blueChanged)
        assertEquals(RichTextMarkup.ColorName.BLUE, doc.activeColor)
        assertEquals("Jqif", doc.text)

        // Type "hello" -> automatically styled BLUE
        doc.onTextReplaced("Jqifhello", startRaw = 4, beforeLenRaw = 0, insertedLenRaw = 5)
        assertEquals("Jqifhello", doc.text)
        assertFalse(doc.text.contains("[blue]"))

        // Switch to Red with empty cursor, type "world"
        doc.toggleColor(9, 9, RichTextMarkup.ColorName.RED)
        assertEquals(RichTextMarkup.ColorName.RED, doc.activeColor)
        doc.onTextReplaced("Jqifhelloworld", startRaw = 9, beforeLenRaw = 0, insertedLenRaw = 5)

        // Toggle Red off, type "!"
        doc.toggleColor(14, 14, RichTextMarkup.ColorName.RED)
        assertNull(doc.activeColor)
        doc.onTextReplaced("Jqifhelloworld!", startRaw = 14, beforeLenRaw = 0, insertedLenRaw = 1)

        val serialized = doc.serialize()
        assertEquals("Jqif[blue]hello[/blue][red]world[/red]!", serialized)

        // Re-parse verifies visual rendering matches editor exactly
        val reparsed = RichTextMarkup.parse(serialized)
        assertEquals("Jqifhelloworld!", reparsed.plainText)
        assertEquals(
            listOf(
                RichTextMarkup.SpanRange(4, 9, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE)),
                RichTextMarkup.SpanRange(9, 14, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED))
            ),
            reparsed.spans
        )
    }

    @Test
    fun selectionColoring_switchingAndTogglingOff_preservesNeighbors() {
        val doc = RichTextDocument()
        doc.loadMarkup("Solve cos θ now")

        // Select "cos θ" (6..11) -> Blue
        assertTrue(doc.toggleColor(6, 11, RichTextMarkup.ColorName.BLUE))
        assertEquals("Solve [blue]cos θ[/blue] now", doc.serialize())

        // Switch same selection -> Green (replaces Blue cleanly)
        assertTrue(doc.toggleColor(6, 11, RichTextMarkup.ColorName.GREEN))
        assertEquals("Solve [green]cos θ[/green] now", doc.serialize())

        // Partial sub-selection "os " (7..10) -> Red (preserves outer Green neighbors)
        assertTrue(doc.toggleColor(7, 10, RichTextMarkup.ColorName.RED))
        assertEquals("Solve [green]c[/green][red]os [/red][green]θ[/green] now", doc.serialize())

        // Re-tap Red on "os " -> toggles Red off cleanly
        assertTrue(doc.toggleColor(7, 10, RichTextMarkup.ColorName.RED))
        assertEquals("Solve [green]c[/green]os [green]θ[/green] now", doc.serialize())
    }

    @Test
    fun boldUnderlineColorAndMathChemSymbols_combineAndSerializeCleanly() {
        val doc = RichTextDocument()
        doc.loadMarkup("Result: ")

        val end = doc.text.length
        doc.toggleColor(end, end, RichTextMarkup.ColorName.YELLOW)
        doc.toggleBold(end, end)
        doc.toggleUnderline(end, end)

        // Simulate inserting Math symbol "cos θ" and Chem symbol "H₂O" from SymbolsStripView
        doc.onTextReplaced("Result: cos θ", startRaw = end, beforeLenRaw = 0, insertedLenRaw = 5)
        val afterMath = doc.text.length
        doc.onTextReplaced("Result: cos θ → H₂O", startRaw = afterMath, beforeLenRaw = 0, insertedLenRaw = 6)

        val serialized = doc.serialize()
        assertEquals("Result: [yellow]**__cos θ → H₂O__**[/yellow]", serialized)

        val reparsed = RichTextMarkup.parse(serialized)
        assertEquals("Result: cos θ → H₂O", reparsed.plainText)
        assertTrue(reparsed.spans.contains(RichTextMarkup.SpanRange(8, 19, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.YELLOW))))
        assertTrue(reparsed.spans.contains(RichTextMarkup.SpanRange(8, 19, RichTextMarkup.Style.Bold)))
        assertTrue(reparsed.spans.contains(RichTextMarkup.SpanRange(8, 19, RichTextMarkup.Style.Underline)))
    }

    @Test
    fun separateQuestionAndSolutionEditors_doNotCrossContaminate() {
        val contentDoc = RichTextDocument()
        val solutionDoc = RichTextDocument()

        contentDoc.loadMarkup("Question text")
        solutionDoc.loadMarkup("Solution text")

        contentDoc.toggleColor(0, 8, RichTextMarkup.ColorName.BLUE)
        solutionDoc.toggleColor(0, 8, RichTextMarkup.ColorName.GREEN)

        assertEquals("[blue]Question[/blue] text", contentDoc.serialize())
        assertEquals("[green]Solution[/green] text", solutionDoc.serialize())
    }

    @Test
    fun saveReopenAndReEditColor_roundTripsLosslessly() {
        val doc1 = RichTextDocument()
        doc1.loadMarkup("Step: sin θ")
        doc1.toggleColor(6, 11, RichTextMarkup.ColorName.BLUE)
        val saved1 = doc1.serialize()
        assertEquals("Step: [blue]sin θ[/blue]", saved1)

        // Reopen into fresh editor controller document
        val doc2 = RichTextDocument()
        doc2.loadMarkup(saved1)
        assertEquals("Step: sin θ", doc2.text)
        assertFalse(doc2.text.contains("[blue]"))

        // Switch color Blue -> Red and save again
        doc2.toggleColor(6, 11, RichTextMarkup.ColorName.RED)
        val saved2 = doc2.serialize()
        assertEquals("Step: [red]sin θ[/red]", saved2)

        // Verify persistence after restart via parse
        val afterRestart = RichTextMarkup.parse(saved2)
        assertEquals("Step: sin θ", afterRestart.plainText)
        assertEquals(
            listOf(RichTextMarkup.SpanRange(6, 11, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED))),
            afterRestart.spans
        )
    }

    @Test
    fun legacyMalformedMarkupAndUnknownBrackets_areSafeInEditor() {
        val stacked = RichTextDocument()
        stacked.loadMarkup("[blue][green][green][red]__cos θtan θ__[/red][/green][/green][/blue]")
        assertEquals("cos θtan θ", stacked.text)
        assertEquals("[red]__cos θtan θ__[/red]", stacked.serialize())

        val brackets = RichTextDocument()
        brackets.loadMarkup("[Maths] [Step 1] check")
        assertEquals("[Maths] [Step 1] check", brackets.text)
        brackets.toggleColor(17, 22, RichTextMarkup.ColorName.BLUE)
        assertEquals("[Maths] [Step 1] [blue]check[/blue]", brackets.serialize())

        val plain = RichTextDocument()
        plain.loadMarkup("Ordinary plain text")
        assertEquals("Ordinary plain text", plain.serialize())
    }

    @Test
    fun cursorStyleSyncAndBackspace_updateSpansAndActiveIndicators() {
        val doc = RichTextDocument()
        doc.loadMarkup("a [red]**bc**[/red] d")
        assertEquals("a bc d", doc.text)

        // Cursor after "b" (index 3) inherits RED + BOLD
        doc.syncActiveStyleFromSelection(3, 3)
        assertEquals(RichTextMarkup.ColorName.RED, doc.activeColor)
        assertTrue(doc.activeBold)
        assertFalse(doc.activeUnderline)

        // Cursor on plain "a" (index 1) clears active indicators
        doc.syncActiveStyleFromSelection(1, 1)
        assertNull(doc.activeColor)
        assertFalse(doc.activeBold)

        // Backspace deletes "c" at index 3
        doc.onTextReplaced("a b d", startRaw = 3, beforeLenRaw = 1, insertedLenRaw = 0)
        assertEquals("a [red]**b**[/red] d", doc.serialize())

        // Deleting "b" cleans out the now-empty span completely
        doc.onTextReplaced("a  d", startRaw = 2, beforeLenRaw = 1, insertedLenRaw = 0)
        assertEquals("a  d", doc.serialize())
    }

    @Test
    fun serialize_emptyAndOutOfBoundsSpans_areDiscardedSafely() {
        val result = RichTextMarkup.serialize(
            "abc",
            listOf(
                RichTextMarkup.SpanRange(2, 2, RichTextMarkup.Style.Bold),
                RichTextMarkup.SpanRange(10, 20, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED)),
                RichTextMarkup.SpanRange(0, 3, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE))
            )
        )
        assertEquals("[blue]abc[/blue]", result)
    }
}
