package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesDetailCacheTest {
    private fun diff(path: String) = DevEcoHttpApi.FileEditDiff(path, 1, 0, "old", "new")

    @Test
    fun `detail reuse is isolated by path base and data version`() {
        val cache = ChangesDetailCache()
        cache.put(ChangesFilter.BRANCH, "a", "file.txt", 3, diff("file.txt"))

        assertEquals("new", cache.get(ChangesFilter.BRANCH, "a", "file.txt", 3)?.afterText)
        assertNull(cache.get(ChangesFilter.BRANCH, "b", "file.txt", 3))
        assertNull(cache.get(ChangesFilter.BRANCH, "a", "other.txt", 3))
        assertNull(cache.get(ChangesFilter.BRANCH, "a", "file.txt", 4))
    }

    @Test
    fun `snapshot restores only details from the selected range and version`() {
        val cache = ChangesDetailCache()
        cache.put(ChangesFilter.UNSTAGED, null, "a.txt", 2, diff("a.txt"))
        cache.put(ChangesFilter.UNSTAGED, null, "b.txt", 2, diff("b.txt"))
        cache.put(ChangesFilter.STAGED, null, "c.txt", 2, diff("c.txt"))

        val restored = cache.snapshot(ChangesFilter.UNSTAGED, null, 2)

        assertEquals(setOf("a.txt", "b.txt"), restored.keys)
        assertEquals("new", restored["a.txt"]?.afterText)
        assertTrue(cache.snapshot(ChangesFilter.UNSTAGED, null, 3).isEmpty())
    }

    @Test
    fun `truncated and binary details do not occupy the cache`() {
        val cache = ChangesDetailCache()
        cache.put(
            ChangesFilter.UNSTAGED,
            null,
            "a.bin",
            0,
            DevEcoHttpApi.FileEditDiff("a.bin", 0, 0, null, null, binary = true),
        )
        cache.put(
            ChangesFilter.UNSTAGED,
            null,
            "big.txt",
            0,
            DevEcoHttpApi.FileEditDiff("big.txt", 1, 0, "old", null, truncated = true),
        )

        assertNull(cache.get(ChangesFilter.UNSTAGED, null, "a.bin", 0))
        assertNull(cache.get(ChangesFilter.UNSTAGED, null, "big.txt", 0))
    }
}
