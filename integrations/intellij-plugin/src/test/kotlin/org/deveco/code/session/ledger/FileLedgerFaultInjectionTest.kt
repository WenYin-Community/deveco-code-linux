package org.deveco.code.session.ledger

import org.deveco.code.session.tool.ToolEditTracker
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class FileLedgerFaultInjectionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `undo compensates the first file when the second write fails`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "a0")
        Files.writeString(second, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt"), edit("b.txt")))
        Files.writeString(first, "a1")
        Files.writeString(second, "b1")
        ledger.completeToolCall("call")

        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertEquals(2, plan.actions.size)
        val secondBefore = store(root).readEvents().mapNotNull { it.mutation }
            .single { it.pathRaw == "b.txt" }.beforeVersionId
        Files.delete(root.resolve("ledger/versions").resolve(secondBefore))

        val failure = runCatching { ledger.applyTurnRestore(plan, undo = true) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertFalse(failure is LedgerCompensationException)
        assertEquals("a1", Files.readString(first))
        assertEquals("b1", Files.readString(second))
        assertNull(ledger.isTurnUndone("main", "turn"))
        val events = store(root).readEvents()
        val pending = events.single { it.type == "pending" && it.role == FileMutationRole.UNDO }
        val compensated = events.mapNotNull { it.mutation }
            .filter { it.transactionId == pending.transactionId }
        assertEquals(setOf("a.txt", "b.txt"), compensated.map { it.pathRaw }.toSet())
        assertTrue(compensated.all { it.state == FileMutationState.COMPENSATED })
        assertTrue(ledger.inspectIncomplete().isEmpty())
        assertTrue(ledger(root).inspectIncomplete().isEmpty())
        assertEquals("a1", Files.readString(first))
        assertEquals("b1", Files.readString(second))
    }

    @Test
    fun `failed compensation is reported and pending restore stays visible after restart`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "a0")
        Files.writeString(second, "b0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt"), edit("b.txt")))
        Files.writeString(first, "a1")
        Files.writeString(second, "b1")
        ledger.completeToolCall("call")
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        val secondBefore = store(root).readEvents().mapNotNull { it.mutation }
            .single { it.pathRaw == "b.txt" }.beforeVersionId
        Files.delete(root.resolve("ledger/versions").resolve(secondBefore))

        var phase = 0
        val failure = runCatching {
            ledger.applyTurnRestore(plan, undo = true) { write ->
                phase += 1
                if (phase == 2) Files.writeString(first, "external")
                write()
            }
        }.exceptionOrNull()

        assertTrue(failure is LedgerCompensationException)
        assertEquals(listOf("a.txt"), (failure as LedgerCompensationException).paths)
        assertEquals("external", Files.readString(first))
        assertEquals("b1", Files.readString(second))
        assertNull(ledger.isTurnUndone("main", "turn"))
        val events = store(root).readEvents()
        val pending = events.single { it.type == "pending" && it.role == FileMutationRole.UNDO }
        assertTrue(events.none { it.mutation?.transactionId == pending.transactionId })

        val reopened = ledger(root)
        val notices = reopened.inspectIncomplete().filter { it.pathRaw == "a.txt" || it.pathRaw == "b.txt" }
        assertEquals(setOf("a.txt", "b.txt"), notices.map { it.pathRaw }.toSet())
        assertTrue(notices.all { it.reason == FileLedgerNoticeReason.CAPTURE_INCOMPLETE })
        assertEquals("external", Files.readString(first))
        assertEquals("b1", Files.readString(second))
        assertNull(reopened.isTurnUndone("main", "turn"))
    }

    @Test
    fun `rolled back message restore returns files and branch to the parent state`() {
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
        assertEquals(sha256("v1"), plan.actions.single().targetVersionId)
        val parent = ledger.activeBranchId()
        val branch = ledger.forkForMessageRestore(plan)
        ledger.markMessage(branch, "new-turn")
        val receipt = ledger.applyMessageRestore(plan, branch)
        assertEquals("v1", Files.readString(file))
        assertEquals(branch, ledger.activeBranchId())

        assertTrue(ledger.rollback(receipt))
        ledger.activateBranch(parent)

        assertEquals("v2", Files.readString(file))
        assertEquals(parent, ledger.activeBranchId())
        assertEquals("v2", ledger.projectTurn(parent, "turn-2").single().afterText)
        assertTrue(ledger.projectTurn(branch, "new-turn").isEmpty())
        val reopened = ledger(root)
        assertEquals(parent, reopened.activeBranchId())
        assertEquals("v2", Files.readString(file))
        assertEquals("v2", reopened.projectTurn(parent, "turn-2").single().afterText)
    }

    @Test
    fun `session quota exhaustion keeps the edit on disk without a card and recovers after limits relax`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val previousQuota = System.getProperty("deveco.fileLedger.sessionQuotaBytes")
        try {
            System.setProperty("deveco.fileLedger.sessionQuotaBytes", "10")
            val ledger = ledger(root)
            ledger.markMessage("main", "turn")
            ledger.beginToolCall("call", "turn", "write", listOf(edit("a.txt")))
            Files.writeString(file, "after-quota")
            val notices = ledger.completeToolCall("call", "turn", "main")

            assertEquals(
                listOf(FileLedgerNotice("a.txt", FileLedgerNoticeReason.SESSION_QUOTA)),
                notices,
            )
            assertEquals("after-quota", Files.readString(file))
            assertTrue(ledger.projectTurn("main", "turn").isEmpty())
            assertFalse(ledger.hasCommittedTurnEdits("main", "turn"))
            assertNull(ledger.isTurnUndone("main", "turn"))
            assertTrue(
                store(root).readEvents().none { it.mutation?.state == FileMutationState.COMMITTED },
            )
            PathMutationLocks.withLocks(listOf(file)) { }

            if (previousQuota == null) {
                System.clearProperty("deveco.fileLedger.sessionQuotaBytes")
            } else {
                System.setProperty("deveco.fileLedger.sessionQuotaBytes", previousQuota)
            }
            val recovered = ledger(root)
            recovered.markMessage("main", "turn-2")
            recovered.beginToolCall("call-2", "turn-2", "write", listOf(edit("a.txt")))
            Files.writeString(file, "recovered")
            assertTrue(recovered.completeToolCall("call-2", "turn-2", "main").isEmpty())

            val change = recovered.projectTurn("main", "turn-2").single()
            assertEquals("after-quota", change.beforeText)
            assertEquals("recovered", change.afterText)
            recovered.applyTurnRestore(recovered.prepareTurnRestore("main", "turn-2", undo = true), undo = true)
            assertEquals("after-quota", Files.readString(file))
        } finally {
            if (previousQuota == null) {
                System.clearProperty("deveco.fileLedger.sessionQuotaBytes")
            } else {
                System.setProperty("deveco.fileLedger.sessionQuotaBytes", previousQuota)
            }
        }
    }

    @Test
    fun `unwritable ledger directory reports an io failure without a card`() {
        val root = temporary.root.toPath()
        val occupied = root.resolve("occupied")
        Files.writeString(occupied, "not a directory")
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val broken = FileChangeLedger.forDirectory(occupied.resolve("ledger"), "session", root)

        val beginNotices = broken.beginToolCall("call", "turn", "write", listOf(edit("a.txt")))
        assertTrue(beginNotices.any { it.pathRaw == "a.txt" && it.reason == FileLedgerNoticeReason.IO_FAILURE })
        Files.writeString(file, "after")
        val notices = broken.completeToolCall("call", "turn", "main")

        assertTrue(notices.any { it.pathRaw == "a.txt" && it.reason == FileLedgerNoticeReason.IO_FAILURE })
        assertEquals("after", Files.readString(file))
        assertTrue(broken.projectTurn("main", "turn").isEmpty())
        assertFalse(broken.hasCommittedTurnEdits("main", "turn"))
        PathMutationLocks.withLocks(listOf(file)) { }

        val healthy = ledger(root)
        healthy.markMessage("main", "turn-2")
        healthy.beginToolCall("call-2", "turn-2", "write", listOf(edit("a.txt")))
        Files.writeString(file, "after-recovered")
        assertTrue(healthy.completeToolCall("call-2", "turn-2", "main").isEmpty())
        val change = healthy.projectTurn("main", "turn-2").single()
        assertEquals("after", change.beforeText)
        assertEquals("after-recovered", change.afterText)
    }

    @Test
    fun `file size and session quota boundaries follow configuration without partial mutations`() {
        val root = temporary.root.toPath()
        val storeDir = root.resolve("limit-store")
        val limited = FileLedgerStore(storeDir, maxFileBytes = 10, sessionQuotaBytes = 25)
        val exact = root.resolve("exact.txt")
        Files.write(exact, ByteArray(10) { 'a'.code.toByte() })
        val equalLimit = limited.snapshotResult(exact)
        assertTrue(equalLimit is FileSnapshotResult.Ready)
        val oversized = root.resolve("oversized.txt")
        Files.write(oversized, ByteArray(11) { 'b'.code.toByte() })
        assertEquals(
            FileSnapshotResult.Failed(FileLedgerNoticeReason.FILE_TOO_LARGE),
            limited.snapshotResult(oversized),
        )

        val quotaDir = root.resolve("quota-store")
        val quota = FileLedgerStore(quotaDir, maxFileBytes = 100, sessionQuotaBytes = 25)
        val first = root.resolve("first.bin")
        val second = root.resolve("second.bin")
        val third = root.resolve("third.bin")
        Files.write(first, ByteArray(10) { 'x'.code.toByte() })
        Files.write(second, ByteArray(15) { 'y'.code.toByte() })
        Files.write(third, ByteArray(1) { 'z'.code.toByte() })
        assertTrue(quota.snapshotResult(first) is FileSnapshotResult.Ready)
        assertTrue(quota.snapshotResult(second) is FileSnapshotResult.Ready)
        assertTrue(quota.snapshotResult(first) is FileSnapshotResult.Ready)
        assertEquals(
            FileSnapshotResult.Failed(FileLedgerNoticeReason.SESSION_QUOTA),
            quota.snapshotResult(third),
        )

        val previousMax = System.getProperty("deveco.fileLedger.maxFileBytes")
        try {
            System.setProperty("deveco.fileLedger.maxFileBytes", "10")
            val ledger = ledger(root)
            ledger.markMessage("main", "turn")
            val ok = root.resolve("ok.txt")
            val big = root.resolve("big.txt")
            Files.writeString(ok, "ok")
            Files.writeString(big, "1234")
            ledger.beginToolCall("mixed", "turn", "write", listOf(edit("ok.txt"), edit("big.txt")))
            Files.writeString(ok, "okay!")
            Files.writeString(big, "12345678901")
            val notices = ledger.completeToolCall("mixed", "turn", "main")

            assertEquals(
                listOf(FileLedgerNotice("big.txt", FileLedgerNoticeReason.FILE_TOO_LARGE)),
                notices,
            )
            assertEquals(setOf("ok.txt"), ledger.projectTurn("main", "turn").map { it.path }.toSet())
            val bigMutations = store(root).readEvents().mapNotNull { it.mutation }
                .filter { it.pathRaw == "big.txt" }
            assertTrue(bigMutations.none { it.state == FileMutationState.COMMITTED })
            assertEquals(
                setOf("ok.txt"),
                ledger.prepareTurnRestore("main", "turn", undo = true).actions.map { it.pathRaw }.toSet(),
            )
            ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
            assertEquals("ok", Files.readString(ok))
            assertEquals("12345678901", Files.readString(big))
        } finally {
            if (previousMax == null) {
                System.clearProperty("deveco.fileLedger.maxFileBytes")
            } else {
                System.setProperty("deveco.fileLedger.maxFileBytes", previousMax)
            }
        }
    }

    @Test
    fun `retention boundary keeps active and exact cutoff histories and drops older ones`() {
        val base = temporary.newFolder("retention-boundary").toPath()
        val atBoundary = base.resolve("at-boundary")
        val older = base.resolve("older")
        val active = base.resolve("active")
        listOf(atBoundary, older, active).forEach { directory ->
            FileLedgerStore(directory, 1024, 4096)
                .append(LedgerEvent(type = "message", sequence = 1, messageId = "message"))
        }
        val activeStore = FileLedgerStore(active, 1024, 4096)
        val versionId = activeStore.storeVersion("payload".toByteArray())!!
        val cutoff = 9_000L
        setModified(atBoundary, cutoff)
        setModified(older, cutoff - 1)
        setModified(active, 1_000L)

        FileLedgerMaintenance.cleanup(
            root = base,
            activeSessionIds = setOf("active"),
            limits = FileLedgerLimits(maxFileBytes = 1024, sessionQuotaBytes = 4096, retentionMillis = 1_000L),
            now = 10_000L,
        )

        assertTrue(Files.isDirectory(atBoundary))
        assertFalse(Files.exists(older))
        assertTrue(Files.isDirectory(active))
        assertTrue(Files.exists(active.resolve("versions").resolve(versionId)))
    }

    @Test
    fun `two sessions editing one path keep separate attribution and block stale undo`() {
        val root = temporary.root.toPath()
        val file = root.resolve("shared.txt")
        Files.writeString(file, "v0")
        val first = FileChangeLedger.forDirectory(root.resolve("ledger-a"), "session-a", root)
        val second = FileChangeLedger.forDirectory(root.resolve("ledger-b"), "session-b", root)
        first.markMessage("main", "turn-a")
        second.markMessage("main", "turn-b")

        first.beginToolCall("call-a", "turn-a", "edit", listOf(edit("shared.txt")))
        Files.writeString(file, "v1")
        first.completeToolCall("call-a", "turn-a", "main")
        second.beginToolCall("call-b", "turn-b", "edit", listOf(edit("shared.txt")))
        Files.writeString(file, "v2")
        second.completeToolCall("call-b", "turn-b", "main")

        val changeA = first.projectTurn("main", "turn-a").single()
        assertEquals("v0", changeA.beforeText)
        assertEquals("v1", changeA.afterText)
        val changeB = second.projectTurn("main", "turn-b").single()
        assertEquals("v1", changeB.beforeText)
        assertEquals("v2", changeB.afterText)
        assertTrue(
            store(root, "ledger-a").readEvents().mapNotNull { it.mutation }
                .all { it.sessionId == "session-a" && it.callId == "call-a" },
        )
        assertTrue(
            store(root, "ledger-b").readEvents().mapNotNull { it.mutation }
                .all { it.sessionId == "session-b" && it.callId == "call-b" },
        )

        val stale = first.prepareTurnRestore("main", "turn-a", undo = true)
        assertTrue(stale.blocked["shared.txt"] is LedgerRestoreBlock.Conflict)
        assertTrue(stale.actions.isEmpty())
        assertTrue(
            runCatching {
                first.applyTurnRestore(stale, undo = true)
            }.exceptionOrNull() is LedgerRestoreConflict,
        )
        assertEquals("v2", Files.readString(file))

        second.applyTurnRestore(second.prepareTurnRestore("main", "turn-b", undo = true), undo = true)
        assertEquals("v1", Files.readString(file))
        val fresh = first.prepareTurnRestore("main", "turn-a", undo = true)
        assertTrue(fresh.blocked.isEmpty())
        first.applyTurnRestore(fresh, undo = true)
        assertEquals("v0", Files.readString(file))
    }

    @Test
    fun `non regular file paths are reported unsafe without storing content`() {
        val root = temporary.root.toPath()
        val directory = root.resolve("folder.txt")
        Files.createDirectories(directory)
        val ledger = ledger(root)
        ledger.markMessage("main", "turn")

        val beginNotices = ledger.beginToolCall("call", "turn", "edit", listOf(edit("folder.txt")))
        assertTrue(
            beginNotices.any { it.pathRaw == "folder.txt" && it.reason == FileLedgerNoticeReason.UNSAFE_PATH },
        )
        val notices = ledger.completeToolCall("call", "turn", "main")
        assertTrue(notices.any { it.reason == FileLedgerNoticeReason.UNSAFE_PATH })
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertTrue(store(root).readEvents().none { it.pending != null || it.mutation != null })
        assertTrue(Files.isDirectory(directory))
        val versions = root.resolve("ledger/versions")
        assertTrue(!Files.exists(versions) || Files.list(versions).use { it.findAny().isEmpty })
    }

    @Test
    fun `symbolic links are rejected as unsafe without reading or storing targets`() {
        val root = temporary.root.toPath()
        val target = root.resolve("target.txt")
        Files.writeString(target, "secret")
        val fileLink = root.resolve("link.txt")
        val linkCreated = runCatching { Files.createSymbolicLink(fileLink, target) }.isSuccess
        assumeTrue("symbolic links are unavailable in this environment", linkCreated)
        val realDirectory = root.resolve("real")
        Files.createDirectories(realDirectory)
        Files.writeString(realDirectory.resolve("inside.txt"), "inside")
        Files.createSymbolicLink(root.resolve("linked-dir"), realDirectory)

        val ledger = ledger(root)
        ledger.markMessage("main", "turn")
        val fileNotices = ledger.beginToolCall("files", "turn", "edit", listOf(edit("link.txt")))
        assertTrue(fileNotices.any { it.pathRaw == "link.txt" && it.reason == FileLedgerNoticeReason.UNSAFE_PATH })
        val directoryNotices = ledger.beginToolCall(
            "dirs",
            "turn",
            "edit",
            listOf(edit("linked-dir/inside.txt")),
        )
        assertTrue(
            directoryNotices.any {
                it.pathRaw == "linked-dir/inside.txt" && it.reason == FileLedgerNoticeReason.UNSAFE_PATH
            },
        )
        ledger.completeToolCall("files", "turn", "main")
        ledger.completeToolCall("dirs", "turn", "main")

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        assertEquals("secret", Files.readString(target))
        assertEquals("inside", Files.readString(realDirectory.resolve("inside.txt")))
        val versions = root.resolve("ledger/versions")
        assertTrue(!Files.exists(versions) || Files.list(versions).use { it.findAny().isEmpty })
    }

    @Test
    fun `enabled execution capture waits for the receipt instead of trusting the client snapshot`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val source = FakeCaptureSource()
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "write", listOf(edit("a.txt")))
        Files.writeString(file, "v1")

        val notices = ledger.completeToolCall("call", "turn", "main")

        assertTrue(notices.any { it.reason == FileLedgerNoticeReason.CAPTURE_INCOMPLETE })
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        val waiting = store(root).readEvents()
        assertTrue(waiting.any { it.type == "capture-wait" && it.callId == "call" })
        assertTrue(waiting.none { it.mutation?.state == FileMutationState.COMMITTED })

        Files.writeString(file, "v2-external")
        val beforeId = sha256("v0")
        val afterId = sha256("v1")
        source.versions[beforeId] = "v0".toByteArray()
        source.versions[afterId] = "v1".toByteArray()
        source.committedReceipts = listOf(capture("call", "a.txt", beforeId, afterId))
        ledger.reconcilePendingCaptures("turn")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("v0", change.beforeText)
        assertEquals("v1", change.afterText)
        assertEquals("v2-external", Files.readString(file))
        val plan = ledger.prepareTurnRestore("main", "turn", undo = true)
        assertTrue(plan.blocked["a.txt"] is LedgerRestoreBlock.Conflict)
        assertTrue(plan.actions.isEmpty())
        assertEquals("v2-external", Files.readString(file))
    }

    @Test
    fun `blocked remote capture reads do not hold the ledger lock`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val source = FakeCaptureSource()
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "write", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        val beforeId = sha256("v0")
        val afterId = sha256("v1")
        source.versions[beforeId] = "v0".toByteArray()
        source.versions[afterId] = "v1".toByteArray()
        source.committedReceipts = listOf(capture("call", "a.txt", beforeId, afterId))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        source.onReadVersion = {
            entered.countDown()
            release.await()
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val completion = executor.submit<List<FileLedgerNotice>> {
                ledger.completeToolCall("call", "turn", "main")
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val branch = executor.submit<String> { ledger.activeBranchId() }
            assertEquals("main", branch.get(2, TimeUnit.SECONDS))
            release.countDown()
            completion.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `editing a middle message removes its suffix and preserves earlier paths`() {
        val root = temporary.root.toPath()
        val shared = root.resolve("shared.txt")
        val firstOnly = root.resolve("first.txt")
        val secondOnly = root.resolve("second.txt")
        val thirdOnly = root.resolve("third.txt")
        Files.writeString(shared, "s0")
        Files.writeString(firstOnly, "f0")
        Files.writeString(thirdOnly, "t0")
        val ledger = ledger(root)

        ledger.markMessage("main", "m1")
        ledger.beginToolCall("m1-call", "m1", "edit", listOf(edit("shared.txt"), edit("first.txt")))
        Files.writeString(shared, "s1")
        Files.writeString(firstOnly, "f1")
        ledger.completeToolCall("m1-call", "m1", "main")

        ledger.markMessage("main", "m2")
        ledger.beginToolCall(
            "m2-call",
            "m2",
            "edit",
            listOf(edit("shared.txt"), edit("second.txt")),
        )
        Files.writeString(shared, "s2")
        Files.writeString(secondOnly, "x2")
        ledger.completeToolCall("m2-call", "m2", "main")

        ledger.markMessage("main", "m3")
        ledger.beginToolCall("m3-call", "m3", "edit", listOf(edit("shared.txt"), edit("third.txt")))
        Files.writeString(shared, "s3")
        Files.writeString(thirdOnly, "t3")
        ledger.completeToolCall("m3-call", "m3", "main")

        val plan = ledger.prepareMessageRestore("main", "m2", "m2")

        assertEquals(setOf("m2", "m3"), plan.excludedTurnIds)
        assertEquals(
            setOf("shared.txt", "second.txt", "third.txt"),
            plan.actions.map { it.pathRaw }.toSet(),
        )
        assertEquals(
            MISSING_FILE_VERSION,
            plan.actions.single { it.pathRaw == "second.txt" }.targetVersionId,
        )
        val branch = ledger.forkForMessageRestore(plan)
        ledger.activateBranch(branch)
        ledger.applyMessageRestore(plan, branch)

        assertEquals("s1", Files.readString(shared))
        assertEquals("f1", Files.readString(firstOnly))
        assertFalse(Files.exists(secondOnly))
        assertEquals("t0", Files.readString(thirdOnly))
        assertEquals(
            "s1",
            ledger.projectTurn(branch, "m1").single { it.path == "shared.txt" }.afterText,
        )
        assertTrue(ledger.projectTurn(branch, "m2").isEmpty())
        assertTrue(ledger.projectTurn(branch, "m3").isEmpty())
        assertEquals("s2", ledger.projectTurn("main", "m2").single { it.path == "shared.txt" }.afterText)
        assertEquals("s3", ledger.projectTurn("main", "m3").single { it.path == "shared.txt" }.afterText)

        val reopened = ledger(root)
        assertEquals(branch, reopened.activeBranchId())
        assertEquals("s1", Files.readString(shared))
    }

    @Test
    fun `explicit undo and redo remain part of an earlier message restore plan`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "earlier")
        ledger.markMessage("main", "change")
        ledger.beginToolCall("change-call", "change", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("change-call", "change", "main")

        val undo = ledger.prepareTurnRestore("main", "change", undo = true)
        ledger.applyTurnRestore(undo, undo = true)
        assertEquals("v0", Files.readString(file))

        val afterUndo = ledger.prepareMessageRestore("main", "earlier", "earlier")
        assertTrue(afterUndo.actions.isEmpty())
        assertEquals("v0", Files.readString(file))

        val redo = ledger.prepareTurnRestore("main", "change", undo = false)
        ledger.applyTurnRestore(redo, undo = false)
        assertEquals("v1", Files.readString(file))

        val afterRedo = ledger.prepareMessageRestore("main", "earlier", "earlier")
        val action = afterRedo.actions.single()
        assertEquals("a.txt", action.pathRaw)
        assertEquals(sha256("v1"), action.expectedVersionId)
        assertEquals(sha256("v0"), action.targetVersionId)
        val branch = ledger.forkForMessageRestore(afterRedo)
        ledger.activateBranch(branch)
        ledger.applyMessageRestore(afterRedo, branch)
        assertEquals("v0", Files.readString(file))
        assertTrue(
            store(root).readEvents().mapNotNull { it.mutation }.any {
                it.role == FileMutationRole.UNDO
            },
        )
        assertTrue(
            store(root).readEvents().mapNotNull { it.mutation }.any {
                it.role == FileMutationRole.REDO
            },
        )
    }

    @Test
    fun `switching active branches preserves parent lineage and isolated projections after reopen`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "v0")
        val ledger = ledger(root)
        ledger.markMessage("main", "turn-1")
        ledger.beginToolCall("one", "turn-1", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v1")
        ledger.completeToolCall("one", "turn-1", "main")
        ledger.markMessage("main", "turn-2")
        ledger.beginToolCall("two", "turn-2", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "v2")
        ledger.completeToolCall("two", "turn-2", "main")

        val plan = ledger.prepareMessageRestore("main", "turn-2", "turn-2")
        val branch = ledger.forkForMessageRestore(plan)
        ledger.activateBranch(branch)
        ledger.applyMessageRestore(plan, branch)
        ledger.markMessage(branch, "branch-turn")
        ledger.beginToolCall(
            "branch-call",
            "branch-turn",
            "edit",
            listOf(edit("a.txt")),
            branchId = branch,
        )
        Files.writeString(file, "vb")
        ledger.completeToolCall("branch-call", "branch-turn", branch)

        ledger.activateBranch("main")
        assertEquals("main", ledger.activeBranchId())
        assertEquals("v2", ledger.projectTurn("main", "turn-2").single().afterText)
        assertTrue(ledger.projectTurn("main", "branch-turn").isEmpty())
        ledger.activateBranch(branch)
        assertEquals(branch, ledger.activeBranchId())

        val reopened = ledger(root)
        assertEquals(branch, reopened.activeBranchId())
        val branchEvent = store(root).readEvents().single {
            it.type == "branch" && it.branchId == branch
        }
        assertEquals("main", branchEvent.parentBranchId)
        assertEquals(plan.forkSequence, branchEvent.forkSequence)
        assertEquals(setOf("turn-2"), branchEvent.excludedTurnIds)
        assertEquals("v1", reopened.projectTurn(branch, "turn-1").single().afterText)
        assertTrue(reopened.projectTurn(branch, "turn-2").isEmpty())
        assertEquals("vb", reopened.projectTurn(branch, "branch-turn").single().afterText)
        assertEquals("v2", reopened.projectTurn("main", "turn-2").single().afterText)
        assertTrue(reopened.projectTurn("main", "branch-turn").isEmpty())

        val undo = reopened.prepareTurnRestore(branch, "branch-turn", undo = true)
        assertTrue(undo.blocked.isEmpty())
        assertEquals(1, undo.actions.size)
        reopened.applyTurnRestore(undo, undo = true)
        assertEquals("v1", Files.readString(file))
        assertEquals("v2", reopened.projectTurn("main", "turn-2").single().afterText)
        assertTrue(reopened.projectTurn("main", "branch-turn").isEmpty())
        assertEquals(true, reopened.isTurnUndone(branch, "branch-turn"))
    }

    private fun ledger(root: Path): FileChangeLedger =
        FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root)

    private fun store(root: Path, directory: String = "ledger"): FileLedgerStore =
        FileLedgerStore(root.resolve(directory), 2L * 1024 * 1024, 50L * 1024 * 1024)

    private fun edit(path: String) = ToolEditTracker.FileEdit(path, 0, 0)

    private fun setModified(directory: Path, millis: Long) {
        val time = FileTime.fromMillis(millis)
        Files.walk(directory).use { paths -> paths.forEach { Files.setLastModifiedTime(it, time) } }
    }

    private fun capture(callId: String, pathRaw: String, beforeId: String, afterId: String) = ExternalFileCapture(
        captureId = "capture-$callId",
        messageId = "message",
        callId = callId,
        adapter = "write",
        files = listOf(
            CaptureFileRecord(
                pathRaw = pathRaw,
                operation = "UPDATE",
                beforeVersionId = beforeId,
                afterVersionId = afterId,
            ),
        ),
        notices = emptyList(),
        committed = true,
    )

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private class FakeCaptureSource : FileCaptureSource {
        var protocolValue = FileCaptureProtocol(1, captureEnabled = true, known = true, reachable = true)
        var committedReceipts: List<ExternalFileCapture> = emptyList()
        val versions = HashMap<String, ByteArray>()
        var onReadVersion: (() -> Unit)? = null

        override fun protocol(): FileCaptureProtocol = protocolValue

        override fun find(sessionId: String, callId: String): ExternalFileCapture? =
            committedReceipts.lastOrNull { it.callId == callId }

        override fun all(sessionId: String): List<ExternalFileCapture> = committedReceipts

        override fun readVersion(sessionId: String, versionId: String): ByteArray? {
            onReadVersion?.invoke()
            return versions[versionId]
        }

        override fun incomplete(sessionId: String): List<FileLedgerNotice> = emptyList()
    }
}
