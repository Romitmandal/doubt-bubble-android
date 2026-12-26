package com.romit.doubtbubble.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoubtItemTest {

    @Test
    fun normalizeTags_enforcesMaxAndExemptsCopyTag() {
        val raw = listOf("T1", "T2", "T3", "T4", "T5", "T6", "T7", "copy", "t1")
        val result = DoubtItem.normalizeTags(raw)
        assertEquals(listOf("T1", "T2", "T3", "T4", "T5", "T6", "copy"), result)
    }

    @Test
    fun syncCategorySuffix_roundTripsThroughNote() {
        val start = "#01 • OR"
        val asNote = DoubtItem.syncCategorySuffix(start, DoubtItem.CATEGORY_NOTE, forceAppendForCapture = true)
        assertEquals("#01", asNote)
        val asDoubt = DoubtItem.syncCategorySuffix(asNote, DoubtItem.CATEGORY_DOUBT, forceAppendForCapture = true)
        assertEquals("#01 • DOUBT", asDoubt)
    }

    @Test
    fun shortCode_formatAndParse() {
        assertEquals("DB-01", DoubtItem.formatShortCode(1))
        assertEquals("DB-12", DoubtItem.formatShortCode(12))
        assertEquals(7, DoubtItem.parseShortCodeNumber("db-07"))
        assertNull(DoubtItem.parseShortCodeNumber("invalid"))
    }

    @Test
    fun cleanOcrText_normalizesWhitespaceAndCapsLength() {
        val messy = "  Hello   world \r\n\r\n   line   two  "
        assertEquals("Hello world\nline two", DoubtItem.cleanOcrText(messy))

        val huge = "word ".repeat(200)
        val cleaned = DoubtItem.cleanOcrText(huge)
        assertTrue(cleaned.length <= DoubtItem.MAX_OCR_LENGTH)
    }
}
