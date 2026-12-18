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

        assertEquals("new.txt", cache.get(filter)?.files?.single()?.path)
    }

    @Test
    fun `queued refresh keeps force when requests coalesce`() {
        val pending = PendingChangesRefresh()

        pending.request(force = false)
        pending.request(force = true)
        pending.request(force = false)

        assertTrue(pending.isPending())
        assertEquals(true, pending.take())
        assertNull(pending.take())
    }

    @Test
    fun `branch summaries stay isolated by selected base`() {
        val cache = ChangesSummaryCache()
        val filter = ChangesFilter.BRANCH
        val epoch = cache.epoch(filter)

        cache.putIfCurrent(filter, epoch, summary("automatic.txt"))
        cache.putIfCurrent(filter, epoch, summary("release.txt"), "refs/heads/release")

        assertEquals("automatic.txt", cache.get(filter)?.files?.single()?.path)
        assertEquals("release.txt", cache.get(filter, "refs/heads/release")?.files?.single()?.path)
        assertNull(cache.get(filter, "refs/heads/other"))
    }
}
