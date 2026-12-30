package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ProjectVcsStoreConcurrencyTest {
    @Test
    fun `stale success and failure responses are discarded before EDT delivery`() {
        val feature = vcsInfo("feature")
        for (stale in listOf(vcsInfo("main"), null)) {
            val probe = ProbeHarness(listOf(stale, feature))

            probe.request()
            probe.runAsyncNext()
            assertEquals(1, probe.loadCalls)

            probe.request()
            assertEquals(0, probe.asyncCount)

            probe.runEdtNext()
            assertTrue(probe.delivered.isEmpty())
            assertEquals(1, probe.asyncCount)

            probe.runAsyncNext()
            probe.runEdtNext()
            assertEquals(listOf(feature to false), probe.delivered)
            assertEquals(2, probe.loadCalls)
        }
    }

    @Test
    fun `concurrent requests coalesce into one follow-up probe`() {
        val main = vcsInfo("main")
        val develop = vcsInfo("develop")
        val feature = vcsInfo("feature")
        val probe = ProbeHarness(listOf(main, develop, feature))

        probe.request()
        probe.runAsyncNext()
        probe.request()
        probe.request()

        assertEquals(1, probe.loadCalls)
        assertEquals(0, probe.asyncCount)

        probe.runEdtNext()
        assertEquals(1, probe.asyncCount)
        probe.runAsyncNext()
        probe.runEdtNext()

        assertEquals(listOf(develop to false), probe.delivered)
        assertEquals(2, probe.loadCalls)
        assertEquals(1, probe.remainingResponses)
        assertEquals(0, probe.asyncCount)
        assertEquals(0, probe.edtCount)
    }

    @Test
    fun `request from delivery callback queues at most one follow-up probe`() {
        val main = vcsInfo("main")
        val feature = vcsInfo("feature")
        val develop = vcsInfo("develop")
        val probe = ProbeHarness(listOf(main, feature, develop))
        probe.afterDeliver = {
            if (probe.delivered.size == 1) {
                probe.request()
                probe.request()
            }
        }

        probe.request()
        probe.runAsyncNext()
        probe.runEdtNext()

        assertEquals(listOf(main to false), probe.delivered)
        assertEquals(1, probe.asyncCount)

        probe.runAsyncNext()
        probe.runEdtNext()
        assertEquals(listOf(main to false, feature to false), probe.delivered)
        assertEquals(2, probe.loadCalls)
        assertEquals(1, probe.remainingResponses)
        assertEquals(0, probe.asyncCount)
        assertEquals(0, probe.edtCount)
    }

    private fun vcsInfo(branch: String): DevEcoHttpApi.VcsInfo = DevEcoHttpApi.VcsInfo(
        isGit = true,
        branch = branch,
        defaultBranch = "main",
        detached = false,
        headOid = "$branch-oid",
    )

    private class ProbeHarness(responses: List<DevEcoHttpApi.VcsInfo?>) {
        private val pendingResponses = responses.toMutableList()
        private val asyncTasks = mutableListOf<() -> Unit>()
        private val edtTasks = mutableListOf<() -> Unit>()

        var loadCalls = 0
            private set
        val delivered = mutableListOf<Pair<DevEcoHttpApi.VcsInfo?, Boolean>>()
        var afterDeliver: (() -> Unit)? = null

        val asyncCount: Int get() = asyncTasks.size
        val edtCount: Int get() = edtTasks.size
        val remainingResponses: Int get() = pendingResponses.size

        private val coordinator = VcsProbeCoordinator(
            load = {
                loadCalls++
                pendingResponses.removeAt(0)
            },
            execute = { task -> asyncTasks += task },
            schedule = { action -> edtTasks += action },
            deliver = { info, retryQueued ->
                delivered += info to retryQueued
                afterDeliver?.invoke()
            },
        )

        fun request() {
            coordinator.request()
        }

        fun runAsyncNext() {
            assertTrue("expected queued async probe", asyncTasks.isNotEmpty())
            asyncTasks.removeAt(0).invoke()
        }

        fun runEdtNext() {
            assertTrue("expected queued EDT delivery", edtTasks.isNotEmpty())
            edtTasks.removeAt(0).invoke()
        }
    }
}
