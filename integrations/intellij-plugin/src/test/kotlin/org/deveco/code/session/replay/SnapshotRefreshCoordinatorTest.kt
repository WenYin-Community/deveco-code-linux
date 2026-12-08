package org.deveco.code.session.replay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SnapshotRefreshCoordinatorTest {

    @Test
    fun `a second refresh coalesces instead of running a parallel pipeline`() {
        val coordinator = SnapshotRefreshCoordinator()
        val first = coordinator.begin("s1")
        assertNotNull(first)

        assertNull(coordinator.begin("s1"))
        assertTrue(coordinator.finish(first!!))

        val next = coordinator.begin("s1")
        assertNotNull(next)
        assertFalse(coordinator.finish(next!!))
    }

    @Test
    fun `a double finish of the same request is ignored`() {
        val coordinator = SnapshotRefreshCoordinator()
        val request = coordinator.begin("s1")!!

        assertFalse(coordinator.finish(request))
        assertTrue(coordinator.begin("s1") != null)
    }

    @Test
    fun `a prompt epoch invalidates a snapshot fetched before it`() {
        val coordinator = SnapshotRefreshCoordinator()
        val request = coordinator.begin("s1")!!
        assertFalse(coordinator.isStale(request, "s1", disposed = false))

        coordinator.advanceEpoch()

        assertTrue(coordinator.isStale(request, "s1", disposed = false))
    }

    @Test
    fun `a session switch invalidates the request`() {
        val coordinator = SnapshotRefreshCoordinator()
        val request = coordinator.begin("s1")!!

        assertTrue(coordinator.isStale(request, "s2", disposed = false))
        assertTrue(coordinator.isStale(request, "s1", disposed = true))
    }

    @Test
    fun `applied signatures are deduplicated until the transcript is rebuilt`() {
        val coordinator = SnapshotRefreshCoordinator()
        val signature = SnapshotRefreshCoordinator.Signature("s1", 3, 42)

        assertFalse(coordinator.isApplied(signature))
        coordinator.markApplied(signature)
        assertTrue(coordinator.isApplied(signature))
        assertFalse(coordinator.isApplied(signature.copy(hash = 43)))

        coordinator.forgetApplied()
        assertFalse(coordinator.isApplied(signature))
    }

    @Test
    fun `a stale request still releases the pipeline so the follow-up can run`() {
        val coordinator = SnapshotRefreshCoordinator()
        val request = coordinator.begin("s1")!!
        coordinator.advanceEpoch()
        assertNull(coordinator.begin("s1"))

        // The stale request owns the pipeline until it exits; the ask queued behind
        // it survives so the follow-up still runs with the new epoch.
        assertTrue(coordinator.finish(request))
        val followUp = coordinator.begin("s1")!!
        assertFalse(coordinator.isStale(followUp, "s1", disposed = false))
    }
}
