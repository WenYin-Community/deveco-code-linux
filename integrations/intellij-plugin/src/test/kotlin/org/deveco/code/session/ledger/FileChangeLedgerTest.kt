package org.deveco.code.session.ledger

import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

internal class FileChangeLedgerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `undo and redo restore exact bytes including bom and crlf`() {
        val root = temporary.root.toPath()
        val file = root.resolve("notes.txt")
        val before = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "one\r\ntwo\r\n".toByteArray()
        val after = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "one\r\nchanged\r\n".toByteArray()
        Files.write(file, before)
        val ledger = ledger(root)

        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("call-1", "turn-1", "edit", listOf(edit("notes.txt")))
        Files.write(file, after)
        ledger.completeToolCall("call-1")

        val change = ledger.projectTurn("main", "turn-1").single()
        assertTrue(change.ledgerManaged)
        assertTrue(change.ledgerReversible)

        val undo = ledger.prepareTurnRestore("main", "turn-1", undo = true)
        assertTrue(undo.blocked.toString(), undo.blocked.isEmpty())
        ledger.applyTurnRestore(undo, undo = true)
        assertArrayEquals(before, Files.readAllBytes(file))

        val redo = ledger.prepareTurnRestore("main", "turn-1", undo = false)
        ledger.applyTurnRestore(redo, undo = false)
        assertArrayEquals(after, Files.readAllBytes(file))
    }

    @Test
    fun `utf16 redirected text is card eligible and restores exact bytes`() {
        val root = temporary.root.toPath()
        val file = root.resolve("redirected.txt")
        val before = "redir0\n".toByteArray()
        val after = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "redir1\r\n".toByteArray(Charsets.UTF_16LE)
        Files.write(file, before)
        val ledger = ledger(root)

        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("call-1", "turn-1", "shell", listOf(edit("redirected.txt")))
        Files.write(file, after)
        ledger.completeToolCall("call-1")

        val change = ledger.projectTurn("main", "turn-1").single()
        assertTrue(change.ledgerReversible)
        assertEquals("redir0\n", change.beforeText)
        assertEquals("redir1\r\n", change.afterText)
        assertEquals(1, change.additions)
        assertEquals(1, change.deletions)

        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-1", undo = true), undo = true)
        assertArrayEquals(before, Files.readAllBytes(file))
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-1", undo = false), undo = false)
        assertArrayEquals(after, Files.readAllBytes(file))
    }

    @Test
    fun `maximum sequence remains current after the first append`() {
        val session = temporary.newFolder("sequence-cache").toPath()
        val store = FileLedgerStore(session, 1024, 4096)

        assertTrue(store.readEvents().isEmpty())
        store.append(LedgerEvent(type = "message", sequence = 1, messageId = "turn"))

        assertEquals(1L, store.maxSequence())
    }

    @Test
    fun `multiple edits in one turn project first before to final after`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        ledger.beginToolCall("one", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        ledger.beginToolCall("two", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("v0", change.beforeText)
        assertEquals("v2", change.afterText)
        assertEquals(1, change.additions)
        assertEquals(1, change.deletions)

        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("v0", Files.readString(file))
    }

    @Test
    fun `create then delete has no net card but remains recoverable`() {
        val root = temporary.root.toPath()
        val file = root.resolve("new.txt")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        ledger.beginToolCall("create", "turn", "write", listOf(edit("new.txt")))
        Files.writeString(file, "new")
        ledger.completeToolCall("create")
        ledger.beginToolCall("delete", "turn", "delete", listOf(edit("new.txt")))
        Files.delete(file)
        ledger.completeToolCall("delete")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertTrue(ledger.prepareTurnRestore("main", "turn", undo = true).blocked.isEmpty())
    }

    @Test
    fun `current content conflict blocks the whole undo`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "a0")
        Files.writeString(second, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall(
            "call",
            "turn",
            "apply_patch",
            listOf(edit("a.txt"), edit("b.txt")),
        )
        Files.writeString(first, "a1")
        Files.writeString(second, "b1")
        ledger.completeToolCall("call")
        Files.writeString(second, "manual")

        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked["b.txt"] is LedgerRestoreBlock.Conflict)
        assertEquals("a1", Files.readString(first))
    }

    @Test
    fun `restart leaves a pending write without changing the file or fabricating a commit`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val first = ledger(root)
        first.markMessage("main", "turn")
        first.beginToolCall("call", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "after")

        assertEquals("after", Files.readString(file))
        assertTrue(ledger(root).projectTurn("main", "turn").isEmpty())
    }

    @Test
    fun `restart leaves an interrupted restore unchanged for explicit user recovery`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "a0")
        Files.writeString(second, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "apply_patch", listOf(edit("a.txt"), edit("b.txt")))
        Files.writeString(first, "a1")
        Files.writeString(second, "b1")
        assertTrue(ledger.completeToolCall("call").isEmpty())

        val store = store(root)
        val mutations = store.readEvents().mapNotNull { it.mutation }
        Files.writeString(first, "a0")
        store.append(
            LedgerEvent(
                type = "pending",
                sequence = mutations.maxOf { it.sequence } + 1,
                branchId = "main",
                transactionId = "interrupted-undo",
                turnId = "turn",
                role = FileMutationRole.UNDO,
                pending = mutations.map {
                    PendingFileRecord(
                        pathRaw = it.pathRaw,
                        resolvedPath = root.resolve(it.pathRaw).toString(),
                        beforeVersionId = it.afterVersionId,
                        afterVersionId = it.beforeVersionId,
                    )
                },
            ),
        )

        assertEquals("a0", Files.readString(first))
        assertEquals("b1", Files.readString(second))
        assertNull(ledger(root).isTurnUndone("main", "turn"))
    }

    @Test
    fun `restart does not compensate over an external edit`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "a0")
        Files.writeString(second, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "apply_patch", listOf(edit("a.txt"), edit("b.txt")))
        Files.writeString(first, "a1")
        Files.writeString(second, "b1")
        assertTrue(ledger.completeToolCall("call").isEmpty())

        val store = store(root)
        val mutations = store.readEvents().mapNotNull { it.mutation }
        Files.writeString(first, "a0")
        Files.writeString(second, "manual")
        store.append(
            LedgerEvent(
                type = "pending",
                sequence = mutations.maxOf { it.sequence } + 1,
                branchId = "main",
                transactionId = "interrupted-undo",
                turnId = "turn",
                role = FileMutationRole.UNDO,
                pending = mutations.map {
                    PendingFileRecord(
                        pathRaw = it.pathRaw,
                        resolvedPath = root.resolve(it.pathRaw).toString(),
                        beforeVersionId = it.afterVersionId,
                        afterVersionId = it.beforeVersionId,
                    )
                },
            ),
        )

        assertEquals("a0", Files.readString(first))
        assertEquals("manual", Files.readString(second))
        assertNull(ledger(root).isTurnUndone("main", "turn"))
    }

    @Test
    fun `missing content version stays out of the card and its undo`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "after")
        assertTrue(ledger.completeToolCall("call").isEmpty())
        val beforeId = store(root).readEvents().mapNotNull { it.mutation }.single().beforeVersionId
        Files.delete(root.resolve("ledger").resolve("versions").resolve(beforeId))

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertFalse(ledger.hasCommittedTurnEdits("main", "turn"))
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.actions.isEmpty())
        assertTrue(plan.blocked.isEmpty())
        ledger.applyTurnRestore(plan, undo = true)
        assertEquals("after", Files.readString(file))
    }

    @Test
    fun `file over the size limit reports why it was not recorded`() {
        val root = temporary.root.toPath()
        val file = root.resolve("large.bin")
        Files.writeString(file, "small")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "write", listOf(edit("large.bin")))
        Files.write(file, ByteArray(FileLedgerLimits().maxFileBytes.toInt() + 1))

        val notices = ledger.completeToolCall("call")

        assertEquals(FileLedgerNoticeReason.FILE_TOO_LARGE, notices.single().reason)
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
    }

    @Test
    fun `message restore forks a branch and only reverts later mutations`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertEquals(MessageRestoreDisposition.RESTORE, plan.items.single().disposition)
        assertEquals("v2", Files.readString(file))
        val branch = ledger.forkForMessageRestore(plan)
        ledger.markMessage(branch, "new-turn")
        ledger.applyMessageRestore(plan, branch)

        assertEquals("v1", Files.readString(file))
        assertTrue(ledger.projectTurn(branch, "new-turn").isEmpty())
        assertEquals("v1", ledger.projectTurn(branch, "turn-1").single().afterText)
        assertEquals("v2", ledger.projectTurn("main", "turn-2").single().afterText)
    }

    @Test
    fun `message restore keeps a manual edit between the retained and removed turns`() {
        val root = temporary.root.toPath()
        val a = root.resolve("a.txt")
        val b = root.resolve("b.txt")
        Files.writeString(a, "v0")
        Files.writeString(b, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(a, "v1")
        ledger.completeToolCall("one")

        Files.writeString(a, "v1-manual")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two-a", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(a, "v2")
        ledger.completeToolCall("two-a")
        ledger.beginToolCall("two-b", "turn-2", "edit", listOf(edit("b.txt")))
        Files.writeString(b, "b1")
        ledger.completeToolCall("two-b")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertFalse("turn-1" in plan.excludedTurnIds)
        assertEquals(
            mapOf(
                "a.txt" to MessageRestoreDisposition.RESTORE,
                "b.txt" to MessageRestoreDisposition.RESTORE,
            ),
            plan.items.associate { it.pathRaw to it.disposition },
        )
        assertEquals(
            mapOf("a.txt" to "v1-manual", "b.txt" to "b0"),
            plan.actions.associate {
                it.pathRaw to store(root).readVersion(it.targetVersionId).bytes?.decodeToString()
            },
        )
        val branch = ledger.forkForMessageRestore(plan)
        ledger.applyMessageRestore(plan, branch)
        assertEquals("v1-manual", Files.readString(a))
        assertEquals("b0", Files.readString(b))
    }

    @Test
    fun `message restore rejects a suffix that crosses an unrecorded manual edit`() {
        val root = temporary.root.toPath()
        val a = root.resolve("a.txt")
        Files.writeString(a, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(a, "v1")
        ledger.completeToolCall("one")
        Files.writeString(a, "v1-manual")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(a, "v2")
        ledger.completeToolCall("two")

        val plan = ledger.prepareMessageRestore("main", "turn-1", "turn-1")

        assertEquals(setOf("turn-1", "turn-2"), plan.excludedTurnIds)
        assertTrue(plan.actions.isEmpty())
        assertEquals(MessageRestoreDisposition.UNSUPPORTED, plan.items.single().disposition)
        assertEquals("v2", Files.readString(a))
    }

    @Test
    fun `move only does not create a content change card`() {
        val root = temporary.root.toPath()
        val source = root.resolve("old.txt")
        val target = root.resolve("new.txt")
        Files.writeString(source, "payload")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        val move = ToolEditTracker.FileEdit(
            path = "new.txt",
            additions = 0,
            deletions = 0,
            isMove = true,
            originalPath = "old.txt",
        )
        ledger.beginToolCall("move", "turn", "move", listOf(move))
        Files.move(source, target)
        ledger.completeToolCall("move")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertTrue(ledger.prepareTurnRestore("main", "turn", undo = true).actions.isEmpty())
    }

    @Test
    fun `move followed by an edit only undoes the displayed content change`() {
        val root = temporary.root.toPath()
        val source = root.resolve("old.txt")
        val target = root.resolve("new.txt")
        Files.writeString(source, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall(
            "move",
            "turn",
            "move",
            listOf(
                ToolEditTracker.FileEdit(
                    path = "new.txt",
                    additions = 0,
                    deletions = 0,
                    isMove = true,
                    originalPath = "old.txt",
                ),
            ),
        )
        Files.move(source, target)
        ledger.completeToolCall("move")
        ledger.beginToolCall("edit", "turn", "edit", listOf(edit("new.txt")))
        Files.writeString(target, "v2")
        ledger.completeToolCall("edit")

        val change = ledger.projectTurn("main", "turn").single()
        assertFalse(change.isMove)
        assertNull(change.previousPath)
        assertEquals("new.txt", change.path)
        assertEquals(1, change.additions)
        assertEquals(1, change.deletions)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertFalse(Files.exists(source))
        assertEquals("v0", Files.readString(target))

        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = false), undo = false)
        assertFalse(Files.exists(source))
        assertEquals("v2", Files.readString(target))
    }

    @Test
    fun `absolute path outside the project uses the same ledger`() {
        val project = temporary.newFolder("project").toPath()
        val file = temporary.newFolder("external").toPath().resolve("note.txt")
        Files.writeString(file, "before")
        val ledger = FileChangeLedger.forDirectory(
            project.resolve("ledger"),
            "session",
            project,
            TestFileCaptureSource(),
        )
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("outside", "turn", "write", listOf(edit(file.toString())))
        Files.writeString(file, "after")
        ledger.completeToolCall("outside")

        assertEquals("before", ledger.projectTurn("main", "turn").single().beforeText)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("before", Files.readString(file))
    }

    @Test
    fun `message restore keeps manually changed content`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")
        Files.writeString(file, "manual")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertEquals(MessageRestoreDisposition.KEEP_CURRENT, plan.items.single().disposition)
        val branch = ledger.forkForMessageRestore(plan)
        ledger.applyMessageRestore(plan, branch)
        assertEquals("manual", Files.readString(file))
    }

    @Test
    fun `message restore blocks all files when any recorded file is externally changed`() {
        val root = temporary.root.toPath()
        val recorded = root.resolve("recorded.txt")
        val modified = root.resolve("modified.txt")
        Files.writeString(recorded, "v0")
        Files.writeString(modified, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall(
            "call",
            "turn",
            "edit",
            listOf(edit("recorded.txt"), edit("modified.txt")),
        )
        Files.writeString(recorded, "v1")
        Files.writeString(modified, "v1")
        ledger.completeToolCall("call")
        Files.writeString(modified, "manual")

        val plan = ledger.prepareMessageRestore("main", "turn", "turn")
        assertEquals(
            setOf(MessageRestoreDisposition.RESTORE, MessageRestoreDisposition.KEEP_CURRENT),
            plan.items.map { it.disposition }.toSet(),
        )
        assertTrue(plan.actions.isEmpty())
        val branch = ledger.forkForMessageRestore(plan)
        ledger.applyMessageRestore(plan, branch)

        assertEquals("v1", Files.readString(recorded))
        assertEquals("manual", Files.readString(modified))
    }

    @Test
    fun `message restore stops at the manual edit before the removed turn`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        Files.writeString(file, "external")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertEquals(MessageRestoreDisposition.RESTORE, plan.items.single().disposition)
        assertEquals("external", store(root).readVersion(plan.actions.single().targetVersionId).bytes?.decodeToString())
        assertEquals("v2", Files.readString(file))
    }

    @Test
    fun `windows path spelling changes aggregate into one row`() {
        assumeTrue(java.io.File.separatorChar == '\\')
        val root = temporary.root.toPath()
        val file = root.resolve("dir").resolve("file.txt")
        Files.createDirectories(file.parent)
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("one", "turn", "edit", listOf(edit("dir/file.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        ledger.beginToolCall("two", "turn", "edit", listOf(edit("DIR\\FILE.TXT")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")

        assertEquals(1, ledger.projectTurn("main", "turn").size)
    }

    @Test
    fun `a later turn blocks undo until that turn is undone first`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two")

        val blocked = ledger.prepareTurnRestore("main", "turn-1", undo = true)
        assertTrue(blocked.blocked["a.txt"] is LedgerRestoreBlock.LaterTurnConflict)
        assertEquals("v2", Files.readString(file))

        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-2", undo = true), undo = true)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-1", undo = true), undo = true)
        assertEquals("v0", Files.readString(file))
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-1", undo = false), undo = false)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn-2", undo = false), undo = false)
        assertEquals("v2", Files.readString(file))
    }

    @Test
    fun `compensation refuses to overwrite content changed after the restore`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "after")
        ledger.completeToolCall("call")
        val mutation = store(root).readEvents().mapNotNull { it.mutation }.single()
        Files.writeString(file, "newer external content")

        val failed = FileLedgerRestorer.compensate(
            listOf(
                AppliedLedgerRestore(
                    pathRaw = "a.txt",
                    path = file,
                    beforeVersionId = mutation.beforeVersionId,
                    afterVersionId = mutation.afterVersionId,
                    operation = mutation.operation,
                ),
            ),
            store(root),
        )

        assertEquals(listOf("a.txt"), failed)
        assertEquals("newer external content", Files.readString(file))
    }

    @Test
    fun `move over an existing target does not enter the content card`() {
        val root = temporary.root.toPath()
        val source = root.resolve("old.txt")
        val target = root.resolve("new.txt")
        Files.writeString(source, "source")
        Files.writeString(target, "existing target")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall(
            "move",
            "turn",
            "move",
            listOf(ToolEditTracker.FileEdit("new.txt", 0, 0, isMove = true, originalPath = "old.txt")),
        )
        Files.delete(source)
        Files.writeString(target, "source")
        ledger.completeToolCall("move")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertTrue(ledger.prepareTurnRestore("main", "turn", undo = true).actions.isEmpty())
    }

    @Test
    fun `overlapping file operations are rejected by the shared path lock`() {
        val path = temporary.root.toPath().resolve("locked.txt")
        val previous = System.setProperty("deveco.fileLockWaitMillis", "30")
        try {
            PathMutationLocks.withLocks(listOf(path)) {
                val failure = AtomicReference<Throwable?>()
                val worker = Thread {
                    failure.set(
                        runCatching {
                            PathMutationLocks.withLocks(listOf(path)) {
                                throw AssertionError("overlapping lock should fail")
                            }
                        }.exceptionOrNull(),
                    )
                }
                worker.start()
                worker.join()
                assertTrue(failure.get() is LedgerPathLocked)
                PathMutationLocks.withLocks(listOf(path)) {}
            }
        } finally {
            if (previous == null) {
                System.clearProperty("deveco.fileLockWaitMillis")
            } else {
                System.setProperty("deveco.fileLockWaitMillis", previous)
            }
        }
    }

    @Test
    fun `unresolved edit file restore remains visible after restart`() {
        val root = temporary.root.toPath()
        val file = root.resolve("operation.txt")
        Files.writeString(file, "after")
        val ledger = ledger(root)
        val plan = MessageRestorePlan(
            parentBranchId = "main",
            messageId = "turn-1",
            forkSequence = 1,
            actions = listOf(
                LedgerRestoreAction(
                    pathRaw = file.toString(),
                    path = file,
                    expectedVersionId = MISSING_FILE_VERSION,
                    targetVersionId = MISSING_FILE_VERSION,
                ),
            ),
            items = emptyList(),
        )

        val operationId = ledger.beginMessageRestoreOperation(plan)
        assertEquals("after", Files.readString(file))
        val operation = store(root).readEvents().single { it.type == TYPE_MESSAGE_OPERATION }
        assertTrue(
            store(root).readEvents().none {
                it.type == TYPE_MESSAGE_OPERATION_DONE && it.transactionId == operation.transactionId
            },
        )

        ledger.resolveMessageRestoreOperation(operationId)
        assertTrue(
            store(root).readEvents().any {
                it.type == TYPE_MESSAGE_OPERATION_DONE && it.transactionId == operation.transactionId
            },
        )
    }

    @Test
    fun `default limits follow the final storage policy`() {
        val limits = FileLedgerLimits()
        assertEquals(2L * 1024 * 1024, limits.maxFileBytes)
        assertEquals(50L * 1024 * 1024, limits.sessionQuotaBytes)
        assertEquals(30L * 24 * 60 * 60 * 1000, limits.retentionMillis)
    }

    @Test
    fun `restore with held plan locks does not reacquire them on the writer thread`() {
        val root = temporary.root.toPath()
        val file = root.resolve("held.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("held.txt")))
        Files.writeString(file, "after")
        ledger.completeToolCall("call")
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)

        val previous = System.setProperty("deveco.fileLockWaitMillis", "50")
        try {
            PathMutationLocks.withLocks(plan.actions.map { it.path }) {
                val failure = AtomicReference<Throwable?>()
                val writer = Thread {
                    failure.set(
                        runCatching {
                            ledger.applyTurnRestore(plan, undo = true, locksHeld = true)
                        }.exceptionOrNull(),
                    )
                }
                writer.start()
                writer.join()
                assertNull(failure.get())
                assertEquals("before", Files.readString(file))
            }
        } finally {
            if (previous == null) {
                System.clearProperty("deveco.fileLockWaitMillis")
            } else {
                System.setProperty("deveco.fileLockWaitMillis", previous)
            }
        }
    }

    @Test
    fun `execution layer receipt becomes the authoritative card without client capture`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "after")
        val beforeId = sha256("before")
        val afterId = sha256("after")
        val source = TestFileCaptureSource().apply {
            versions[beforeId] = "before".toByteArray()
            versions[afterId] = "after".toByteArray()
            captures = listOf(receipt("call", "a.txt", beforeId, afterId, "write"))
        }
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")

        assertTrue(ledger.completeToolCall("call", "turn", "main").isEmpty())
        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
        assertTrue(change.ledgerReversible)
    }

    @Test
    fun `committed execution receipt is reconciled when completion notification is missed`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "after")
        val beforeId = sha256("before")
        val afterId = sha256("after")
        val source = TestFileCaptureSource().apply {
            versions[beforeId] = "before".toByteArray()
            versions[afterId] = "after".toByteArray()
            captures = listOf(receipt("call", "a.txt", beforeId, afterId, "write"))
        }
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "write", listOf(edit("a.txt")))

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
        assertTrue(change.ledgerReversible)
    }

    @Test
    fun `legacy mutation without turn id is bound by call and remains projectable`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val store = store(root)
        val beforeId = store.storeVersion(Files.readAllBytes(file))!!
        Files.writeString(file, "after")
        val afterId = store.storeVersion(Files.readAllBytes(file))!!
        store.append(
            LedgerEvent(
                type = "mutation",
                sequence = 1,
                mutation = FileMutationRecord(
                    mutationId = "mutation",
                    transactionId = "transaction",
                    sessionId = "session",
                    branchId = "main",
                    messageId = "assistant-message",
                    turnId = null,
                    callId = "call",
                    sequence = 1,
                    pathRaw = "a.txt",
                    operation = FileCaptureOperation.UPDATE,
                    beforeVersionId = beforeId,
                    afterVersionId = afterId,
                    captureAdapter = "write",
                    state = FileMutationState.COMMITTED,
                ),
            ),
        )
        val ledger = ledger(root)

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        ledger.bindTurn("call", "turn")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
        val reopened = ledger(root)
        assertEquals("a.txt", reopened.projectTurn("main", "turn").single().path)
        reopened.applyTurnRestore(
            reopened.prepareTurnRestore("main", "turn", undo = true),
            undo = true,
        )
        assertEquals("before", Files.readString(file))
    }

    @Test
    fun `turn binding recorded before capture import resolves when mutation arrives`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "after")
        val beforeId = sha256("before")
        val afterId = sha256("after")
        val source = TestFileCaptureSource().apply {
            versions[beforeId] = "before".toByteArray()
            versions[afterId] = "after".toByteArray()
            captures = listOf(receipt("call", "a.txt", beforeId, afterId, "edit"))
        }
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")

        ledger.bindTurn("call", "turn")
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertTrue(ledger.completeToolCall("call", null, "main").isEmpty())

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
        val reopened = ledger(root, source)
        assertEquals("a.txt", reopened.projectTurn("main", "turn").single().path)
    }

    @Test
    fun `retention removes only expired idle histories without incomplete work`() {
        val root = temporary.newFolder("retention").toPath()
        val old = root.resolve("old")
        val active = root.resolve("active")
        val incomplete = root.resolve("incomplete")
        FileChangeLedger.forDirectory(old, "old", null, TestFileCaptureSource())
            .markMessage("main", "message")
        FileChangeLedger.forDirectory(active, "active", null, TestFileCaptureSource())
            .markMessage("main", "message")
        val pendingLedger = FileChangeLedger.forDirectory(incomplete, "incomplete", null, TestFileCaptureSource())
        pendingLedger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt")))
        val expiredTime = FileTime.fromMillis(1_000L)
        listOf(old, active, incomplete).forEach { directory ->
            Files.walk(directory).use { paths -> paths.forEach { Files.setLastModifiedTime(it, expiredTime) } }
        }

        FileLedgerMaintenance.cleanup(
            root,
            setOf("active"),
            FileLedgerLimits(retentionMillis = 1_000L),
            now = 10_000L,
        )

        assertFalse(Files.exists(old))
        assertTrue(Files.exists(active))
        assertTrue(Files.exists(incomplete))
    }

    @Test
    fun `same turn edit replaced by move is neither projected nor restorable`() {
        val root = temporary.newFolder("move-over-edit").toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "moved")
        val store = store(root)
        val original = store.storeVersion("original".toByteArray())!!
        val edited = store.storeVersion("edited".toByteArray())!!
        val moved = store.storeVersion("moved".toByteArray())!!
        store.append(
            LedgerEvent(
                type = "mutation",
                sequence = 1,
                mutation = mutationRecord(
                    sequence = 1,
                    turnId = "turn",
                    pathRaw = "a.txt",
                    operation = FileCaptureOperation.UPDATE,
                    before = original,
                    after = edited,
                ),
            ),
        )
        store.append(
            LedgerEvent(
                type = "mutation",
                sequence = 2,
                mutation = mutationRecord(
                    sequence = 2,
                    turnId = "turn",
                    pathRaw = "a.txt",
                    previousPathRaw = "b.txt",
                    operation = FileCaptureOperation.MOVE,
                    before = moved,
                    after = moved,
                ),
            ),
        )
        val ledger = ledger(root)

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.actions.isEmpty())
        assertTrue(plan.blocked.isEmpty())
    }

    @Test
    fun `late edit after undo clears the undone state`() {
        val root = temporary.newFolder("late-edit-undo").toPath()
        val store = store(root)
        listOf(
            FileMutationRole.EDIT to "after-edit",
            FileMutationRole.UNDO to "after-undo",
            FileMutationRole.EDIT to "after-late-edit",
        ).forEachIndexed { index, (role, after) ->
            store.append(
                LedgerEvent(
                    type = "mutation",
                    sequence = index + 1L,
                    mutation = mutationRecord(
                        sequence = index + 1L,
                        turnId = "turn",
                        pathRaw = "a.txt",
                        operation = FileCaptureOperation.UPDATE,
                        before = "before",
                        after = after,
                        role = role,
                    ),
                ),
            )
        }
        val ledger = ledger(root)

        assertNull(ledger.isTurnUndone("main", "turn"))
        assertNull(ledger.projectTurnView("main", "turn").undone)
    }

    @Test
    fun `projectSessionLiveChanges aggregates across turns and omits reverted files`() {
        val root = temporary.root.toPath()
        val modified = root.resolve("mod.txt")
        val reverted = root.resolve("reverted.txt")
        val added = root.resolve("added.txt")
        val emptyAdded = root.resolve(".gitkeep")
        val deleted = root.resolve("deleted.txt")
        Files.writeString(modified, "line1\nline2\n")
        Files.writeString(reverted, "same\n")
        Files.writeString(deleted, "bye\n")
        val ledger = ledger(root)

        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall(
            "call-1",
            "turn-1",
            "edit",
            listOf(edit("mod.txt"), edit("reverted.txt"), edit("added.txt"), edit(".gitkeep")),
        )
        Files.writeString(modified, "line1\nline2\nline3\n")
        Files.writeString(reverted, "temp\n")
        Files.writeString(added, "new1\nnew2\n")
        Files.writeString(emptyAdded, "")
        ledger.completeToolCall("call-1")

        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall(
            "call-2",
            "turn-2",
            "edit",
            listOf(edit("mod.txt"), edit("reverted.txt"), edit("deleted.txt")),
        )
        Files.writeString(modified, "line1\nline2\nline3\nline4\n")
        Files.writeString(reverted, "same\n")
        Files.delete(deleted)
        ledger.completeToolCall("call-2")

        val live = ledger.projectSessionLiveChanges().associateBy { it.path }
        assertEquals(setOf(".gitkeep", "mod.txt", "added.txt", "deleted.txt"), live.keys)
        assertEquals(2, live.getValue("mod.txt").additions)
        assertEquals(0, live.getValue("mod.txt").deletions)
        assertEquals(2, live.getValue("added.txt").additions)
        assertEquals(ChangeStatus.ADDED, live.getValue(".gitkeep").status)
        assertEquals(0, live.getValue(".gitkeep").additions)
        assertEquals(0, live.getValue(".gitkeep").deletions)
        assertTrue(live.getValue(".gitkeep").noTextDiff)
        assertEquals(1, live.getValue("deleted.txt").deletions)
        assertFalse(live.containsKey("reverted.txt"))
    }

    @Test
    fun `projectSessionArtifacts returns live new text and binary files only`() {
        val root = temporary.root.toPath()
        val existing = root.resolve("existing.txt")
        val note = root.resolve("note.txt")
        val empty = root.resolve(".gitkeep")
        val binary = root.resolve("image.bin")
        val transient = root.resolve("transient.txt")
        Files.writeString(existing, "before\n")
        val ledger = ledger(root)

        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall(
            "create",
            "turn-1",
            "write",
            listOf(edit("existing.txt"), edit("note.txt"), edit(".gitkeep"), edit("image.bin"), edit("transient.txt")),
        )
        Files.writeString(existing, "before\nmodified\n")
        Files.writeString(note, "first\nsecond\n")
        Files.writeString(empty, "")
        Files.write(binary, byteArrayOf(0, 1, 2))
        Files.writeString(transient, "temporary\n")
        ledger.completeToolCall("create")

        ledger.beginToolCall("delete", "turn-1", "delete", listOf(edit("transient.txt")))
        Files.delete(transient)
        ledger.completeToolCall("delete")

        val artifacts = ledger.projectSessionArtifacts()

        assertEquals(listOf(".gitkeep", "image.bin", "note.txt"), artifacts.map { it.path })
        assertTrue(artifacts.single { it.path == ".gitkeep" }.noTextDiff)
        assertTrue(artifacts.single { it.path == "image.bin" }.binary)
        assertEquals(2, artifacts.single { it.path == "note.txt" }.additions)
        assertFalse(artifacts.any { it.path == "existing.txt" || it.path == "transient.txt" })
    }

    private fun ledger(root: Path, captures: FileCaptureSource = TestFileCaptureSource()): FileChangeLedger =
        FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, captures)

    private fun store(root: Path): FileLedgerStore =
        FileLedgerStore(root.resolve("ledger"), 2L * 1024 * 1024, 50L * 1024 * 1024)

    private fun receipt(
        callId: String,
        pathRaw: String,
        beforeVersionId: String,
        afterVersionId: String,
        adapter: String,
    ) = ExternalFileCapture(
        captureId = "cap-$callId",
        messageId = "message",
        callId = callId,
        adapter = adapter,
        files = listOf(
            CaptureFileRecord(
                pathRaw = pathRaw,
                beforeVersionId = beforeVersionId,
                operation = "UPDATE",
                afterVersionId = afterVersionId,
            ),
        ),
        notices = emptyList(),
        committed = true,
    )

    private fun edit(path: String) = ToolEditTracker.FileEdit(path, 0, 0)

    private fun mutationRecord(
        sequence: Long,
        turnId: String,
        pathRaw: String,
        operation: FileCaptureOperation,
        before: String,
        after: String,
        previousPathRaw: String? = null,
        role: FileMutationRole = FileMutationRole.EDIT,
    ) = FileMutationRecord(
        mutationId = "mutation-$sequence",
        transactionId = "transaction-$sequence",
        sessionId = "session",
        branchId = "main",
        messageId = "assistant-$turnId",
        turnId = turnId,
        callId = "call-$sequence",
        sequence = sequence,
        pathRaw = pathRaw,
        previousPathRaw = previousPathRaw,
        operation = operation,
        beforeVersionId = before,
        afterVersionId = after,
        captureAdapter = "edit",
        state = FileMutationState.COMMITTED,
        role = role,
    )

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
