package org.deveco.code.sessions.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionSelectionTest {

    private val orderedIds = listOf("a", "b", "c", "d", "e")

    @Test
    fun `plain click toggles a single row`() {
        val checked = sessionSelectionClick(orderedIds, SessionSelection(), "b", shift = false)
        assertEquals(setOf("b"), checked.checkedIds)
        assertEquals("b", checked.anchorId)

        val unchecked = sessionSelectionClick(orderedIds, checked, "b", shift = false)
        assertEquals(emptySet<String>(), unchecked.checkedIds)
    }

    @Test
    fun `shift click selects every row between the anchor and the target`() {
        val anchor = sessionSelectionClick(orderedIds, SessionSelection(), "b", shift = false)
        val range = sessionSelectionClick(orderedIds, anchor, "d", shift = true)

        assertEquals(listOf("b", "c", "d").toSet(), range.checkedIds)
        assertEquals("b", range.anchorId)
    }

    @Test
    fun `shift click works backward as well`() {
        val anchor = sessionSelectionClick(orderedIds, SessionSelection(), "d", shift = false)
        val range = sessionSelectionClick(orderedIds, anchor, "b", shift = true)

        assertEquals(listOf("b", "c", "d").toSet(), range.checkedIds)
    }

    @Test
    fun `shift clicking again replaces the previous range`() {
        val anchor = sessionSelectionClick(orderedIds, SessionSelection(), "b", shift = false)
        val first = sessionSelectionClick(orderedIds, anchor, "e", shift = true)
        val second = sessionSelectionClick(orderedIds, first, "c", shift = true)

        assertEquals(listOf("b", "c").toSet(), second.checkedIds)
    }

    @Test
    fun `repeating the same shift click clears the range`() {
        val anchor = sessionSelectionClick(orderedIds, SessionSelection(), "b", shift = false)
        val range = sessionSelectionClick(orderedIds, anchor, "d", shift = true)
        val cleared = sessionSelectionClick(orderedIds, range, "d", shift = true)

        assertEquals(emptySet<String>(), cleared.checkedIds)
    }

    @Test
    fun `plain click after a shift range keeps the rest of the range`() {
        val anchor = sessionSelectionClick(orderedIds, SessionSelection(), "b", shift = false)
        val range = sessionSelectionClick(orderedIds, anchor, "d", shift = true)
        val toggled = sessionSelectionClick(orderedIds, range, "c", shift = false)

        assertEquals(setOf("b", "d"), toggled.checkedIds)
        assertEquals("c", toggled.anchorId)
    }

    @Test
    fun `range extends forward from the anchor`() {
        assertEquals(setOf("b", "c", "d"), shiftSelectionRange(orderedIds, "b", "d"))
    }

    @Test
    fun `range extends backward from the anchor`() {
        assertEquals(setOf("b", "c", "d"), shiftSelectionRange(orderedIds, "d", "b"))
    }

    @Test
    fun `anchor and target may be the same row`() {
        assertEquals(setOf("c"), shiftSelectionRange(orderedIds, "c", "c"))
    }

    @Test
    fun `range spans the whole visible order`() {
        assertEquals(orderedIds.toSet(), shiftSelectionRange(orderedIds, "a", "e"))
    }

    @Test
    fun `missing anchor cannot extend a range`() {
        assertNull(shiftSelectionRange(orderedIds, null, "c"))
        assertNull(shiftSelectionRange(orderedIds, "hidden", "c"))
    }

    @Test
    fun `missing target cannot extend a range`() {
        assertNull(shiftSelectionRange(orderedIds, "b", "hidden"))
        assertNull(shiftSelectionRange(emptyList(), "b", "c"))
    }
}
