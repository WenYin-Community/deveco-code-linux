package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesInvalidationTest {
    private val worktreeRanges = setOf(
        ChangesFilter.UNCOMMITTED,
        ChangesFilter.UNSTAGED,
        ChangesFilter.STAGED,
    )

    @Test
    fun `head and refs only move worktree ranges and ask for a re-probe`() {
        for (path in listOf("/p/.git/HEAD", "/p/.git/refs/heads/main", "/p/.git/packed-refs")) {
            val invalidation = changesInvalidation(path)
            assertEquals(path, worktreeRanges, invalidation?.filters)
            assertTrue(path, invalidation?.refreshVcsInfo == true)
            assertFalse(path, invalidation?.keepStale == true)
        }
    }

    @Test
    fun `index refreshes uncommitted unstaged and staged`() {
        val invalidation = changesInvalidation("/p/.git/index")
        assertEquals(fileStatusFilters, invalidation?.filters)
        assertFalse(invalidation?.refreshVcsInfo == true)
        assertTrue(invalidation?.keepStale == true)
    }

    @Test
    fun `worktree edits refresh uncommitted and unstaged`() {
        val invalidation = changesInvalidation("/p/src/main.kt")
        assertEquals(
            setOf(ChangesFilter.UNCOMMITTED, ChangesFilter.UNSTAGED),
            invalidation?.filters,
        )
        assertFalse(invalidation?.refreshVcsInfo == true)
        assertTrue(invalidation?.keepStale == true)
        assertTrue(filtersMayChangeArtifacts(invalidation!!.filters))
    }

    @Test
    fun `artifact refresh follows worktree writes but ignores index and ref changes`() {
        assertFalse(filtersMayChangeArtifacts(setOf(ChangesFilter.STAGED)))
        assertFalse(filtersMayChangeArtifacts(emptySet()))
        assertFalse(filtersMayChangeArtifacts(fileStatusFilters))
        assertFalse(filtersMayChangeArtifacts(worktreeChangeFilters))
        assertTrue(filtersMayChangeArtifacts(toolWriteFilters))
    }

    @Test
    fun `ordinary source paths under refs are worktree edits not git metadata`() {
        for (path in listOf("/p/src/refs/heads/main.kt", "/p/src/HEAD", "/p/src/packed-refs")) {
            val invalidation = changesInvalidation(path)
            assertEquals(path, toolWriteFilters, invalidation?.filters)
            assertFalse(path, invalidation?.refreshVcsInfo == true)
        }
    }

    @Test
    fun `nested worktree and module git dirs refresh like repository metadata`() {
        for (path in listOf("/p/.git/worktrees/wt/HEAD", "/p/.git/modules/sub/packed-refs")) {
            val invalidation = changesInvalidation(path)
            assertEquals(path, worktreeRanges, invalidation?.filters)
            assertTrue(path, invalidation?.refreshVcsInfo == true)
        }
        val index = changesInvalidation("/p/.git/modules/sub/index")
        assertEquals(fileStatusFilters, index?.filters)
        assertFalse(index?.refreshVcsInfo == true)
        assertNull(changesInvalidation("/p/.git/worktrees/wt/objects/ab/cdef"))
    }

    @Test
    fun `object logs and hooks do not move any range`() {
        for (path in listOf("/p/.git/objects/ab/cdef", "/p/.git/logs/HEAD", "/p/.git/hooks/pre-commit")) {
            assertNull(path, changesInvalidation(path))
        }
    }

    @Test
    fun `change-list bookkeeping never invalidates immutable commit or branch reads`() {
        assertEquals(worktreeRanges, changeListUpdateFilters)
    }

    @Test
    fun `deleted files still invalidate artifacts after leaving the project index`() {
        assertTrue(
            acceptsVfsInvalidation(
                path = "/p/added.txt",
                projectRoot = "/p",
                inContent = false,
                excluded = false,
                deleted = true,
            ),
        )
    }

    @Test
    fun `live files and git metadata retain content-root filtering`() {
        assertTrue(
            acceptsVfsInvalidation(
                path = "/p/src/Main.kt",
                projectRoot = "/p",
                inContent = true,
                excluded = false,
                deleted = false,
            ),
        )
        assertFalse(
            acceptsVfsInvalidation(
                path = "/p/build/out.txt",
                projectRoot = "/p",
                inContent = true,
                excluded = true,
                deleted = false,
            ),
        )
        assertFalse(
            acceptsVfsInvalidation(
                path = "/other/file.txt",
                projectRoot = "/p",
                inContent = true,
                excluded = false,
                deleted = true,
            ),
        )
        assertTrue(
            acceptsVfsInvalidation(
                path = "/p/.git/HEAD",
                projectRoot = "/p",
                inContent = false,
                excluded = false,
                deleted = false,
            ),
        )
    }
}
