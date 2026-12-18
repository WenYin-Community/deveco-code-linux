package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
