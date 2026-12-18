package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesSummaryCacheTest {
    private fun summary(file: String) = DevEcoHttpApi.VcsDiffSummary(
        base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null),
        files = listOf(DevEcoHttpApi.FileEditDiff(file, 1, 0, null, null)),
    )

    @Test
    fun `response started before invalidation cannot repopulate the cache`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.UNCOMMITTED
        val epoch = cache.epoch(filter)

        cache.invalidate(filter)

        assertFalse(cache.putIfCurrent(filter, epoch, summary("old.txt")))
        assertNull(cache.get(filter))
        assertEquals(epoch + 1, cache.epoch(filter))
    }

    @Test
    fun `current response is published and used by the next cache hit`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.UNSTAGED
        val epoch = cache.epoch(filter)

        assertTrue(cache.putIfCurrent(filter, epoch, summary("new.txt")))

        assertEquals("new.txt", cache.get(filter)?.summary?.files?.single()?.path)
    }

    @Test
    fun `cache lookup returns the entry with its matching epoch`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.UNSTAGED
        val epoch = cache.epoch(filter)
        cache.putIfCurrent(filter, epoch, summary("new.txt"))

        val current = cache.getWithEpoch(filter)
        assertEquals("new.txt", current?.first?.summary?.files?.single()?.path)
        assertEquals(epoch, current?.second)

        cache.markStale(filter)
        val stale = cache.getWithEpoch(filter)
        assertTrue(stale?.first?.stale == true)
        assertEquals(epoch + 1, stale?.second)
    }

    @Test
    fun `branch summaries stay isolated by selected base`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.BRANCH
        val epoch = cache.epoch(filter)

        cache.putIfCurrent(filter, epoch, summary("automatic.txt"))
        cache.putIfCurrent(filter, epoch, summary("release.txt"), "refs/heads/release")

        assertEquals("automatic.txt", cache.get(filter)?.summary?.files?.single()?.path)
        assertEquals("release.txt", cache.get(filter, "refs/heads/release")?.summary?.files?.single()?.path)
        assertNull(cache.get(filter, "refs/heads/other"))
    }

    @Test
    fun `content invalidation retains a stale snapshot but rejects the old request`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.UNSTAGED
        val epoch = cache.epoch(filter)
        cache.putIfCurrent(filter, epoch, summary("old.txt"))

        cache.markStale(filter)

        assertTrue(cache.get(filter)?.stale == true)
        assertEquals("old.txt", cache.get(filter)?.summary?.files?.single()?.path)
        assertFalse(cache.putIfCurrent(filter, epoch, summary("late.txt")))
        assertEquals(epoch + 1, cache.epoch(filter))
    }

    @Test
    fun `late counts update the cached metadata without completing a stale entry`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.COMMITTED
        val epoch = cache.epoch(filter)
        cache.putIfCurrent(
            filter,
            epoch,
            summary("a.txt").copy(files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null))),
        )
        cache.markStale(filter)

        cache.applyCountsIfCurrent(
            filter,
            base = null,
            epoch = epoch + 1,
            counts = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 3, 1, null, null)),
        )

        assertEquals(3, cache.get(filter)?.summary?.files?.single()?.additions)
        assertTrue(cache.get(filter)?.stale == true)
    }

    @Test
    fun `deferred counts stay pending until a current counts read settles`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.UNSTAGED
        val epoch = cache.epoch(filter)
        val deferred =
            summary("a.txt").copy(
                counts = "deferred",
                files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null)),
            )
        cache.putIfCurrent(filter, epoch, deferred)

        assertTrue(cache.get(filter)?.countsPending == true)
        assertTrue(
            cache.applyCountsIfCurrent(
                filter,
                base = null,
                epoch = epoch,
                counts = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 2, 1, null, null)),
            ),
        )
        assertTrue(cache.settleCountsIfCurrent(filter, base = null, epoch = epoch))
        assertTrue(cache.get(filter)?.countsPending == false)
        assertEquals(2, cache.get(filter)?.summary?.files?.single()?.additions)

        cache.markStale(filter)
        assertFalse(cache.settleCountsIfCurrent(filter, base = null, epoch = epoch))
    }
}
