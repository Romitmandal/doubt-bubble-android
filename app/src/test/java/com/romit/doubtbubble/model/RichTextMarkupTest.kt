package com.romit.doubtbubble.model

import com.romit.doubtbubble.data.BackupArchiveManager
import com.romit.doubtbubble.data.DoubtJsonCodec
import com.romit.doubtbubble.data.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class RichTextMarkupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun regression_observedNestedStackedColorTagsWithUnderlineRenderCleanly() {
        val raw = "[blue][green][green][red]__cos θtan θ__[/red][/green][/green][/blue]"
        val parsed = RichTextMarkup.parse(raw)

        assertEquals("cos θtan θ", parsed.plainText)
        assertFalse(parsed.plainText.contains("[blue]"))
        assertFalse(parsed.plainText.contains("[green]"))
        assertFalse(parsed.plainText.contains("[red]"))
        assertFalse(parsed.plainText.contains("__"))

        val colors = parsed.spans.filter { it.style is RichTextMarkup.Style.Color }
        assertEquals(1, colors.size)
        assertEquals(
            RichTextMarkup.SpanRange(0, "cos θtan θ".length, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED)),
            colors.single()
        )
        assertTrue(
            parsed.spans.contains(
                RichTextMarkup.SpanRange(0, "cos θtan θ".length, RichTextMarkup.Style.Underline)
            )
        )
    }

    @Test
    fun eachSupportedColor_parsesIndividuallyAndCaseInsensitively() {
        val samples = listOf(
            "[red]alpha[/red]" to RichTextMarkup.ColorName.RED,
            "[green]beta[/green]" to RichTextMarkup.ColorName.GREEN,
            "[yellow]gamma[/yellow]" to RichTextMarkup.ColorName.YELLOW,
            "[BLUE]delta[/blue]" to RichTextMarkup.ColorName.BLUE
        )
        for ((raw, expectedColor) in samples) {
            val parsed = RichTextMarkup.parse(raw)
            val expectedWord = raw.substringAfter("]").substringBefore("[/")
            assertEquals(expectedWord, parsed.plainText)
            assertEquals(
                listOf(RichTextMarkup.SpanRange(0, expectedWord.length, RichTextMarkup.Style.Color(expectedColor))),
                parsed.spans
            )
        }
    }

    @Test
    fun multipleColorChanges_inOneParagraph_innermostColorAlwaysWins() {
        val redOuter = RichTextMarkup.parse("[red]a [blue]b[/blue] c[/red]")
        assertEquals("a b c", redOuter.plainText)
        assertEquals(
            listOf(
                RichTextMarkup.SpanRange(0, 2, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED)),
                RichTextMarkup.SpanRange(2, 3, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE)),
                RichTextMarkup.SpanRange(3, 5, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED))
            ),
            redOuter.spans
        )

        val blueOuter = RichTextMarkup.parse("[blue]a [red]b[/red] c[/blue]")
        assertEquals("a b c", blueOuter.plainText)
        assertEquals(
            listOf(
                RichTextMarkup.SpanRange(0, 2, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE)),
                RichTextMarkup.SpanRange(2, 3, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED)),
                RichTextMarkup.SpanRange(3, 5, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE))
            ),
            blueOuter.spans
        )
    }

    @Test
    fun boldUnderlineAndColor_combineCorrectly() {
        val parsed = RichTextMarkup.parse("**__[green]Final[/green]__** result")
        assertEquals("Final result", parsed.plainText)
        assertTrue(parsed.spans.contains(RichTextMarkup.SpanRange(0, 5, RichTextMarkup.Style.Bold)))
        assertTrue(parsed.spans.contains(RichTextMarkup.SpanRange(0, 5, RichTextMarkup.Style.Underline)))
        assertTrue(
            parsed.spans.contains(
                RichTextMarkup.SpanRange(0, 5, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.GREEN))
            )
        )
    }

    @Test
    fun applyWrapper_replacesColorAndPreventsStackedDuplicates() {
        // Empty cursor tapping Blue -> Green -> Green -> Red replaces instead of stacking.
        val r1 = RichTextMarkup.applyWrapper("", 0, 0, "[blue]", "[/blue]")
        assertEquals("[blue][/blue]", r1.text)
        val r2 = RichTextMarkup.applyWrapper(r1.text, r1.selectionStart, r1.selectionEnd, "[green]", "[/green]")
        assertEquals("[green][/green]", r2.text)
        val r3 = RichTextMarkup.applyWrapper(r2.text, r2.selectionStart, r2.selectionEnd, "[green]", "[/green]")
        assertEquals("", r3.text)
        val r4 = RichTextMarkup.applyWrapper(r2.text, r2.selectionStart, r2.selectionEnd, "[red]", "[/red]")
        assertEquals("[red][/red]", r4.text)

        // Selection wrapped in stacked legacy color tags collapses cleanly to one tag.
        val legacy = "[blue][green][green][red]cos θ[/red][/green][/green][/blue]"
        val start = legacy.indexOf("cos θ")
        val end = start + "cos θ".length
        val collapsed = RichTextMarkup.applyWrapper(legacy, start, end, "[yellow]", "[/yellow]")
        assertEquals("[yellow]cos θ[/yellow]", collapsed.text)
        assertEquals("cos θ", collapsed.text.substring(collapsed.selectionStart, collapsed.selectionEnd))

        // Repeated empty Bold/Underline taps toggle off cleanly instead of producing ******** / ____.
        val b1 = RichTextMarkup.applyWrapper("", 0, 0, "**", "**")
        assertEquals("****", b1.text)
        val b2 = RichTextMarkup.applyWrapper(b1.text, b1.selectionStart, b1.selectionEnd, "**", "**")
        assertEquals("", b2.text)

        val u1 = RichTextMarkup.applyWrapper("", 0, 0, "__", "__")
        assertEquals("____", u1.text)
        val u2 = RichTextMarkup.applyWrapper(u1.text, u1.selectionStart, u1.selectionEnd, "__", "__")
        assertEquals("", u2.text)
    }

    @Test
    fun applyWrapper_editingExistingFormattedText_preservesAppearance() {
        val initial = "Solve [blue]sin θ[/blue] = 1/2"
        val start = initial.indexOf("sin θ")
        val end = start + "sin θ".length
        val recolored = RichTextMarkup.applyWrapper(initial, start, end, "[red]", "[/red]")
        assertEquals("Solve [red]sin θ[/red] = 1/2", recolored.text)

        val bolded = RichTextMarkup.applyWrapper(
            recolored.text,
            recolored.selectionStart,
            recolored.selectionEnd,
            "**",
            "**"
        )
        assertEquals("Solve [red]**sin θ**[/red] = 1/2", bolded.text)
        val parsed = RichTextMarkup.parse(bolded.text)
        assertEquals("Solve sin θ = 1/2", parsed.plainText)
        assertTrue(parsed.spans.contains(RichTextMarkup.SpanRange(6, 11, RichTextMarkup.Style.Bold)))
        assertTrue(
            parsed.spans.contains(
                RichTextMarkup.SpanRange(6, 11, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED))
            )
        )
    }

    @Test
    fun plainTextUnknownAndMalformedTags_areHandledGracefully() {
        val plain = "Plain note [Maths] with x = 2 * 3 and a__b"
        assertEquals(plain, RichTextMarkup.parse(plain).plainText)
        assertTrue(RichTextMarkup.parse(plain).spans.isEmpty())

        val unknown = "[purple]keep[/purple] [Step 1] [red][/red] **** ____"
        assertEquals("[purple]keep[/purple] [Step 1]   ", RichTextMarkup.stripFormatting(unknown))

        val unclosed = "Prefix [red]stays literal"
        assertEquals(unclosed, RichTextMarkup.stripFormatting(unclosed))

        val strayClose = "Prefix [/blue] suffix"
        assertEquals(strayClose, RichTextMarkup.stripFormatting(strayClose))

        val crossed = RichTextMarkup.parse("[red]foo [blue]bar[/red] baz[/blue]")
        assertEquals("foo bar baz", crossed.plainText)
        assertEquals(
            listOf(
                RichTextMarkup.SpanRange(0, 4, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.RED)),
                RichTextMarkup.SpanRange(4, 11, RichTextMarkup.Style.Color(RichTextMarkup.ColorName.BLUE))
            ),
            crossed.spans
        )
    }

    @Test
    fun searchAndPlainCopy_stripFormattingTokensWithoutBreakingBrackets() {
        val content = "[Maths] Check [blue]cos θ[/blue] and [red]tan θ[/red]"
        val stripped = RichTextMarkup.stripFormatting(content)
        assertEquals("[Maths] Check cos θ and tan θ", stripped)
        assertTrue(stripped.lowercase().contains("cos θ"))
        assertFalse(stripped.lowercase().contains("blue"))
        assertFalse(stripped.lowercase().contains("[red]"))
    }

    @Test
    fun formattingPersistsAcrossJsonSaveReload_andBackupArchiveRoundTrip() {
        val item = DoubtItem(
            id = "fmt1",
            title = "Trig Identity",
            content = "[blue]__cos θ[/blue] [red]tan θ__[/red]",
            dateIso = "2026-12-26",
            createdAtMillis = 1234L,
            category = DoubtItem.CATEGORY_DOUBT,
            isVaulted = true,
            vaultSubjectId = "sub1",
            solutionText = "**[green]sin θ[/green]**"
        )

        // JSON persistence round-trip
        val json = DoubtJsonCodec.toJsonObject(item)
        val reloaded = DoubtJsonCodec.parseItem(json)
        assertEquals(item.content, reloaded.content)
        assertEquals(item.solutionText, reloaded.solutionText)
        assertEquals("cos θ tan θ", RichTextMarkup.stripFormatting(reloaded.content))
        assertEquals("sin θ", RichTextMarkup.stripFormatting(reloaded.solutionText))

        // Backup archive export -> import round-trip
        val srcDir = tempFolder.newFolder("fmt_src")
        val dstDir = tempFolder.newFolder("fmt_dst")
        val baos = ByteArrayOutputStream()
        BackupArchiveManager.exportArchiveToStream(
            source = BackupArchiveManager.ExportSource(
                doubts = listOf(item),
                subjects = listOf(VaultSubject("sub1", "Maths", "#76A9FA", 0, 1L)),
                chapters = emptyList(),
                vaultJson = VaultRepository.buildJsonObject(
                    listOf(VaultSubject("sub1", "Maths", "#76A9FA", 0, 1L)),
                    emptyList()
                ),
                sourcePackage = "com.romit.doubtbubble",
                capturesDir = File(srcDir, "doubt_captures").apply { mkdirs() },
                attachmentsDir = File(srcDir, "doubt_attachments").apply { mkdirs() }
            ),
            outputStream = baos
        )

        val plan = BackupArchiveManager.importFromStream(
            inputStream = ByteArrayInputStream(baos.toByteArray()),
            context = BackupArchiveManager.ImportContext(
                baseDir = dstDir,
                capturesDir = File(dstDir, "doubt_captures").apply { mkdirs() },
                attachmentsDir = File(dstDir, "doubt_attachments").apply { mkdirs() },
                vaultFile = File(dstDir, "vault_folders.json"),
                doubtsFile = File(dstDir, "doubts.json"),
                existingDoubts = emptyList(),
                existingSubjects = emptyList(),
                existingChapters = emptyList(),
                initialShortCodeCounter = 1,
                isDoubtsReadOnly = false,
                isVaultReadOnly = false
            )
        )
        assertTrue(plan.result.isFullySuccessful)
        assertEquals(item.content, plan.addedDoubts.single().content)
        assertEquals(item.solutionText, plan.addedDoubts.single().solutionText)
    }
}
