package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/** Shell/external worktree writes folded into the turn change card. */
internal class TurnWorkspaceChangesTest {
    private val workspace: String =
        Path.of("").toAbsolutePath().normalize().resolve("build").resolve("turn-workspace-test").toString()

    private fun path(vararg parts: String): String = Path.of(workspace, *parts).toString()

    private fun observed(status: ChangeStatus, before: ChangeFileSide? = null) = ObservedWorkspaceChange(status, before)

    @Test
    fun `repeated observations keep the net effect on one path`() {
        assertEquals(ChangeStatus.ADDED, nextObservedStatus(null, ChangeStatus.ADDED))
        assertEquals(ChangeStatus.ADDED, nextObservedStatus(ChangeStatus.ADDED, ChangeStatus.MODIFIED))
        assertNull(nextObservedStatus(ChangeStatus.ADDED, ChangeStatus.DELETED))
        assertEquals(ChangeStatus.DELETED, nextObservedStatus(ChangeStatus.MODIFIED, ChangeStatus.DELETED))
        assertEquals(ChangeStatus.MODIFIED, nextObservedStatus(ChangeStatus.DELETED, ChangeStatus.ADDED))
        assertEquals(ChangeStatus.MODIFIED, nextObservedStatus(ChangeStatus.MODIFIED, ChangeStatus.MODIFIED))
    }

