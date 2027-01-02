package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SessionArtifactsStateTest {
    @Test
    fun `history loading defers projection until the session is ready`() {
        val harness = Harness().apply { historyLoading = true }

        harness.state.setVisible(true)

        assertTrue(harness.state.loading)
        assertFalse(harness.state.loaded)
        assertEquals(0, harness.async.size)

        harness.historyLoading = false
        harness.load = { listOf(entry("ready.txt")) }
        harness.state.refreshIfActive()
        harness.runAsync()
        harness.runEdt()

        assertEquals(listOf("ready.txt"), harness.state.entries.map { it.path })
        assertTrue(harness.state.loaded)
        assertFalse(harness.state.loading)
        assertFalse(harness.state.failed)
    }

    @Test
    fun `hiding during a read discards the old result and runs one follow-up`() {
        val harness = Harness()
        harness.load = { listOf(entry("old.txt")) }
        harness.state.setVisible(true)
        harness.runAsync()

        harness.state.setVisible(false)
        harness.state.setVisible(true)
        harness.state.refreshIfActive()
        harness.load = { listOf(entry("new.txt")) }
        harness.runEdt()

        assertTrue(harness.state.entries.isEmpty())
        assertEquals(1, harness.async.size)
        harness.runAsync()
        harness.runEdt()

        assertEquals(listOf("new.txt"), harness.state.entries.map { it.path })
        assertTrue(harness.state.loaded)
        assertFalse(harness.state.failed)
        assertEquals(0, harness.async.size)
    }

    @Test
    fun `failure preserves previous entries and retry clears the failed state`() {
        val harness = Harness()
        harness.load = { listOf(entry("keep.txt")) }
        harness.state.setVisible(true)
        harness.runAsync()
        harness.runEdt()

        harness.load = { error("projection failed") }
        harness.state.refreshIfActive()
        harness.runAsync()
        harness.runEdt()

        assertEquals(listOf("keep.txt"), harness.state.entries.map { it.path })
        assertTrue(harness.state.failed)
        assertEquals(1, harness.failures.size)

        harness.load = { listOf(entry("recovered.txt")) }
        harness.state.refreshIfActive()
        harness.runAsync()
        harness.runEdt()

        assertEquals(listOf("recovered.txt"), harness.state.entries.map { it.path })
        assertFalse(harness.state.failed)
        assertTrue(harness.state.loaded)
    }

    @Test
    fun `dispose discards an in-flight result without scheduling more work`() {
        val harness = Harness()
        harness.load = { listOf(entry("late.txt")) }
        harness.state.setVisible(true)
        harness.runAsync()

        harness.state.dispose()
        harness.runEdt()

        assertTrue(harness.state.entries.isEmpty())
        assertFalse(harness.state.loaded)
        assertEquals(0, harness.async.size)
        assertEquals(0, harness.edt.size)
    }

    @Test
    fun `active polling refreshes external deletes and stops while hidden`() {
        val harness = Harness()
        harness.load = { listOf(entry("deleted.txt")) }
        harness.state.setVisible(true)
        harness.runAsync()
        harness.runEdt()

        harness.load = { emptyList() }
        harness.pollTask?.invoke()
        harness.runAsync()
        harness.runEdt()

        assertTrue(harness.state.entries.isEmpty())
        harness.state.setVisible(false)
        assertEquals(1, harness.pollStops)

        harness.state.setVisible(true)
        harness.runAsync()
        harness.runEdt()
        assertEquals(2, harness.pollStarts)
        harness.state.dispose()
        assertEquals(2, harness.pollStops)
    }

    private fun entry(path: String): ChangeEntry = ChangeEntry(
        path = path,
        status = ChangeStatus.ADDED,
        additions = 1,
        deletions = 0,
        beforeText = null,
        afterText = "content\n",
    )

    private class Harness {
        var historyLoading = false
        var projectDisposed = false
        var load: () -> List<ChangeEntry> = { emptyList() }
        val failures = mutableListOf<Throwable>()
        val async = ArrayDeque<() -> Unit>()
        val edt = ArrayDeque<() -> Unit>()
        var pollTask: (() -> Unit)? = null
        var pollStarts = 0
        var pollStops = 0

        val state = SessionArtifactsState(
            isProjectDisposed = { projectDisposed },
            loadArtifacts = { load() },
            historyLoading = { historyLoading },
            onFailure = { failures += it },
            executeOnPooledThread = { task -> async.addLast(task) },
            scheduleEdt = { action -> edt.addLast(action) },
            startPolling = { task ->
                pollTask = task
                pollStarts++
                AutoCloseable { pollStops++ }
            },
        )

        fun runAsync() {
            assertTrue("expected queued background task", async.isNotEmpty())
            async.removeFirst().invoke()
        }

        fun runEdt() {
            assertTrue("expected queued EDT task", edt.isNotEmpty())
            edt.removeFirst().invoke()
        }
    }
}
