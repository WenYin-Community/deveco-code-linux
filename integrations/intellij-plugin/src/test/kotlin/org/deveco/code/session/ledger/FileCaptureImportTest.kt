package org.deveco.code.session.ledger

import org.deveco.code.session.tool.ToolEditTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal class FileCaptureImportTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `query failure keeps a durable wait and reconcile persists remote versions`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val source = FakeCaptureSource()
        source.findFailure = IOException("sidecar unavailable")
        source.protocolValue = FileCaptureProtocol(known = false, reachable = false)
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("call", "turn", "edit", listOf(edit("a.txt")))
        Files.writeString(file, "after")

        val notices = ledger.completeToolCall("call", "turn", "main")

        assertTrue(notices.any { it.reason == FileLedgerNoticeReason.CAPTURE_INCOMPLETE })
        val beforeImport = FileLedgerStore(root.resolve("ledger"), LIMIT, LIMIT).readEvents()
        assertTrue(beforeImport.none { it.mutation?.state == FileMutationState.COMMITTED })
        assertTrue(beforeImport.any { it.type == "capture-wait" && it.callId == "call" })

        val beforeId = sha256("before")
        val afterId = sha256("after")
        source.versions[beforeId] = "before".toByteArray()
        source.versions[afterId] = "after".toByteArray()
        source.findFailure = null
        source.protocolValue = FileCaptureProtocol(1, captureEnabled = true, known = true, reachable = true)
        source.committedReceipts = listOf(capture("call", "a.txt", beforeId, afterId, "UPDATE"))

        ledger.reconcilePendingCaptures("turn")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
        assertTrue(
            LedgerEventTopology.unresolvedCaptureWaits(store(root).readEvents()).none {
                it.callId == "call"
            },
        )
        val storedVersions = root.resolve("ledger/versions").resolve(afterId)
        assertTrue(Files.exists(storedVersions))

        source.versions.clear()
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("before", Files.readString(file))
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = false), undo = false)
        assertEquals("after", Files.readString(file))
        assertTrue(Files.exists(storedVersions))
    }

    @Test
    fun `one missing or corrupt version rejects the whole capture transaction`() {
        val root = temporary.root.toPath()
        val first = root.resolve("a.txt")
        val second = root.resolve("b.txt")
        Files.writeString(first, "before-a")
        Files.writeString(second, "before-b")
        val source = FakeCaptureSource()
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall(
            "call",
            "turn",
            "apply_patch",
            listOf(edit("a.txt"), edit("b.txt")),
        )
        Files.writeString(first, "after-a")
        Files.writeString(second, "after-b")
        val beforeA = sha256("before-a")
        val afterA = sha256("after-a")
        val beforeB = sha256("before-b")
        val afterB = sha256("after-b")
        source.versions[beforeA] = "before-a".toByteArray()
        source.versions[afterA] = "after-a".toByteArray()
        source.versions[beforeB] = "before-b".toByteArray()
        source.versions[afterB] = "corrupt-b".toByteArray()
        source.committedReceipts = listOf(
            capture(
                "call",
                listOf(
                    CaptureFileRecord(
                        pathRaw = "a.txt",
                        operation = "UPDATE",
                        beforeVersionId = beforeA,
                        afterVersionId = afterA,
                    ),
                    CaptureFileRecord(
                        pathRaw = "b.txt",
                        operation = "UPDATE",
                        beforeVersionId = beforeB,
                        afterVersionId = afterB,
                    ),
                ),
            ),
        )
        source.protocolValue = FileCaptureProtocol(1, captureEnabled = false, known = true, reachable = true)

        val notices = ledger.completeToolCall("call", "turn", "main")
        val rejected = store(root).readEvents()

        assertEquals(2, notices.count { it.reason == FileLedgerNoticeReason.CAPTURE_INCOMPLETE })
        assertTrue(rejected.none { it.mutation?.state == FileMutationState.COMMITTED })
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        ledger.reconcilePendingCaptures("turn")
        assertTrue(store(root).readEvents().none { it.mutation?.state == FileMutationState.COMMITTED })

        source.versions[afterB] = "after-b".toByteArray()
        ledger.reconcilePendingCaptures("turn")

        assertEquals(setOf("a.txt", "b.txt"), ledger.projectTurn("main", "turn").map { it.path }.toSet())
        val imported = store(root).readEvents()
            .mapNotNull { it.mutation }
            .filter { it.state == FileMutationState.COMMITTED }
        assertEquals(2, imported.size)
        assertEquals(1, imported.map { it.transactionId }.distinct().size)
        assertEquals(
            1L,
            imported.sortedBy { it.sequence }.zipWithNext().single().let { (a, b) ->
                b.sequence -
                    a.sequence
            },
        )
    }

    @Test
    fun `completed IDE MCP creation enters the card without a pending permission event`() {
        val root = temporary.root.toPath()
        val file = root.resolve("zym.md")
        val source = FakeCaptureSource()
        val afterId = sha256("111")
        source.versions[afterId] = "111".toByteArray()
        source.committedReceipts = listOf(
            capture("ide-call", "zym.md", MISSING_FILE_VERSION, afterId, "ADD", "ide_create_new_file"),
        )
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")

        Files.writeString(file, "111")
        val notices = ledger.completeToolCall("ide-call", "turn", "main")

        assertTrue(notices.isEmpty())
        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("zym.md", change.path)
        assertEquals(false, change.beforeExists)
        assertEquals("111", change.afterText)
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `disabled capture still imports existing receipts and persists their versions`() {
        val root = temporary.root.toPath()
        val file = root.resolve("legacy.txt")
        Files.writeString(file, "old-after")
        val source = FakeCaptureSource()
        val beforeId = sha256("old-before")
        val afterId = sha256("old-after")
        source.versions[beforeId] = "old-before".toByteArray()
        source.versions[afterId] = "old-after".toByteArray()
        source.protocolValue = FileCaptureProtocol(1, captureEnabled = false, known = true, reachable = true)
        source.committedReceipts = listOf(capture("old", "legacy.txt", beforeId, afterId, "UPDATE"))
        val ledger = ledger(root, source)

        ledger.completeToolCall("old", "turn", "main")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("old-before", change.beforeText)
        assertEquals("old-after", change.afterText)
        assertTrue(Files.exists(root.resolve("ledger/versions").resolve(beforeId)))
        assertTrue(Files.exists(root.resolve("ledger/versions").resolve(afterId)))
        source.versions.clear()
        val reopened = ledger(root, source)
        assertEquals("old-before", reopened.projectTurn("main", "turn").single().beforeText)
        reopened.applyTurnRestore(reopened.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("old-before", Files.readString(file))
    }

    @Test
    fun `a committed empty receipt closes a durable wait without fabricating a mutation`() {
        val root = temporary.root.toPath()
        val source = FakeCaptureSource()
        source.findFailure = IOException("sidecar unavailable")
        source.protocolValue = FileCaptureProtocol(known = false, reachable = false)
        val ledger = ledger(root, source)

        ledger.completeToolCall("empty", "turn", "main")
        assertTrue(LedgerEventTopology.unresolvedCaptureWaits(store(root).readEvents()).any { it.callId == "empty" })

        source.findFailure = null
        source.protocolValue = FileCaptureProtocol(1, captureEnabled = true, known = true, reachable = true)
        source.committedReceipts = listOf(capture("empty", emptyList()))
        ledger.reconcilePendingCaptures("turn")

        assertTrue(LedgerEventTopology.unresolvedCaptureWaits(store(root).readEvents()).none { it.callId == "empty" })
        assertTrue(store(root).readEvents().none { it.mutation?.state == FileMutationState.COMMITTED })
    }

    @Test
    fun `writing into an existing empty file imports the card and restores the empty before version`() {
        val root = temporary.root.toPath()
        val file = root.resolve("u.md")
        Files.writeString(file, "")
        val source = FakeCaptureSource()
        val emptyId = sha256("")
        val afterId = sha256("第一行\n第二行\n")
        source.versions[emptyId] = ByteArray(0)
        source.versions[afterId] = "第一行\n第二行\n".toByteArray()
        source.committedReceipts = listOf(capture("write-1", "u.md", emptyId, afterId, "UPDATE", "write"))
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        Files.writeString(file, "第一行\n第二行\n")

        val notices = ledger.completeToolCall("write-1", "turn", "main")

        assertTrue(notices.isEmpty())
        val change = ledger.projectTurn("main", "turn").single()
        assertEquals(2, change.additions)
        assertEquals(0, change.deletions)
        assertEquals(true, change.beforeExists)
        assertEquals("", change.beforeText)
        assertTrue(Files.exists(root.resolve("ledger/versions").resolve(emptyId)))

        source.versions.clear()
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = true), undo = true)
        assertEquals("", Files.readString(file))
        ledger.applyTurnRestore(ledger.prepareTurnRestore("main", "turn", undo = false), undo = false)
        assertEquals("第一行\n第二行\n", Files.readString(file))
    }

    @Test
    fun `old service keeps the snapshot fallback`() {
        val root = temporary.root.toPath()
        val oldFile = root.resolve("old.txt")
        Files.writeString(oldFile, "old-before")
        val source = FakeCaptureSource()
        source.protocolValue = FileCaptureProtocol(known = false, reachable = true)
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("old", "turn", "edit", listOf(edit("old.txt")))
        Files.writeString(oldFile, "old-after")
        ledger.completeToolCall("old", "turn", "main")

        assertEquals(setOf("old.txt"), ledger.projectTurn("main", "turn").map { it.path }.toSet())
        val events = store(root).readEvents()
        assertTrue(
            events.none { event ->
                val mutation = event.mutation ?: return@none false
                mutation.callId == "old" && mutation.state == FileMutationState.COMPENSATED
            },
        )
    }

    @Test
    fun `execution captured adapters wait for backend receipts before falling back`() {
        val root = temporary.root.toPath()
        val source = FakeCaptureSource()
        val ledger = ledger(root, source)
        ledger.markMessage("main", "turn")
        val adapters = listOf(
            "ide_create_new_file",
            "ide_replace_text_in_file",
            "shell",
        )

        adapters.forEachIndexed { index, adapter ->
            val path = "new-$index.txt"
            val callId = "call-$index"
            ledger.beginToolCall(callId, "turn", adapter, listOf(edit(path)))
            Files.writeString(root.resolve(path), "after")
            ledger.completeToolCall(callId, "turn", "main")
        }

        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
        val waits = store(root).readEvents().filter { it.type == "capture-wait" }
        assertEquals(adapters.indices.map { "call-$it" }.toSet(), waits.mapNotNull { it.callId }.toSet())
        assertTrue(store(root).readEvents().none { it.mutation?.state == FileMutationState.COMMITTED })
    }

    @Test
    fun `session quota records a terminal notice instead of leaving capture incomplete`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before0")
        val source = FakeCaptureSource()
        source.versions[sha256("before0")] = "before0".toByteArray()
        source.versions[sha256("after0")] = "after0".toByteArray()
        source.committedReceipts = listOf(
            capture(
                "quota",
                "a.txt",
                sha256("before0"),
                sha256("after0"),
                "UPDATE",
            ),
        )
        val ledger = ledger(
            root,
            source,
            FileLedgerLimits(maxFileBytes = 1024, sessionQuotaBytes = 10),
        )
        ledger.markMessage("main", "turn")
        ledger.beginToolCall("quota", "turn", "apply_patch", listOf(edit("a.txt")))
        Files.writeString(file, "after0")

        val notices = ledger.completeToolCall("quota", "turn", "main")

        assertEquals(FileLedgerNoticeReason.SESSION_QUOTA, notices.single().reason)
        val events = store(root).readEvents()
        assertTrue(events.none { it.type == "capture-wait" })
        assertTrue(events.any { it.type == "capture-done" && it.callId == "quota" })
        assertTrue(events.none { it.mutation?.state == FileMutationState.COMMITTED })
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
    }

    private fun ledger(
        root: Path,
        source: FileCaptureSource,
        limits: FileLedgerLimits = FileLedgerLimits.configured(),
    ): FileChangeLedger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source, limits)

    private fun store(root: Path): FileLedgerStore = FileLedgerStore(root.resolve("ledger"), LIMIT, LIMIT)

    private fun capture(
        callId: String,
        pathRaw: String,
        beforeId: String,
        afterId: String,
        operation: String,
        adapter: String = "apply_patch",
    ) = capture(
        callId,
        listOf(
            CaptureFileRecord(
                pathRaw = pathRaw,
                operation = operation,
                beforeVersionId = beforeId,
                afterVersionId = afterId,
            ),
        ),
        adapter,
    )

    private fun capture(callId: String, files: List<CaptureFileRecord>, adapter: String = "apply_patch") =
        ExternalFileCapture(
            captureId = "capture-$callId",
            messageId = "message",
            callId = callId,
            adapter = adapter,
            files = files,
            notices = emptyList(),
            committed = true,
        )

    private fun edit(path: String) = ToolEditTracker.FileEdit(path, 0, 0)

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private class FakeCaptureSource : FileCaptureSource {
        var protocolValue = FileCaptureProtocol(1, captureEnabled = true, known = true, reachable = true)
        var committedReceipts: List<ExternalFileCapture> = emptyList()
        var findFailure: IOException? = null
        val versions = HashMap<String, ByteArray>()

        override fun protocol(): FileCaptureProtocol = protocolValue

        override fun find(sessionId: String, callId: String): ExternalFileCapture? {
            findFailure?.let { throw it }
            return committedReceipts.lastOrNull { it.callId == callId }
        }

        override fun all(sessionId: String): List<ExternalFileCapture> = committedReceipts

        override fun readVersion(sessionId: String, versionId: String): ByteArray? = versions[versionId]
    }

    private companion object {
        const val LIMIT = 2L * 1024 * 1024
    }
}
