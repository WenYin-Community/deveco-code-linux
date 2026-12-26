package org.deveco.code.session.ledger

import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class FileLedgerRegressionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `late capture keeps ownership of its earlier message during message restore`() {
        val root = temporary.root.toPath()
        val file = root.resolve("owned.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.markMessage("main", "turn-2")

        ledger.beginToolCall("late", "turn-1", "write", listOf(edit("owned.txt")))
        Files.writeString(file, "after")
        ledger.completeToolCall("late", "turn-1", "main")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertTrue(plan.items.isEmpty())
        assertTrue(plan.actions.isEmpty())
        assertFalse("turn-1" in plan.excludedTurnIds)
        assertEquals("after", Files.readString(file))
    }

    @Test
    fun `late capture does not reverse the version order of later turns`() {
        val root = temporary.root.toPath()
        val file = root.resolve("ordered.txt")
        Files.writeString(file, "v2")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.markMessage("main", "turn-2")
        val store = FileLedgerStore(root.resolve("ledger"), 1024, 4096)
        val v0 = store.storeVersion("v0".toByteArray())!!
        val v1 = store.storeVersion("v1".toByteArray())!!
        val v2 = store.storeVersion("v2".toByteArray())!!
        store.append(
            LedgerEvent(
                type = "mutation",
                sequence = 10,
                mutation = mutation("turn-2", 10, "ordered.txt", v1, v2),
            ),
        )
        store.append(
            LedgerEvent(
                type = "mutation",
                sequence = 11,
                mutation = mutation("turn-1", 11, "ordered.txt", v0, v1),
            ),
        )

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        assertEquals(1, plan.actions.size)
        assertEquals("v1", store.readVersion(plan.actions.single().targetVersionId).bytes?.decodeToString())
        val branch = ledger.forkForMessageRestore(plan)
        ledger.applyMessageRestore(plan, branch)
        assertEquals("v1", Files.readString(file))
    }

    @Test
    fun `new branch retains a late capture owned by a retained message`() {
        val root = temporary.root.toPath()
        val file = root.resolve("retained.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.markMessage("main", "turn-2")
        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        val branch = ledger.forkForMessageRestore(plan)

        ledger.beginToolCall("late", "turn-1", "write", listOf(edit("retained.txt")), branchId = "main")
        Files.writeString(file, "after")
        ledger.completeToolCall("late", "turn-1", "main")

        val change = ledger.projectTurn(branch, "turn-1").single()
        assertEquals("retained.txt", change.path)
        assertEquals("after", change.afterText)
    }

    @Test
    fun `activating a forked branch does not erase its parent lineage`() {
        val root = temporary.root.toPath()
        val file = root.resolve("parent.txt")
        Files.writeString(file, "before")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("parent", "turn-1", "write", listOf(edit("parent.txt")))
        Files.writeString(file, "after")
        ledger.completeToolCall("parent", "turn-1", "main")
        ledger.markMessage("main", "turn-2")
        val branch = ledger.forkForMessageRestore(
            ledger.prepareMessageRestore("main", "turn-2", "turn-2"),
        )

        ledger.activateBranch(branch)

        assertEquals("after", ledger.projectTurn(branch, "turn-1").single().afterText)
    }

    @Test
    fun `relative and absolute spellings of one file form one reversible row`() {
        val root = temporary.root.toPath()
        val file = root.resolve("same.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("relative", "turn", "edit", listOf(edit("same.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("relative")
        ledger.beginToolCall("absolute", "turn", "edit", listOf(edit(file.toString())))
        Files.writeString(file, "v2")
        ledger.completeToolCall("absolute")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals(1, change.additions)
        assertEquals(1, change.deletions)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("v0", Files.readString(file))
    }

    @Test
    fun `creating and deleting empty files does not create a content card`() {
        val root = temporary.root.toPath()
        val added = root.resolve("added-empty.txt")
        val deleted = root.resolve("deleted-empty.txt")
        Files.writeString(deleted, "")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("add", "turn", "write", listOf(edit("added-empty.txt")))
        Files.writeString(added, "")
        ledger.completeToolCall("add")
        ledger.beginToolCall("delete", "turn", "delete", listOf(edit("deleted-empty.txt")))
        Files.delete(deleted)
        ledger.completeToolCall("delete")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertFalse(ledger.hasCommittedTurnEdits("main", "turn"))
        assertFalse(ledger.projectTurnView("main", "turn").ledgerBacked)
    }

    @Test
    fun `clearing a nonempty file and filling an empty file create reversible cards`() {
        val root = temporary.root.toPath()
        val cleared = root.resolve("cleared.txt")
        val filled = root.resolve("filled.txt")
        Files.writeString(cleared, "before")
        Files.writeString(filled, "")
        val ledger = ledger(root)

        ledger.markMessage("main", "clear")
        ledger.beginToolCall("clear", "clear", "write", listOf(edit("cleared.txt")))
        Files.writeString(cleared, "")
        ledger.completeToolCall("clear")
        ledger.markMessage("main", "fill")
        ledger.beginToolCall("fill", "fill", "write", listOf(edit("filled.txt")))
        Files.writeString(filled, "after")
        ledger.completeToolCall("fill")

        val clearedChange = ledger.projectTurn("main", "clear").single()
        assertEquals(0, clearedChange.additions)
        assertEquals(1, clearedChange.deletions)
        val filledChange = ledger.projectTurn("main", "fill").single()
        assertEquals(1, filledChange.additions)
        assertEquals(0, filledChange.deletions)
        assertTrue(ledger.hasCommittedTurnEdits("main", "clear"))
        assertTrue(ledger.hasCommittedTurnEdits("main", "fill"))
        assertTrue(ledger.projectTurnView("main", "clear").ledgerBacked)
        assertTrue(ledger.projectTurnView("main", "fill").ledgerBacked)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "clear", undo = true), undo = true)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "fill", undo = true), undo = true)
        assertEquals("before", Files.readString(cleared))
        assertEquals("", Files.readString(filled))
    }

    @Test
    fun `undo skips empty files that never appear on the change card`() {
        val root = temporary.root.toPath()
        val visible = root.resolve("visible.txt")
        val empty = root.resolve("empty.txt")
        Files.writeString(visible, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        ledger.beginToolCall("edit", "turn", "write", listOf(edit("visible.txt")))
        Files.writeString(visible, "v1")
        ledger.completeToolCall("edit")
        ledger.beginToolCall("add-empty", "turn", "write", listOf(edit("empty.txt")))
        Files.writeString(empty, "")
        ledger.completeToolCall("add-empty")

        assertEquals(1, ledger.projectTurn("main", "turn").size)
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked.isEmpty())
        assertEquals(listOf("visible.txt"), plan.actions.map { it.pathRaw })

        ledger.applyTurnRestore(plan, undo = true)
        assertEquals("v0", Files.readString(visible))
        assertTrue(Files.exists(empty))
    }

    @Test
    fun `binary file in a mixed turn stays out of the card and undo`() {
        val root = temporary.root.toPath()
        val text = root.resolve("visible.txt")
        val binary = root.resolve("image.bin")
        Files.writeString(text, "v0")
        val binaryBefore = byteArrayOf(0, 1, 2, 3)
        val binaryAfter = byteArrayOf(0, 9, 8, 7, 6)
        Files.write(binary, binaryBefore)
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        ledger.beginToolCall("edit", "turn", "write", listOf(edit("visible.txt")))
        Files.writeString(text, "v1")
        ledger.completeToolCall("edit")
        ledger.beginToolCall("binary", "turn", "write", listOf(edit("image.bin")))
        Files.write(binary, binaryAfter)
        ledger.completeToolCall("binary")

        assertEquals(listOf("visible.txt"), ledger.projectTurn("main", "turn").map { it.path })
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked.isEmpty())
        assertEquals(listOf("visible.txt"), plan.actions.map { it.pathRaw })

        ledger.applyTurnRestore(plan, undo = true)
        assertEquals("v0", Files.readString(text))
        assertArrayEquals(binaryAfter, Files.readAllBytes(binary))
    }

    @Test
    fun `discontinuous file in a mixed turn stays out of the card and undo`() {
        val root = temporary.root.toPath()
        val visible = root.resolve("visible.txt")
        val interrupted = root.resolve("interrupted.txt")
        Files.writeString(visible, "v0")
        Files.writeString(interrupted, "d0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        ledger.beginToolCall("edit", "turn", "write", listOf(edit("visible.txt")))
        Files.writeString(visible, "v1")
        ledger.completeToolCall("edit")
        ledger.beginToolCall("first", "turn", "write", listOf(edit("interrupted.txt")))
        Files.writeString(interrupted, "d1")
        ledger.completeToolCall("first")
        Files.writeString(interrupted, "manual")
        ledger.beginToolCall("second", "turn", "write", listOf(edit("interrupted.txt")))
        Files.writeString(interrupted, "d2")
        ledger.completeToolCall("second")

        assertEquals(listOf("visible.txt"), ledger.projectTurn("main", "turn").map { it.path })
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked.isEmpty())
        assertEquals(listOf("visible.txt"), plan.actions.map { it.pathRaw })

        ledger.applyTurnRestore(plan, undo = true)
        assertEquals("v0", Files.readString(visible))
        assertEquals("d2", Files.readString(interrupted))
    }

    @Test
    fun `external write between turns does not suppress the next card or undo`() {
        val root = temporary.root.toPath()
        val interrupted = root.resolve("a.txt")
        val continuous = root.resolve("b.txt")
        Files.writeString(interrupted, "a0")
        Files.writeString(continuous, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("first-a", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(interrupted, "a1")
        ledger.completeToolCall("first-a")
        ledger.beginToolCall("first-b", "turn-1", "edit", listOf(edit("b.txt")))
        Files.writeString(continuous, "b1")
        ledger.completeToolCall("first-b")

        Files.writeString(interrupted, "external")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("second-a", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(interrupted, "a2")
        ledger.completeToolCall("second-a")
        ledger.beginToolCall("second-b", "turn-2", "edit", listOf(edit("b.txt")))
        Files.writeString(continuous, "b2")
        ledger.completeToolCall("second-b")

        val projectionStore = FileLedgerStore(root.resolve("ledger"), 1024, 4096)
        val mutations = projectionStore.readEvents().mapNotNull { it.mutation }
        val projection = TurnChangeProjection(projectionStore, root)
        val groups = projection.groups(mutations, "turn-2")
        assertEquals(setOf("a.txt", "b.txt"), groups.map { it.pathRaw }.toSet())
        val interruptedGroup = groups.single { it.pathRaw == "a.txt" }
        assertEquals(1, interruptedGroup.mutations.size)
        assertTrue(interruptedGroup.continuous)
        assertTrue(projectionStore.readVersion(interruptedGroup.mutations.single().beforeVersionId).exists)
        assertTrue(projectionStore.readVersion(interruptedGroup.mutations.single().afterVersionId).exists)
        assertTrue(projection.isCardEligible(interruptedGroup))
        val changes = ledger.projectTurn("main", "turn-2")
        assertEquals(listOf("a.txt", "b.txt"), changes.map { it.path })
        val interruptedChange = changes.single { it.path == "a.txt" }
        assertEquals("external", interruptedChange.beforeText)
        assertEquals("a2", interruptedChange.afterText)
        val plan = ledger.prepareTurnRestore("main", "turn-2", undo = true)
        assertTrue(plan.blocked.isEmpty())
        assertEquals(listOf("a.txt", "b.txt"), plan.actions.map { it.pathRaw })
        ledger.applyTurnRestore(plan, undo = true)
        assertEquals("external", Files.readString(interrupted))
        assertEquals("b1", Files.readString(continuous))
    }

    @Test
    fun `settling does not absorb a created file deleted before turn settlement`() {
        val root = temporary.root.toPath()
        val file = root.resolve("new.txt")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("create", "turn", "write", listOf(edit("new.txt")))
        Files.writeString(file, "created")
        ledger.completeToolCall("create")
        Files.delete(file)

        ledger.settleTurn("main", "turn")

        assertEquals("created", ledger.projectTurn("main", "turn").single().afterText)
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.actions.isEmpty())
        assertTrue(plan.blocked.isEmpty())
        assertFalse(Files.exists(file))
    }

    @Test
    fun `settling does not absorb an edited file deleted before turn settlement`() {
        val root = temporary.root.toPath()
        val file = root.resolve("notes.txt")
        Files.writeString(file, "one\r\ntwo\r\n")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("edit", "turn", "edit", listOf(edit("notes.txt")))
        Files.writeString(file, "changed")
        ledger.completeToolCall("edit")
        Files.delete(file)

        ledger.settleTurn("main", "turn")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("notes.txt", change.path)
        assertEquals("changed", change.afterText)
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.actions.isEmpty())
        assertTrue(plan.blocked["notes.txt"] is LedgerRestoreBlock.Conflict)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `settlement does not absorb an external write during streaming`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("edit", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("edit")

        Files.writeString(file, "manual")
        ledger.settleTurn("main", "turn")

        assertEquals("v1", ledger.projectTurn("main", "turn").single().afterText)
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked["a.txt"] is LedgerRestoreBlock.Conflict)
        assertEquals("manual", Files.readString(file))
    }

    @Test
    fun `settling an unrecorded shell turn does not create a card`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        Files.writeString(file, "shell")

        ledger.settleTurn("main", "turn")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertFalse(ledger.hasCommittedTurnEdits("main", "turn"))
        assertTrue(ledger.prepareTurnRestore("main", "turn", undo = true).actions.isEmpty())
        assertEquals("shell", Files.readString(file))
    }

    @Test
    fun `retention keeps histories with an unresolved capture wait`() {
        val base = temporary.newFolder("wait-retention").toPath()
        val session = base.resolve("session")
        FileLedgerStore(session, 1024, 4096).append(
            LedgerEvent(type = "capture-wait", sequence = 1, callId = "call", turnId = "turn"),
        )
        val expired = FileTime.fromMillis(1_000L)
        Files.walk(session).use { paths -> paths.forEach { Files.setLastModifiedTime(it, expired) } }

        FileLedgerMaintenance.cleanup(
            root = base,
            activeSessionIds = emptySet(),
            limits = FileLedgerLimits(retentionMillis = 1_000L),
            now = 10_000L,
        )

        assertTrue(Files.isDirectory(session))
    }

    @Test
    fun `retention removes histories whose capture wait is resolved`() {
        val base = temporary.newFolder("resolved-wait-retention").toPath()
        val session = base.resolve("session")
        val store = FileLedgerStore(session, 1024, 4096)
        store.append(LedgerEvent(type = "capture-wait", sequence = 1, callId = "call", turnId = "turn"))
        store.append(LedgerEvent(type = "capture-done", sequence = 2, callId = "call", turnId = "turn"))
        val expired = FileTime.fromMillis(1_000L)
        Files.walk(session).use { paths -> paths.forEach { Files.setLastModifiedTime(it, expired) } }

        FileLedgerMaintenance.cleanup(
            root = base,
            activeSessionIds = emptySet(),
            limits = FileLedgerLimits(retentionMillis = 1_000L),
            now = 10_000L,
        )

        assertFalse(Files.exists(session))
    }

    @Test
    fun `slow capture reconciliation does not hold the ledger lock`() {
        val root = temporary.root.toPath()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ledger = FileChangeLedger.forDirectory(
            root.resolve("ledger"),
            "session",
            root,
            BlockingCommittedSource(entered, release),
        )
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("later.txt")))

        val reconciler = Thread { ledger.reconcilePendingCaptures() }.apply { start() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val bound = CountDownLatch(1)
        val binder = Thread {
            ledger.bindTurn("other-call", "turn-2", captureAdapter = null)
            bound.countDown()
        }.apply { start() }
        try {
            assertTrue("bindTurn must not wait for remote reconciliation", bound.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            reconciler.join(5_000)
            binder.join(5_000)
        }
    }

    @Test
    fun `ledger store cache reloads external journal changes`() {
        val root = temporary.root.toPath()
        val directory = root.resolve("cached-ledger")
        val store = FileLedgerStore(directory, 1024, 4096)
        store.append(LedgerEvent(type = "message", sequence = 1, messageId = "m0"))
        assertEquals(1, store.readEvents().size)
        repeat(219) { index ->
            store.append(
                LedgerEvent(type = "message", sequence = index + 2L, messageId = "m${index + 1}"),
            )
        }
        assertEquals(220, store.readEvents().size)
        assertEquals(220L, store.maxSequence())

        FileLedgerStore(directory, 1024, 4096).append(
            LedgerEvent(type = "message", sequence = 221, messageId = "external"),
        )
        assertEquals(221, store.readEvents().size)
        assertEquals(221L, store.maxSequence())
    }

    @Test
    fun `released ledger caches rebuild from disk without duplicate sequence`() {
        val directory = temporary.root.toPath().resolve("released-ledger")
        val store = FileLedgerStore(directory, 1024, 4096)
        store.append(LedgerEvent(type = "message", sequence = 1, messageId = "before-release"))
        assertEquals(1, store.readEvents().size)

        store.releaseMemory()

        assertEquals("before-release", store.readEvents().single().messageId)
        assertEquals(1L, store.maxSequence())
        store.append(LedgerEvent(type = "message", sequence = 2, messageId = "after-release"))
        assertEquals(listOf("before-release", "after-release"), store.readEvents().map { it.messageId })
        assertEquals(2L, store.maxSequence())
    }

    @Test
    fun `remote versions persist locally and require only one remote read`() {
        val directory = temporary.root.toPath().resolve("remote-ledger")
        val bytes = "remote".toByteArray()
        val versionId = sha256(bytes)
        var reads = 0
        val store = FileLedgerStore(directory, 1024, 4096) {
            reads++
            bytes
        }

        assertArrayEquals(bytes, store.readVersion(versionId).bytes)
        assertArrayEquals(bytes, store.readVersion(versionId).bytes)
        assertEquals(1, reads)
        assertArrayEquals(bytes, Files.readAllBytes(directory.resolve("versions/$versionId")))
    }

    @Test
    fun `ledger quota follows external version directory changes`() {
        val directory = temporary.root.toPath().resolve("external-ledger-quota")
        val store = FileLedgerStore(directory, 1024, 25)
        assertTrue(store.storeVersion(ByteArray(25) { 'a'.code.toByte() }) != null)

        val versions = directory.resolve("versions")
        val original = directory.resolve("original-versions")
        Files.move(versions, original)
        Files.createDirectory(versions)
        assertTrue(store.storeVersion(ByteArray(15) { 'c'.code.toByte() }) != null)
    }

    @Test
    fun `releasing memory clears remote version read failures`() {
        val directory = temporary.root.toPath().resolve("remote-failure-ledger")
        val bytes = "remote".toByteArray()
        val versionId = sha256(bytes)
        val store = FileLedgerStore(directory, 1024, 0) { bytes }

        assertEquals(
            FileLedgerNoticeReason.SESSION_QUOTA,
            store.readVersion(versionId).unavailableReason,
        )
        store.releaseMemory()

        assertNull(store.readVersionLocal(versionId).unavailableReason)
    }

    @Test
    fun `change card debug logging is disabled by default and explicitly switchable`() {
        val previous = System.getProperty("deveco.changeCard.debug")
        try {
            System.clearProperty("deveco.changeCard.debug")
            assertFalse(ChangeCardLog.enabled())
            System.setProperty("deveco.changeCard.debug", "true")
            assertTrue(ChangeCardLog.enabled())
        } finally {
            if (previous == null) {
                System.clearProperty("deveco.changeCard.debug")
            } else {
                System.setProperty("deveco.changeCard.debug", previous)
            }
        }
    }

    private fun ledger(root: Path): FileChangeLedger =
        FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root)

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun mutation(turnId: String, sequence: Long, path: String, before: String, after: String) =
        FileMutationRecord(
            mutationId = "mutation-$sequence",
            transactionId = "transaction-$sequence",
            sessionId = "session",
            branchId = "main",
            messageId = "assistant-$turnId",
            turnId = turnId,
            callId = "call-$sequence",
            sequence = sequence,
            pathRaw = path,
            operation = FileCaptureOperation.UPDATE,
            beforeVersionId = before,
            afterVersionId = after,
            captureAdapter = "write",
            state = FileMutationState.COMMITTED,
        )

    private fun edit(path: String) = ToolEditTracker.FileEdit(path, 0, 0)

    private class BlockingCommittedSource(private val entered: CountDownLatch, private val release: CountDownLatch) :
        FileCaptureSource {
        override fun protocol(): FileCaptureProtocol = FileCaptureProtocol.fromCapabilities(1, false)

        override fun find(sessionId: String, callId: String): ExternalFileCapture? = null

        override fun all(sessionId: String): List<ExternalFileCapture> {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            return emptyList()
        }

        override fun readVersion(sessionId: String, versionId: String): ByteArray? = null

        override fun incomplete(sessionId: String): List<FileLedgerNotice> = emptyList()
    }
}
