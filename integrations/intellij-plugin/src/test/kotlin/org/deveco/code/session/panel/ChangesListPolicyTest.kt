package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangesListPolicyTest {
    private fun entry(path: String) = ChangeEntry(
        path = path,
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 0,
        beforeText = null,
        afterText = null,
    )

    @Test
    fun `defaultCollapsedDirectories keeps all directories open at or below threshold`() {
        val entries = (1..AUTO_COLLAPSE_DIR_THRESHOLD).map { entry("dir$it/a.kt") }
        val groups = groupChangesByDirectory(entries)
        assertTrue(defaultCollapsedDirectories(groups, selectedPath = "dir1/a.kt", filtering = false).isEmpty())
    }

    @Test
    fun `defaultCollapsedDirectories collapses non-selected directories above threshold`() {
        val entries = (1..(AUTO_COLLAPSE_DIR_THRESHOLD + 5)).map { entry("dir$it/a.kt") }
        val groups = groupChangesByDirectory(entries)
        val collapsed = defaultCollapsedDirectories(
            groups,
            selectedPath = "dir7/a.kt",
            filtering = false,
        )
        assertEquals(groups.size - 1, collapsed.size)
        assertTrue("dir7" !in collapsed)
        assertTrue("dir1" in collapsed)
    }

    @Test
    fun `defaultCollapsedDirectories expands all directories while filtering`() {
        val entries = (1..(AUTO_COLLAPSE_DIR_THRESHOLD + 5)).map { entry("dir$it/a.kt") }
        val groups = groupChangesByDirectory(entries)
        assertTrue(
            defaultCollapsedDirectories(groups, selectedPath = "dir7/a.kt", filtering = true).isEmpty(),
        )
    }
}
