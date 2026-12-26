package com.romit.doubtbubble.ui

import com.romit.doubtbubble.model.DoubtItem
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviseLogicTest {

    private fun sampleItem(id: String, tags: List<String> = emptyList()) = DoubtItem(
        id = id,
        title = "Question $id",
        content = "Note $id",
        dateIso = "2026-12-26",
        createdAtMillis = 1000L,
        category = DoubtItem.CATEGORY_DOUBT,
        isVaulted = true,
        tags = tags
    )

    @Test
    fun resolveDeckIndex_handlesEmptySnappedCachedAndOutOfBounds() {
        assertEquals(-1, ReviseActivity.resolveDeckIndex(snappedPos = 0, cachedIndex = 0, deckSize = 0))
        assertEquals(2, ReviseActivity.resolveDeckIndex(snappedPos = 2, cachedIndex = 0, deckSize = 5))
        assertEquals(3, ReviseActivity.resolveDeckIndex(snappedPos = -1, cachedIndex = 3, deckSize = 5))
        assertEquals(0, ReviseActivity.resolveDeckIndex(snappedPos = 9, cachedIndex = 7, deckSize = 4))
    }

    @Test
    fun filterDeckItems_excludesCopiesOnlyForParentQueues() {
        val orig = sampleItem("orig")
        val copy = sampleItem("copy", tags = listOf(DoubtItem.TAG_COPY))
        val raw = listOf(orig, copy)

        val (parentItems, parentSkipped) = ReviseActivity.filterDeckItems(raw, isParentQueue = true)
        assertEquals(listOf("orig"), parentItems.map { it.id })
        assertEquals(1, parentSkipped)

        val (leafItems, leafSkipped) = ReviseActivity.filterDeckItems(raw, isParentQueue = false)
        assertEquals(listOf("orig", "copy"), leafItems.map { it.id })
        assertEquals(0, leafSkipped)
    }
}
