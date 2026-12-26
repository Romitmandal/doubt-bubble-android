package com.romit.doubtbubble.data

import com.romit.doubtbubble.model.DoubtItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DoubtRepositoryLogicTest {

    private fun item(
        id: String,
        title: String,
        category: String,
        vaultSubjectId: String = "sub1",
        imagePath: String? = null,
        tags: List<String> = emptyList(),
        trashed: Boolean = false,
        createdAt: Long = 1000L
    ) = DoubtItem(
        id = id,
        title = title,
        content = "content-$id",
        dateIso = "2026-12-26",
        createdAtMillis = createdAt,
        imagePath = imagePath,
        category = category,
        vaultSubjectId = vaultSubjectId,
        isVaulted = true,
        tags = tags,
        trashed = trashed
    )

    @Test
    fun deduplicateAggregatedItems_keepsNonCopyNoteWithSameTitle() {
        val doubt = item(id = "d1", title = "Doubt 1", category = DoubtItem.CATEGORY_DOUBT)
        val unrelatedNote = item(id = "n1", title = "Doubt 1", category = DoubtItem.CATEGORY_NOTE)

        val result = DoubtRepository.deduplicateAggregatedItems(listOf(doubt, unrelatedNote))

        assertEquals(2, result.size)
        assertTrue(result.any { it.id == "d1" })
        assertTrue(result.any { it.id == "n1" })
    }

    @Test
    fun deduplicateAggregatedItems_hidesCopiedTextOnlyNoteMatchingDoubtTitle() {
        val doubt = item(id = "d1", title = "[Maths] Doubt 1", category = DoubtItem.CATEGORY_DOUBT)
        val copiedNote = item(
            id = "n_copy",
            title = "Doubt 1",
            category = DoubtItem.CATEGORY_NOTE,
            tags = listOf(DoubtItem.TAG_COPY)
        )

        val result = DoubtRepository.deduplicateAggregatedItems(listOf(doubt, copiedNote))

        assertEquals(listOf("d1"), result.map { it.id })
    }

    @Test
    fun deduplicateAggregatedItems_deduplicatesSharedImagePreferringNonCopy() {
        val original = item(
            id = "orig",
            title = "Q1",
            category = DoubtItem.CATEGORY_DOUBT,
            imagePath = "/data/files/doubt_captures/q1.jpg",
            createdAt = 10L
        )
        val copied = item(
            id = "copy",
            title = "Q1",
            category = DoubtItem.CATEGORY_DOUBT,
            imagePath = "/data/files/doubt_captures/q1.jpg",
            tags = listOf(DoubtItem.TAG_COPY),
            createdAt = 20L
        )

        val result = DoubtRepository.deduplicateAggregatedItems(listOf(copied, original))

        assertEquals(listOf("orig"), result.map { it.id })
    }

    @Test
    fun deduplicateAggregatedItems_excludesTrashedItems() {
        val active = item(id = "a1", title = "Active", category = DoubtItem.CATEGORY_DOUBT)
        val trashed = item(id = "t1", title = "Trashed", category = DoubtItem.CATEGORY_DOUBT, trashed = true)

        val result = DoubtRepository.deduplicateAggregatedItems(listOf(active, trashed))

        assertEquals(listOf("a1"), result.map { it.id })
    }

    @Test
    fun shouldRunAutoBackfill_skipsBackfillWhenMalformedBackupFailed() {
        val dummyBackup = File("doubts.json.corrupt-20261226.bak")

        assertTrue(DoubtRepository.shouldRunAutoBackfill(skippedEntries = 0, backupFile = null))
        assertTrue(DoubtRepository.shouldRunAutoBackfill(skippedEntries = 2, backupFile = dummyBackup))
        assertFalse(DoubtRepository.shouldRunAutoBackfill(skippedEntries = 1, backupFile = null))
    }

    @Test
    fun resolveSolvedTransition_marksOriginalAndCopySolvedIdempotently() {
        val original = item(id = "orig-1", title = "Q1", category = DoubtItem.CATEGORY_DOUBT)
        val (solvedOrig, origChanged) = DoubtRepository.resolveSolvedTransition(original, true)
        assertTrue(origChanged)
        assertTrue(solvedOrig.resolved)
        assertTrue(solvedOrig.isSolved)
        assertTrue(solvedOrig.isEffectivelySolved)

        // Calling Got It! again on an already-solved item must be a no-op (not a failure).
        val (againOrig, againChanged) = DoubtRepository.resolveSolvedTransition(solvedOrig, true)
        assertFalse(againChanged)
        assertTrue(againOrig.isEffectivelySolved)

        val copy = item(
            id = "copy-1",
            title = "Q1 Copy",
            category = DoubtItem.CATEGORY_DOUBT,
            tags = listOf(DoubtItem.TAG_COPY)
        )
        val (solvedCopy, copyChanged) = DoubtRepository.resolveSolvedTransition(copy, true)
        assertTrue(copyChanged)
        assertTrue(solvedCopy.resolved && solvedCopy.isSolved)

        // Syncs legacy mismatched resolved/isSolved flags cleanly.
        val legacy = original.copy(resolved = true, isSolved = false)
        val (synced, syncChanged) = DoubtRepository.resolveSolvedTransition(legacy, true)
        assertTrue(syncChanged)
        assertTrue(synced.resolved && synced.isSolved)

        // Marks solved item unsolved cleanly.
        val (unsolved, unsolvedChanged) = DoubtRepository.resolveSolvedTransition(solvedOrig, false)
        assertTrue(unsolvedChanged)
        assertFalse(unsolved.resolved)
        assertFalse(unsolved.isSolved)
        assertFalse(unsolved.isEffectivelySolved)
    }
}