    @Test
    fun `shell writes become cards only when their sides are reversible`() {
        val created = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(path("added.txt") to observed(ChangeStatus.ADDED)),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "one\ntwo\n") },
        ).single()
        assertEquals("added.txt", created.path)
        assertEquals(ChangeStatus.ADDED, created.status)
        assertEquals("one\ntwo\n", created.afterText)
        assertEquals(2, created.additions)
        assertEquals(0, created.deletions)
        assertTrue(created.hasFullSnapshot)
        assertTrue(created.hasReversibleSides())

        val modified = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(path("modified.txt") to observed(ChangeStatus.MODIFIED)),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "new\n") },
        ).single()
        assertNull(modified.beforeText)
        assertEquals("new\n", modified.afterText)
        assertFalse(modified.hasFullSnapshot)
        assertFalse(modified.hasReversibleSides())

        val deleted = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(
                path("deleted.txt") to observed(ChangeStatus.DELETED, ChangeFileSide(true, "old\n")),
            ),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(false, null) },
        ).single()
        assertEquals("old\n", deleted.beforeText)
        assertNull(deleted.afterText)
        assertEquals(0, deleted.additions)
        assertEquals(1, deleted.deletions)
        assertTrue(deleted.hasFullSnapshot)
        assertTrue(deleted.hasReversibleSides())
    }

    @Test
    fun `identical sides and IDE metadata never become turn changes`() {
        val identical = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(
                path(".cache", ".tsbuildinfo") to
                    observed(ChangeStatus.MODIFIED, ChangeFileSide(true, "cache")),
            ),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "cache") },
        )
        assertTrue(identical.isEmpty())

        val tool = ChangeEntry(
            path = "entry/Index.ets",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = "before\n",
            afterText = "after\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
        )
        assertEquals(
            listOf(tool),
            mergeWorkspaceTurnChanges(
                previous = emptyList(),
                entries = listOf(tool),
                observed = mapOf(
                    path("entry", "Index.ets") to
                        observed(ChangeStatus.MODIFIED, ChangeFileSide(true, "after\n")),
                ),
                diffs = emptyList(),
                basePath = workspace,
                readCurrentFile = { ChangeFileSide(true, "after\n") },
            ),
        )

        assertTrue(isTurnWorkspaceMetadataPath(".idea/.deveco/cxx/.clang-format"))
        assertTrue(isTurnWorkspaceMetadataPath(".git/index"))
        assertFalse(isTurnWorkspaceMetadataPath("d.txt"))
        assertFalse(isTurnWorkspaceMetadataPath(".idea.md"))
    }

    @Test
    fun `backend diffs add files and repair counts without replacing tool sides`() {
        val added = DevEcoHttpApi.FileEditDiff(
            path = "test.txt",
            additions = 100,
            deletions = 0,
            beforeText = "",
            afterText = "11\n",
            status = "added",
            patch = "@@ -0,0 +1 @@\n+11\n",
        )
        val addedEntry = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(added),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "11\n".repeat(100)) },
        ).single()
        assertEquals(ChangeStatus.ADDED, addedEntry.status)
        assertEquals(100, addedEntry.additions)
        assertEquals(100, addedEntry.afterText?.lines()?.count { it.isNotEmpty() })
        assertTrue(addedEntry.hasFullSnapshot)

        val tool = ChangeEntry(
            path = "entry/Index.ets",
            status = ChangeStatus.MODIFIED,
            additions = 0,
            deletions = 0,
            beforeText = "a\n",
            afterText = "b\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
        )
        val modified = DevEcoHttpApi.FileEditDiff(
            path = "entry/Index.ets",
            additions = 1,
            deletions = 1,
            beforeText = "a\n",
            afterText = "b\n",
            status = "modified",
            patch = "@@ -1 +1 @@\n-a\n+b\n",
        )
        val repaired = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = listOf(tool),
            observed = mapOf(path("entry", "Index.ets") to observed(ChangeStatus.MODIFIED)),
            diffs = listOf(modified),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "b\n") },
        ).single()
        assertEquals(1, repaired.additions)
        assertEquals(1, repaired.deletions)
        assertEquals("a\n", repaired.beforeText)
        assertEquals("b\n", repaired.afterText)
        assertTrue(repaired.hasFullSnapshot)
    }

    @Test
    fun `only full context diffs are reversible`() {
        val hunk = DevEcoHttpApi.FileEditDiff(
            path = "1.md",
            additions = 3,
            deletions = 1,
            beforeText = "a\n",
            afterText = "a\nb\nc\n",
            status = "modified",
            patch = "@@ -1 +1,3 @@\n-a\n+a\n+b\n+c\n",
        )

        val full = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(hunk.copy(fullContext = true)),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "a\nb\nc\nd\n") },
        ).single()
        assertTrue(full.hasFullSnapshot)
        assertTrue(full.hasReversibleSides())

        val partial = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(hunk),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "a\nb\nc\nd\n") },
        ).single()
        assertFalse(partial.hasFullSnapshot)
        assertFalse(partial.hasReversibleSides())

        val deleted = hunk.copy(
            path = "gone.md",
            additions = 0,
            deletions = 2,
            beforeText = "a\nb\n",
            afterText = "",
            status = "deleted",
            patch = "@@ -1,2 +0,0 @@\n-a\n-b\n",
        )
        val completeDelete = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(deleted),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(false, null) },
        ).single()
        assertTrue(completeDelete.hasFullSnapshot)
        assertEquals(2, completeDelete.deletions)

        val partialDelete = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(deleted.copy(additions = 1)),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(false, null) },
        ).single()
        assertFalse(partialDelete.hasFullSnapshot)
    }

    @Test
    fun `full context diff keeps the real bom on modified files`() {
        val diff = DevEcoHttpApi.FileEditDiff(
            path = "bom.txt",
            additions = 1,
            deletions = 1,
            beforeText = "bom-v1\n",
            afterText = "bom-v2\n",
            status = "modified",
            patch = "@@ -1 +1 @@\n-bom-v1\n+bom-v2\n",
            fullContext = true,
        )
        val trackerEntry = ChangeEntry(
            path = "bom.txt",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = "\uFEFFbom-v1\n",
            afterText = "\uFEFFbom-v2\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
        )

        val withTracker = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = listOf(trackerEntry),
            observed = emptyMap(),
            diffs = listOf(diff),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "\uFEFFbom-v2\n") },
        ).single()
        assertEquals("\uFEFFbom-v1\n", withTracker.beforeText)
        assertEquals("\uFEFFbom-v2\n", withTracker.afterText)

        val diffOnly = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = listOf(diff),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "\uFEFFbom-v2\n") },
        ).single()
        assertEquals("\uFEFFbom-v1\n", diffOnly.beforeText)
        assertEquals("\uFEFFbom-v2\n", diffOnly.afterText)
    }

    @Test
    fun `a second capture keeps the stored snapshot and refreshes the after side`() {
        val stored = ChangeEntry(
            path = "xx.txt",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 0,
            beforeText = "xx\r\n",
            afterText = "xx\r\nhello\r\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
        )
        val hunkOnly = stored.copy(
            additions = 1,
            afterText = "xx\r\nhello\r\nagain\r\n",
            hasFullSnapshot = false,
        )

        val refreshed = mergeWorkspaceTurnChanges(
            previous = listOf(stored),
            entries = listOf(hunkOnly),
            observed = emptyMap(),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "xx\r\nhello\r\nagain\r\n") },
        ).single()
        assertEquals("xx\r\n", refreshed.beforeText)
        assertEquals("xx\r\nhello\r\nagain\r\n", refreshed.afterText)
        assertTrue(refreshed.hasFullSnapshot)
        assertTrue(refreshed.hasReversibleSides())
        assertEquals(2, refreshed.additions)

        val deletedHunk = stored.copy(
            status = ChangeStatus.DELETED,
            additions = 0,
            deletions = 1,
            afterText = null,
            hasFullSnapshot = false,
            afterExists = false,
        )
        val deleted = mergeWorkspaceTurnChanges(
            previous = listOf(stored),
            entries = listOf(deletedHunk),
            observed = emptyMap(),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(false, null) },
        ).single()
        assertEquals("xx\r\n", deleted.beforeText)
        assertNull(deleted.afterText)
        assertTrue(deleted.hasFullSnapshot)
        assertTrue(deleted.hasReversibleSides())
        assertEquals(false, deleted.afterExists)
    }

    @Test
    fun `a second capture keeps shell files the fresh tool entries no longer see`() {
        val stored = ChangeEntry(
            path = "test.txt",
            status = ChangeStatus.ADDED,
            additions = 2,
            deletions = 0,
            beforeText = null,
            afterText = "11\n11\n",
            hasFullSnapshot = true,
            beforeExists = false,
            afterExists = true,
        )

        val changes = mergeWorkspaceTurnChanges(
            previous = listOf(stored),
            entries = emptyList(),
            observed = emptyMap(),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "11\n11\n") },
        )

        assertEquals(listOf(stored), changes)
    }

    @Test
    fun `fresh complete sides replace an incomplete capture of the same turn`() {
        val stale = ChangeEntry(
            path = "d.txt",
            status = ChangeStatus.MODIFIED,
            additions = 3,
            deletions = 0,
            beforeText = null,
            afterText = "22\n33\n44\n",
            hasFullSnapshot = false,
            beforeExists = true,
            afterExists = true,
        )

        val changes = mergeWorkspaceTurnChanges(
            previous = listOf(stale),
            entries = emptyList(),
            observed = mapOf(
                path("d.txt") to observed(ChangeStatus.MODIFIED, ChangeFileSide(true, "22\n33\n44\n")),
            ),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "22\n33\n44\n55\n66\n77\n") },
        )

        val entry = changes.single()
        assertEquals("22\n33\n44\n", entry.beforeText)
        assertEquals("22\n33\n44\n55\n66\n77\n", entry.afterText)
        assertTrue(entry.hasFullSnapshot)
        assertTrue(entry.hasReversibleSides())
    }

    @Test
    fun `observer keeps the first before and the last after and resets between turns`() {
        val observer = TurnWorkspaceObserver()
        observer.captureBefore(path("p.txt"), ChangeFileSide(true, "p"))
        observer.record(path("p.txt"), ChangeStatus.MODIFIED)
        observer.captureBefore(path("p.txt"), ChangeFileSide(true, "one"))
        observer.record(path("p.txt"), ChangeStatus.MODIFIED)

        val entry = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = observer.drain(),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "22") },
        ).single()
        assertEquals("p", entry.beforeText)
        assertEquals("22", entry.afterText)
        assertEquals(1, entry.additions)
        assertEquals(1, entry.deletions)
        assertTrue(entry.hasFullSnapshot)
        assertTrue(entry.hasReversibleSides())

        val nextTurn = TurnWorkspaceObserver()
        nextTurn.captureBefore(path("d.txt"), ChangeFileSide(true, "one\ntwo\n"))
        nextTurn.record(path("d.txt"), ChangeStatus.MODIFIED)
        val observation = nextTurn.drain().values.single()
        assertEquals(ChangeStatus.MODIFIED, observation.status)
        assertEquals(ChangeFileSide(true, "one\ntwo\n"), observation.before)

        val cancelled = TurnWorkspaceObserver()
        cancelled.captureBefore(path("p.txt"), ChangeFileSide(true, "stale"))
        cancelled.record(path("p.txt"), ChangeStatus.ADDED)
        cancelled.record(path("p.txt"), ChangeStatus.DELETED)
        assertTrue(cancelled.drain().isEmpty())
    }

    @Test
    fun `missing before text still blocks undo and later captures cannot rewrite it`() {
        val observer = TurnWorkspaceObserver()
        observer.captureBefore(path("p.txt"), ChangeFileSide(true, null))
        observer.record(path("p.txt"), ChangeStatus.MODIFIED)
        observer.captureBefore(path("p.txt"), ChangeFileSide(true, "22"))
        observer.record(path("p.txt"), ChangeStatus.MODIFIED)

        val snapshot = observer.drain()
        val entry = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = snapshot,
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "p") },
        ).single()

        assertEquals(ChangeFileSide(true, null), snapshot.values.single().before)
        assertEquals(ChangeStatus.MODIFIED, entry.status)
        assertNull(entry.beforeText)
        assertFalse(entry.hasFullSnapshot)
        assertFalse(entry.hasReversibleSides())
    }

    @Test
    fun `observed snapshots repair a hunk and keep observed creation undoable`() {
        val hunk = DevEcoHttpApi.FileEditDiff(
            path = "p.txt",
            additions = 1,
            deletions = 1,
            beforeText = "p",
            afterText = "22",
            status = "modified",
            patch = "@@ -1 +1 @@\n-p\n+22\n",
        )

        val repaired = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(
                path("p.txt") to observed(ChangeStatus.MODIFIED, ChangeFileSide(true, "p")),
            ),
            diffs = listOf(hunk),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "22") },
        ).single()
        assertEquals("p", repaired.beforeText)
        assertEquals("22", repaired.afterText)
        assertEquals(1, repaired.additions)
        assertEquals(1, repaired.deletions)
        assertTrue(repaired.hasFullSnapshot)

        val created = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = emptyList(),
            observed = mapOf(
                path("p.txt") to observed(ChangeStatus.ADDED, ChangeFileSide(false, null)),
            ),
            diffs = listOf(hunk),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "22") },
        ).single()
        assertEquals(ChangeStatus.ADDED, created.status)
        assertEquals(false, created.beforeExists)
        assertNull(created.beforeText)
        assertEquals("22", created.afterText)
        assertTrue(created.hasFullSnapshot)
        assertTrue(created.hasReversibleSides())
    }

    @Test
    fun `native workspace paths are relativized to the project root`() {
        assertEquals("test.txt", panelPath(workspace, path("test.txt")))
        assertEquals("entry/Index.ets", panelPath(workspace, path("entry", "Index.ets")))
        assertEquals("entry/Index.ets", panelPath(workspace, "entry/Index.ets"))
    }

    @Test
    fun `deduplication keeps tool observation and turn diff evidence on one entry`() {
        val file = path("evidence.txt")
        val toolEvidence = ChangeEvidence(
            ChangeEvidenceSource.TOOL,
            ChangeEvidenceConfidence.AUTHORITATIVE,
            ChangeEvidenceBasis.TOOL_RESULT,
            callId = "call-1",
        )
        val observationEvidence = ChangeEvidence(
            ChangeEvidenceSource.WORKSPACE,
            ChangeEvidenceConfidence.CORRELATED,
            ChangeEvidenceBasis.DECLARED_PATH,
            callId = "call-1",
        )
        val tool = ChangeEntry(
            path = file,
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = "a\n",
            afterText = "b\n",
            hasFullSnapshot = true,
            evidence = listOf(toolEvidence),
        )
        val diff = DevEcoHttpApi.FileEditDiff(
            path = file,
            additions = 1,
            deletions = 1,
            beforeText = "a\n",
            afterText = "b\n",
            status = "modified",
            patch = "@@ -1 +1 @@\n-a\n+b\n",
            fullContext = true,
        )

        val merged = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = listOf(tool),
            observed = mapOf(
                file to ObservedWorkspaceChange(ChangeStatus.MODIFIED, evidence = listOf(observationEvidence)),
            ),
            diffs = listOf(diff),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "b\n") },
        ).single()

        assertEquals(
            setOf(
                ChangeEvidenceSource.TOOL,
                ChangeEvidenceSource.WORKSPACE,
                ChangeEvidenceSource.TURN_DIFF,
            ),
            merged.evidence.map { it.source }.toSet(),
        )
        assertEquals(ChangeEvidenceConfidence.AUTHORITATIVE, merged.evidenceConfidence)
        assertEquals(2, merged.evidence.count { it.callId == "call-1" })
        assertEquals(3, merged.evidence.size)
    }

    @Test
    fun `a discontinuous observation cannot rewrite an authoritative tool snapshot`() {
        val file = path("authoritative.txt")
        val tool = ChangeEntry(
            path = file,
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = "a\n",
            afterText = "b\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
            evidence = listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.TOOL,
                    ChangeEvidenceConfidence.AUTHORITATIVE,
                    ChangeEvidenceBasis.TOOL_RESULT,
                    callId = "tool-1",
                ),
            ),
        )
        val observed = ObservedWorkspaceChange(
            status = ChangeStatus.MODIFIED,
            before = ChangeFileSide(true, "user-edit\n"),
            evidence = listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.WORKSPACE,
                    ChangeEvidenceConfidence.CORRELATED,
                    ChangeEvidenceBasis.DECLARED_PATH,
                    callId = "shell-1",
                ),
            ),
        )

        val merged = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = listOf(tool),
            observed = mapOf(file to observed),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "user-edit-2\n") },
        ).single()

        assertEquals("a\n", merged.beforeText)
        assertEquals("b\n", merged.afterText)
        assertEquals(1, merged.additions)
        assertEquals(1, merged.deletions)
        assertTrue(merged.evidence.any { it.source == ChangeEvidenceSource.WORKSPACE })
    }

    @Test
    fun `a continuous formatter observation advances an authoritative after side`() {
        val file = path("formatted.txt")
        val tool = ChangeEntry(
            path = file,
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = "a\n",
            afterText = "b\n",
            hasFullSnapshot = true,
            beforeExists = true,
            afterExists = true,
            evidence = listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.TOOL,
                    ChangeEvidenceConfidence.AUTHORITATIVE,
                    ChangeEvidenceBasis.TOOL_RESULT,
                    callId = "tool-1",
                ),
            ),
        )
        val observed = ObservedWorkspaceChange(
            status = ChangeStatus.MODIFIED,
            before = ChangeFileSide(true, "b\n"),
            evidence = listOf(
                ChangeEvidence(
                    ChangeEvidenceSource.PATH_PROBE,
                    ChangeEvidenceConfidence.TURN_SCOPED,
                    ChangeEvidenceBasis.COMMAND_PATH,
                    callId = "format-1",
                ),
            ),
        )

        val merged = mergeWorkspaceTurnChanges(
            previous = emptyList(),
            entries = listOf(tool),
            observed = mapOf(file to observed),
            diffs = emptyList(),
            basePath = workspace,
            readCurrentFile = { ChangeFileSide(true, "formatted-b\n") },
        ).single()

        assertEquals("a\n", merged.beforeText)
        assertEquals("formatted-b\n", merged.afterText)
        assertEquals(1, merged.additions)
        assertEquals(1, merged.deletions)
        assertTrue(merged.allowsEvidenceBasedRevert)
    }
}
