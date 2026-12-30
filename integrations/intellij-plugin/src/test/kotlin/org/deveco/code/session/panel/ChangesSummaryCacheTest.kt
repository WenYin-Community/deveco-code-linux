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

    private fun summary(prefix: String, count: Int) = DevEcoHttpApi.VcsDiffSummary(
        base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null),
        files = (0 until count).map { DevEcoHttpApi.FileEditDiff("$prefix-$it.txt", 1, 0, null, null) },
    )

    private fun key(filter: ChangesFilter) = ChangesReadKey(filter)

    private fun branchKey(source: String, target: String) = ChangesReadKey(
        ChangesFilter.BRANCH,
        sourceOid = source.repeat(40),
        targetOid = target.repeat(40),
    )

    @Test
    fun `response started before invalidation cannot repopulate the cache`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.UNCOMMITTED)
        val epoch = cache.epoch(range.filter)

        cache.invalidate(range.filter)

        assertFalse(cache.putIfCurrent(range, epoch, summary("old.txt")))
        assertNull(cache.get(range))
        assertEquals(epoch + 1, cache.epoch(range.filter))
    }

    @Test
    fun `cache lookup returns the entry with its matching epoch`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.UNSTAGED)
        val epoch = cache.epoch(range.filter)
        assertTrue(cache.putIfCurrent(range, epoch, summary("new.txt")))
        assertEquals("new.txt", cache.get(range)?.summary?.files?.single()?.path)

        val current = cache.getWithEpoch(range)
        assertEquals("new.txt", current?.first?.summary?.files?.single()?.path)
        assertEquals(epoch, current?.second)

        cache.markStale(range.filter)
        val stale = cache.getWithEpoch(range)
        assertTrue(stale?.first?.stale == true)
        assertEquals(epoch + 1, stale?.second)
    }

    @Test
    fun `branch summaries stay isolated by immutable endpoint OIDs`() {
        val cache = ChangesSummaryCache()
        val epoch = cache.epoch(ChangesFilter.BRANCH)
        val first = branchKey("a", "b")
        val second = branchKey("c", "b")

        cache.putIfCurrent(first, epoch, summary("first.txt"))
        cache.putIfCurrent(second, epoch, summary("second.txt"))

        assertEquals("first.txt", cache.get(first)?.summary?.files?.single()?.path)
        assertEquals("second.txt", cache.get(second)?.summary?.files?.single()?.path)
        assertNull(cache.get(branchKey("d", "b")))
    }

    @Test
    fun `pinned commits keep separate cache entries and only one can be marked stale`() {
        val cache = ChangesSummaryCache()
        val epoch = cache.epoch(ChangesFilter.COMMITTED)
        val first = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = "1".repeat(40))
        val second = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = "2".repeat(40))
        cache.putIfCurrent(first, epoch, summary("first.txt"))
        cache.putIfCurrent(second, epoch, summary("second.txt"))

        cache.markKeyStale(first)

        assertTrue(cache.get(first)?.stale == true)
        assertFalse(cache.get(second)?.stale == true)
    }

    @Test
    fun `content invalidation retains a stale snapshot but rejects the old request`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.UNSTAGED)
        val epoch = cache.epoch(range.filter)
        cache.putIfCurrent(range, epoch, summary("old.txt"))

        cache.markStale(range.filter)

        assertTrue(cache.get(range)?.stale == true)
        assertEquals("old.txt", cache.get(range)?.summary?.files?.single()?.path)
        assertFalse(cache.putIfCurrent(range, epoch, summary("late.txt")))
        assertEquals(epoch + 1, cache.epoch(range.filter))
    }

    @Test
    fun `late counts update the cached metadata without completing a stale entry`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.COMMITTED)
        val epoch = cache.epoch(range.filter)
        cache.putIfCurrent(
            range,
            epoch,
            summary("a.txt").copy(files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null))),
        )
        cache.markStale(range.filter)

        cache.applyCountsIfCurrent(
            range,
            epoch = epoch + 1,
            counts = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 3, 1, null, null)),
        )

        assertEquals(3, cache.get(range)?.summary?.files?.single()?.additions)
        assertTrue(cache.get(range)?.stale == true)
    }

    @Test
    fun `cache evicts oldest non-current ranges when total file entries exceed the soft cap`() {
        val cache = ChangesSummaryCache()
        val epoch = cache.epoch(ChangesFilter.BRANCH)
        val first = branchKey("a", "d")
        val second = branchKey("b", "d")
        val current = branchKey("c", "d")

        cache.putIfCurrent(first, epoch, summary("first", 4_000))
        cache.putIfCurrent(second, epoch, summary("second", 4_000))
        cache.putIfCurrent(current, epoch, summary("current", 3_000))

        assertNull(cache.get(first))
        assertTrue(cache.get(second) != null)
        assertEquals(3_000, cache.get(current)?.summary?.files?.size)
    }

    @Test
    fun `cache keeps the current range even when it alone exceeds the soft cap`() {
        val cache = ChangesSummaryCache()
        val epoch = cache.epoch(ChangesFilter.BRANCH)
        val previous = branchKey("a", "d")
        val current = branchKey("c", "d")

        cache.putIfCurrent(previous, epoch, summary("previous", 4_000))
        cache.putIfCurrent(current, epoch, summary("current", 10_001))

        assertNull(cache.get(previous))
        assertEquals(10_001, cache.get(current)?.summary?.files?.size)
    }

    @Test
    fun `sorted cache entries retain their order when counts arrive`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.BRANCH)
        val epoch = cache.epoch(range.filter)
        val unsorted =
            summary("range", 0).copy(
                files = listOf(
                    DevEcoHttpApi.FileEditDiff("b.txt", -1, -1, null, null),
                    DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null),
                ),
            )

        cache.putIfCurrent(range, epoch, unsorted, filesSorted = true)
        assertTrue(cache.get(range)?.filesSorted == true)
        assertTrue(
            cache.applyCountsIfCurrent(
                range,
                epoch = epoch,
                counts = listOf(
                    DevEcoHttpApi.FileEditDiff("a.txt", 2, 1, null, null),
                    DevEcoHttpApi.FileEditDiff("b.txt", 4, 3, null, null),
                ),
            ),
        )

        val files = cache.get(range)?.summary?.files.orEmpty()
        assertEquals(listOf("b.txt", "a.txt"), files.map { it.path })
        assertEquals(listOf(4, 2), files.map { it.additions })
        assertTrue(cache.get(range)?.filesSorted == true)
    }

    @Test
    fun `deferred counts stay pending until a current counts read settles`() {
        val cache = ChangesSummaryCache()
        val range = key(ChangesFilter.UNSTAGED)
        val epoch = cache.epoch(range.filter)
        val deferred =
            summary("a.txt").copy(
                counts = "deferred",
                files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null)),
            )
        cache.putIfCurrent(range, epoch, deferred)

        assertTrue(cache.get(range)?.countsPending == true)
        assertTrue(
            cache.applyCountsIfCurrent(
                range,
                epoch = epoch,
                counts = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 2, 1, null, null)),
            ),
        )
        assertTrue(cache.settleCountsIfCurrent(range, epoch))
        assertTrue(cache.get(range)?.countsPending == false)
        assertEquals(2, cache.get(range)?.summary?.files?.single()?.additions)

        cache.markStale(range.filter)
        assertFalse(cache.settleCountsIfCurrent(range, epoch))
    }
}
