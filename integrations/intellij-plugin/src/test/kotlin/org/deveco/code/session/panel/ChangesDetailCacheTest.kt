package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesDetailCacheTest {
    private val worktree = ChangesReadKey(ChangesFilter.UNSTAGED)
    private val commitA = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = "a".repeat(40))
    private val commitB = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = "b".repeat(40))
    private val branch = ChangesReadKey(
        ChangesFilter.BRANCH,
        sourceOid = "s".repeat(40),
        targetOid = "t".repeat(40),
    )

    @Test
    fun `detail reuse is isolated by immutable read key path and data version`() {
        val cache = ChangesDetailCache()
        cache.put(commitA, "file.txt", 3, DevEcoHttpApi.FileEditDiff("file.txt", 1, 0, "old", "new"))

        assertEquals("new", cache.get(commitA, "file.txt", 3)?.afterText)
        assertNull(cache.get(commitB, "file.txt", 3))
        cache.put(commitB, "file.txt", 0, DevEcoHttpApi.FileEditDiff("file.txt", 1, 1, "other-old", "other-new"))

        assertEquals("new", cache.get(commitA, "file.txt", 3)?.afterText)
        assertEquals("other-new", cache.get(commitB, "file.txt", 0)?.afterText)
        assertNull(cache.get(commitA, "other.txt", 3))
        assertNull(cache.get(commitA, "file.txt", 4))
    }

    @Test
    fun `snapshot restores only details from the selected read and version`() {
        val cache = ChangesDetailCache()
        cache.put(worktree, "a.txt", 2, DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, "old", "new"))
        cache.put(worktree, "b.txt", 2, DevEcoHttpApi.FileEditDiff("b.txt", 1, 0, "old", "new"))
        cache.put(branch, "c.txt", 2, DevEcoHttpApi.FileEditDiff("c.txt", 1, 0, "old", "new"))

        val restored = cache.snapshot(worktree, 2)

        assertEquals(setOf("a.txt", "b.txt"), restored.keys)
        assertEquals("new", restored["a.txt"]?.afterText)
        assertTrue(cache.snapshot(worktree, 3).isEmpty())
    }

    @Test
    fun `truncated and binary details do not occupy the cache`() {
        val cache = ChangesDetailCache()
        cache.put(
            worktree,
            "a.bin",
            0,
            DevEcoHttpApi.FileEditDiff("a.bin", 0, 0, null, null, binary = true),
        )
        cache.put(
            worktree,
            "big.txt",
            0,
            DevEcoHttpApi.FileEditDiff("big.txt", 1, 0, "old", null, truncated = true),
        )

        assertNull(cache.get(worktree, "a.bin", 0))
        assertNull(cache.get(worktree, "big.txt", 0))
    }
}
