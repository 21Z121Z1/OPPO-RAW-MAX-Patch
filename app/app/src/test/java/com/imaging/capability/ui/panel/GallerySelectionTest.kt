package com.imaging.capability.ui.panel

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM checks against the real Compose [SnapshotStateMap] used by production. */
class GallerySelectionTest {
    private val names = listOf("a", "b", "c", "d", "e", "f")

    private fun selectionOf(vararg ids: String): SnapshotStateMap<String, Boolean> =
        mutableStateMapOf<String, Boolean>().apply { ids.forEach { put(it, true) } }

    private fun assertMembership(expected: Set<String>, actual: Map<String, Boolean>) {
        assertEquals(expected, actual.keys.toSet())
        assertTrue(actual.values.all { it })
    }

    private fun assertSaved(expected: Set<String>, saved: List<String>) {
        assertEquals(expected, saved.toSet())
        assertEquals(expected.size, saved.size)
    }

    @Test
    fun addingAcrossAlreadySelectedItemsCountsOnlyRealChangesAndCancelRestoresOriginal() {
        val selection = selectionOf("b")
        val range = SelectionRange(0, { names[it] }, selection)

        assertTrue(range.adding)
        assertEquals(1, range.count)
        assertTrue(range.move(4))
        // b was already selected; a, c, d, e are new. Range is anchor..cursor inclusive.
        assertMembership(setOf("a", "b", "c", "d", "e"), selection)
        assertEquals(4, range.count)

        range.cancel()
        assertMembership(setOf("b"), selection)
    }

    @Test
    fun reverseDeselectRestoresTraversedMembersButNotTheAnchor() {
        val selection = selectionOf("a", "b", "c", "d")
        val range = SelectionRange(2, { names[it] }, selection)

        assertFalse(range.adding)
        assertTrue(range.move(1))
        assertMembership(setOf("a", "d"), selection)
        assertEquals(2, range.count)

        assertTrue(range.move(2))
        assertMembership(setOf("a", "b", "d"), selection)
        assertEquals(1, range.count)

        range.cancel()
        assertMembership(setOf("a", "b", "c", "d"), selection)
    }

    @Test
    fun crossingTheAnchorRestoresLeftItemsAndUndoesThemInSavedPreview() {
        val selection = selectionOf("a", "c", "d", "e")
        val range = SelectionRange(2, { names[it] }, selection)

        assertTrue(range.move(0))
        assertMembership(setOf("d", "e"), selection)
        assertEquals(2, range.count)

        assertTrue(range.move(4))
        // c is the anchor (stays deselected); a is restored after crossing it; d/e are removed.
        assertMembership(setOf("a"), selection)
        assertEquals(3, range.count)

        val saved = savedSelectionKeys(selection, range)
        assertSaved(setOf("a", "c", "d", "e"), saved)
        // Saving reconstructs on a detached set only; the live preview is still provisional.
        assertMembership(setOf("a"), selection)

        range.cancel()
        assertMembership(setOf("a", "c", "d", "e"), selection)
    }

    @Test
    fun savingDuringAddingPreviewReturnsOriginalWithoutMutatingIt() {
        val selection = selectionOf("b", "d")
        val range = SelectionRange(0, { names[it] }, selection)
        assertTrue(range.move(4))
        assertMembership(setOf("a", "b", "c", "d", "e"), selection)

        val saved = savedSelectionKeys(selection, range)
        assertSaved(setOf("b", "d"), saved)
        assertMembership(setOf("a", "b", "c", "d", "e"), selection)

        range.cancel()
        assertMembership(setOf("b", "d"), selection)
    }

    @Test
    fun savingDuringRetractedDeselectPreviewDoesNotCommitOrPollute() {
        val selection = selectionOf("a", "b", "c", "d")
        val range = SelectionRange(2, { names[it] }, selection)
        assertTrue(range.move(1))
        assertTrue(range.move(2))
        assertMembership(setOf("a", "b", "d"), selection)

        assertSaved(setOf("a", "b", "c", "d"), savedSelectionKeys(selection, range))
        assertMembership(setOf("a", "b", "d"), selection)

        range.cancel()
        assertMembership(setOf("a", "b", "c", "d"), selection)
    }

    @Test
    fun onceDragIsCommittedAndInactiveSavedKeysAreTheNewSelection() {
        val selection = selectionOf("a", "d")
        val range = SelectionRange(1, { names[it] }, selection)
        assertTrue(range.move(3))
        assertMembership(setOf("a", "b", "c", "d"), selection)

        // While active, save still sees the pre-drag selection only.
        assertSaved(setOf("a", "d"), savedSelectionKeys(selection, range))
        // Normal UP commit leaves the preview membership in place and drops the active range.
        assertSaved(setOf("a", "b", "c", "d"), savedSelectionKeys(selection, null))
    }

