package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesInvalidationTest {
    private val vcsRanges = ChangesFilter.entries.filter { it.isVcs }.toSet()

    @Test
    fun `head and refs refresh every git range and the repository identity`() {
        for (path in listOf("/p/.git/HEAD", "/p/.git/refs/heads/main", "/p/.git/packed-refs")) {
            val invalidation = changesInvalidation(path)
            assertEquals(path, vcsRanges, invalidation?.filters)
            assertTrue(path, invalidation?.refreshVcsInfo == true)
        }
    }

    @Test
    fun `index refreshes uncommitted unstaged staged and branch`() {
        val invalidation = changesInvalidation("/p/.git/index")
        assertEquals(fileStatusFilters, invalidation?.filters)
        assertFalse(invalidation?.refreshVcsInfo == true)
    }

    @Test
    fun `worktree edits refresh uncommitted unstaged and branch`() {
        val invalidation = changesInvalidation("/p/src/main.kt")
        assertEquals(
            setOf(ChangesFilter.UNCOMMITTED, ChangesFilter.UNSTAGED, ChangesFilter.BRANCH),
            invalidation?.filters,
        )
        assertFalse(invalidation?.refreshVcsInfo == true)
    }

    @Test
    fun `object logs and hooks do not move any range`() {
        for (path in listOf("/p/.git/objects/ab/cdef", "/p/.git/logs/HEAD", "/p/.git/hooks/pre-commit")) {
            assertNull(path, changesInvalidation(path))
        }
    }

    @Test
    fun `change-list completion includes committed and branch ranges`() {
        assertEquals(
            setOf(
                ChangesFilter.UNCOMMITTED,
                ChangesFilter.UNSTAGED,
                ChangesFilter.STAGED,
                ChangesFilter.COMMITTED,
                ChangesFilter.BRANCH,
            ),
            changeListUpdateFilters,
        )
    }

    @Test
    fun `file status and live tool updates retain the selected range`() {
        assertEquals(
            fileStatusFilters + ChangesFilter.COMMITTED,
            withSelected(fileStatusFilters, ChangesFilter.COMMITTED),
        )
        assertEquals(
            toolWriteFilters + ChangesFilter.STAGED,
            withSelected(toolWriteFilters, ChangesFilter.STAGED),
        )
        assertEquals(changeListUpdateFilters, withSelected(changeListUpdateFilters, ChangesFilter.LAST_TURN))
    }
}
