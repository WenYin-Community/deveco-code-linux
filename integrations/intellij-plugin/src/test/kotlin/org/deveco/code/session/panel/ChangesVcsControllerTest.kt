package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesVcsControllerTest {
    /** Runs posted work later, so completions can be interleaved deliberately. */
    private class ManualExecution {
        private val tasks = ArrayDeque<() -> Unit>()

        fun background(block: () -> Unit) {
            tasks.addLast(block)
        }

        fun main(block: () -> Unit) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().invoke()
        }
    }

    private fun oid(value: Int): String = value.toString(16).padStart(40, '0')

    private fun branchList(head: String) = DevEcoHttpApi.VcsBranchList(
        currentRef = "refs/heads/feature",
        headOid = head,
        branches = listOf(
            DevEcoHttpApi.VcsBranchInfo("feature", "refs/heads/feature", head, "local", isCurrent = true),
            DevEcoHttpApi.VcsBranchInfo("develop", "refs/heads/develop", oid(0xde), "local", isCurrent = false),
        ),
        truncated = false,
    )

    private fun commit(value: Int) = DevEcoHttpApi.VcsCommitSummary(
        oid = oid(value),
        shortOid = oid(value).take(7),
        subject = "commit-$value",
        author = "dev",
        authoredAt = value.toLong(),
        parentCount = 1,
        isHead = value == 1,
    )

    private fun page(head: String, vararg values: Int, next: String? = null) =
        DevEcoHttpApi.VcsCommitPage(headOid = head, commits = values.map { commit(it) }, nextCursor = next)

    private fun controller(
        exec: ManualExecution,
        fetchBranches: () -> DevEcoHttpApi.VcsBranchList? = { null },
        fetchCommits: (Int, String?) -> DevEcoHttpApi.VcsCommitPage? = { _, _ -> null },
        onChanged: () -> Unit = {},
    ) = ChangesVcsController(
        fetchBranches = fetchBranches,
        fetchCommits = fetchCommits,
        background = exec::background,
        main = exec::main,
        onChanged = onChanged,
    )

    @Test
    fun `runtime selection is kept per tab and survives switching tabs`() {
        val controller = controller(ManualExecution())
        val chosen =
            ChangesSelection(
                commit = CommitChoice.Pinned(oid(3), "0000003", "third"),
                branchSource = BranchEndpoint.Fixed("refs/heads/release"),
                branchTargetRef = "refs/heads/develop",
            )
        controller.activate("tab-1", null)
        controller.setSelection("tab-1", chosen)

        controller.activate("tab-2", null)

        assertEquals(chosen, controller.selection("tab-1"))
        assertEquals(ChangesSelection(), controller.selection("tab-2"))
        controller.activate("tab-1", chosen.branchTargetRef)
        assertEquals(chosen, controller.selection("tab-1"))
    }

    @Test
    fun `persisted null target is unselected while a new picker selection writes the full ref`() {
        val controller = controller(ManualExecution())

        val seeded = controller.activate("tab", null)
        assertNull(seeded.branchTargetRef)

        controller.activate("tab", "refs/remotes/origin/develop")
        assertEquals("refs/remotes/origin/develop", controller.selection("tab").branchTargetRef)
    }

    @Test
    fun `branches response that lands after a newer request is discarded`() {
        val exec = ManualExecution()
        var calls = 0
        val first = branchList(oid(1))
        val second = branchList(oid(2))
        var changed = 0
        val controller =
            controller(
                exec = exec,
                fetchBranches = {
                    calls += 1
                    if (calls == 1) first else second
                },
                onChanged = { changed += 1 },
            )

        controller.loadBranches()
        controller.loadBranches(force = true)
        exec.runAll()

        assertEquals(second, controller.branches)
        assertFalse(controller.branchesFailed)
        assertEquals(1, changed)
    }

    @Test
    fun `failed branch refresh keeps the last good list and can be retried`() {
        val exec = ManualExecution()
        var fail = false
        val good = branchList(oid(1))
        val controller = controller(exec, fetchBranches = { if (fail) null else good })

        controller.loadBranches()
        exec.runAll()
        assertEquals(good, controller.branches)

        fail = true
        controller.loadBranches(force = true)
        exec.runAll()
        assertTrue(controller.branchesFailed)
        assertEquals(good, controller.branches)
        assertFalse(controller.branchesLoading)

        fail = false
        controller.loadBranches(force = true)
        exec.runAll()
        assertFalse(controller.branchesFailed)
        assertEquals(good, controller.branches)
    }

    @Test
    fun `paging appends the next page while the head is unchanged`() {
        val exec = ManualExecution()
        val head = oid(1)
        val cursors = mutableListOf<String?>()
        val controller =
            controller(
                exec = exec,
                fetchCommits = { _, cursor ->
                    cursors += cursor
                    if (cursor == null) {
                        page(head, 1, 2, next = "$head:2")
                    } else {
                        page(head, 3)
                    }
                },
            )

        controller.loadCommits(reset = true)
        exec.runAll()
        assertEquals(listOf(1, 2), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
        assertEquals("$head:2", controller.commitsNextCursor)

        controller.loadCommits(reset = false)
        exec.runAll()

        assertEquals(listOf(1, 2, 3), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
        assertEquals(listOf(null, "$head:2"), cursors)
        assertNull(controller.commitsNextCursor)
        assertFalse(controller.commitsLoading)
    }

    @Test
    fun `successful paging retry clears the previous failure marker`() {
        val exec = ManualExecution()
        val head = oid(1)
        var failPage = false
        val controller =
            controller(
                exec = exec,
                fetchCommits = { _, cursor ->
                    if (cursor == null) {
                        page(head, 1, next = "$head:1")
                    } else if (failPage) {
                        null
                    } else {
                        page(head, 2)
                    }
                },
            )

        controller.loadCommits(reset = true)
        exec.runAll()
        failPage = true
        controller.loadCommits(reset = false)
        exec.runAll()
        assertTrue(controller.commitsFailed)

        failPage = false
        controller.loadCommits(reset = false)
        exec.runAll()
        assertFalse(controller.commitsFailed)
        assertEquals(listOf(1, 2), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
    }

    @Test
    fun `head drift during paging restarts from the new head and drops the old page`() {
        val exec = ManualExecution()
        val oldHead = oid(1)
        val newHead = oid(9)
        val cursors = mutableListOf<String?>()
        val controller =
            controller(
                exec = exec,
                fetchCommits = { _, cursor ->
                    cursors += cursor
                    when {
                        cursor == null && cursors.size == 1 -> page(oldHead, 1, 2, next = "$oldHead:2")
                        cursor == null -> page(newHead, 9, 8, next = "$newHead:2")
                        else -> page(newHead, 8)
                    }
                },
            )

        controller.loadCommits(reset = true)
        exec.runAll()
        assertEquals(2, controller.commits.size)

        controller.loadCommits(reset = false)
        exec.runAll()

        assertEquals(listOf(9, 8), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
        assertEquals(newHead, controller.commitsHeadOid)
        assertEquals(listOf(null, "$oldHead:2", null), cursors)
        assertEquals("$newHead:2", controller.commitsNextCursor)
        assertFalse(controller.commitsFailed)
    }

    @Test
    fun `stale paging response is ignored after a reset`() {
        val exec = ManualExecution()
        val head = oid(1)
        var calls = 0
        val controller =
            controller(
                exec = exec,
                fetchCommits = { _, cursor ->
                    if (cursor == null) {
                        calls += 1
                        if (calls == 1) page(head, 1, 2, next = "$head:2") else page(head, 7, next = "$head:1")
                    } else {
                        page(head, 3)
                    }
                },
            )

        controller.loadCommits(reset = true)
        exec.runAll()
        // Paging is queued, then the user reopens the list (reset) before it lands.
        controller.loadCommits(reset = false)
        controller.loadCommits(reset = true)
        exec.runAll()

        assertEquals(listOf(7), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
        assertEquals("$head:1", controller.commitsNextCursor)
    }

    @Test
    fun `failed refresh drops the previous page so retry cannot continue its stale cursor`() {
        val exec = ManualExecution()
        val head = oid(1)
        var fail = false
        val cursors = mutableListOf<String?>()
        val controller =
            controller(
                exec = exec,
                fetchCommits = { _, cursor ->
                    cursors += cursor
                    if (fail) {
                        null
                    } else if (cursor == null) {
                        page(head, 2, next = "$head:2")
                    } else {
                        page(head, 3)
                    }
                },
            )

        controller.loadCommits(reset = true)
        exec.runAll()
        assertEquals("$head:2", controller.commitsNextCursor)

        fail = true
        controller.loadCommits(reset = true)
        exec.runAll()
        assertTrue(controller.commitsFailed)
        assertTrue(controller.commits.isEmpty())
        assertNull(controller.commitsHeadOid)
        assertNull(controller.commitsNextCursor)
        assertFalse(controller.commitsLoaded)
        assertFalse(controller.commitsLoading)

        fail = false
        controller.loadCommits(reset = true)
        exec.runAll()
        assertEquals(listOf(2), controller.commits.map { it.subject.removePrefix("commit-").toInt() })
        assertEquals(listOf(null, null, null), cursors)
        assertFalse(controller.commitsFailed)
    }
}