    @Test
    fun deselectingAcrossUnselectedItemsHasSingleCountChange() {
        val selection = selectionOf("a", "c")
        val range = SelectionRange(2, { names[it] }, selection)

        assertFalse(range.adding)
        assertTrue(range.move(4))
        assertMembership(setOf("a"), selection)
        assertEquals(1, range.count)
        assertSaved(setOf("a"), savedSelectionKeys(selection, null))
    }

    @Test
    fun pruneSelectionForRawFilterRemovesNonRawItemsAndKeepsRawOnes() {
        val selection = selectionOf("raw-1", "jpeg-1", "raw-2", "png-1")
        val rawUris = setOf("raw-1", "raw-2", "raw-3")

        assertEquals(2, pruneSelectionForRawFilter(selection, rawUris))
        assertMembership(setOf("raw-1", "raw-2"), selection)

        // Idempotent once only RAW items remain; unrelated allowed keys are never invented.
        assertEquals(0, pruneSelectionForRawFilter(selection, rawUris))
        assertMembership(setOf("raw-1", "raw-2"), selection)

        // An all-non-RAW selection is cleared completely and reports every removed item.
        val onlyNonRaw = selectionOf("jpeg-1", "jpeg-2", "png-1")
        assertEquals(3, pruneSelectionForRawFilter(onlyNonRaw, rawUris))
        assertTrue(onlyNonRaw.isEmpty())
        assertEquals(0, pruneSelectionForRawFilter(onlyNonRaw, rawUris))

        // Empty selection and empty RAW set are both harmless.
        val empty = selectionOf()
        assertEquals(0, pruneSelectionForRawFilter(empty, rawUris))
        assertTrue(empty.isEmpty())
    }

    @Test
    fun zeroSelectedHorizontalSwipeIsRecognisedAsRangeDragWhileVerticalStaysNative() {
        val slop = 8f
        // Below touch slop the gesture is still undecided.
        assertEquals(null, classifyRangeDragIntent(4f, -6f, slop))
        assertEquals(null, classifyRangeDragIntent(-8f, 0f, slop))

        // Horizontal dominance starts selection even with zero previously selected items.
        assertEquals(RangeDragIntent.HorizontalSelection, classifyRangeDragIntent(20f, 3f, slop))
        assertEquals(RangeDragIntent.HorizontalSelection, classifyRangeDragIntent(-20f, 3f, slop))
        assertEquals(RangeDragIntent.HorizontalSelection, classifyRangeDragIntent(25f, 10f, slop))
        // Vertical dominance or a diagonal returns ownership to the LazyVerticalGrid scroller.
        assertEquals(RangeDragIntent.VerticalScroll, classifyRangeDragIntent(5f, 20f, slop))
        assertEquals(RangeDragIntent.VerticalScroll, classifyRangeDragIntent(-5f, -20f, slop))
        assertEquals(RangeDragIntent.VerticalScroll, classifyRangeDragIntent(16f, 12f, slop))

        // The range itself starts cleanly from an empty selection: anchor + swept cells selected.
        val selection = selectionOf()
        val range = SelectionRange(0, { names[it] }, selection)
        assertTrue(range.adding)
        assertEquals(1, range.count)
        assertMembership(setOf("a"), selection)
        assertTrue(range.move(2))
        assertMembership(setOf("a", "b", "c"), selection)
        assertEquals(3, range.count)
        // While the drag is still provisional, savedSelectionKeys preserves pre-drag membership (empty).
        assertEquals(emptySet<String>(), savedSelectionKeys(selection, range).toSet())
        // Once committed (active == null), the swept keys are saved.
        assertEquals(setOf("a", "b", "c"), savedSelectionKeys(selection, null).toSet())
        range.cancel()
        assertTrue(selection.isEmpty())
    }

    @Test
    fun edgeAutoScrollTicksAreThrottledWellBelowActivePointerTicks() {
        assertEquals(55L, selectionTickIntervalMs(pointerSample = true))
        assertEquals(140L, selectionTickIntervalMs(pointerSample = false))
        assertTrue(selectionTickIntervalMs(pointerSample = false) >= selectionTickIntervalMs(pointerSample = true))
        assertEquals(55L, POINTER_TICK_INTERVAL_MS)
        assertEquals(140L, AUTO_SCROLL_TICK_INTERVAL_MS)
    }
}
