package org.deveco.code.session.tool

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.session.ledger.CaptureFileRecord
import org.deveco.code.session.ledger.ExternalFileCapture
import org.deveco.code.session.ledger.FileCaptureProtocol
import org.deveco.code.session.ledger.FileCaptureSource
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.ledger.FileLedgerNotice
import org.deveco.code.session.ledger.FileLedgerStore
import org.deveco.code.session.ledger.MISSING_FILE_VERSION
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.stream.ToolCallHost
import org.deveco.code.session.stream.ToolCallProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal class ShellCaptureChainTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `completed bash update imports its committed capture and restores through undo and redo`() {
        val root = temporary.root.toPath()
        val file = root.resolve("src/created.txt")
        Files.createDirectories(file.parent)
        val afterBytes = "created by shell\n".toByteArray()
        Files.write(file, afterBytes)
        val afterVersion = sha256(afterBytes)
        val source = ReceiptSource(
            receipts = listOf(
                capture(
                    callId = "shell-call",
                    file = file,
                    pathRaw = "src/created.txt",
                    operation = "ADD",
                    beforeVersionId = MISSING_FILE_VERSION,
                    afterVersionId = afterVersion,
                ),
            ),
            versions = mapOf(afterVersion to afterBytes),
        )
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)
        ledger.markMessage("main", "turn")

        val event = projectCompletedBash(ledger, "shell-call", "turn")

        assertTrue(event.after is ConversationItem.Assistant.ToolItem.Shell)
        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("src/created.txt", change.path)
        assertEquals(null, change.beforeText)
        assertEquals("created by shell\n", change.afterText)
        assertTrue(change.ledgerReversible)

        val undo = ledger.prepareTurnRestore("main", "turn", undo = true)
        ledger.applyTurnRestore(undo, undo = true)
        assertFalse(Files.exists(file))

        val redo = ledger.prepareTurnRestore("main", "turn", undo = false)
        ledger.applyTurnRestore(redo, undo = false)
        assertEquals("created by shell\n", Files.readString(file))

        val events = ledgerEvents(root)
        assertEquals(
            FileChangeLedger.SHELL_CAPTURE_ADAPTER,
            events.mapNotNull { it.mutation }
                .single { it.transactionId == "capture-shell-call" }
                .captureAdapter,
        )
        assertTrue(events.none { it.type == "capture-wait" })
    }

    @Test
    fun `settled read only bash closes its binding and stops capture requests`() {
        val root = temporary.root.toPath()
        val source = ReceiptSource(emptyList(), emptyMap())
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)

        projectCompletedBash(ledger, "read-only-call", "turn")
        val readsBeforeSettle = source.readCount
        ledger.settleTurn("main", "turn")
        val readsAfterSettle = source.readCount

        assertTrue(readsAfterSettle > readsBeforeSettle)
        ledger.reconcilePendingCaptures()
        ledger.reconcilePendingCaptures()
        assertEquals(readsAfterSettle, source.readCount)
        val events = ledgerEvents(root)
        assertTrue(
            events.any {
                it.type == "turn-binding" &&
                    it.callId == "read-only-call" &&
                    it.captureAdapter == FileChangeLedger.SHELL_CAPTURE_ADAPTER
            },
        )
        assertTrue(
            events.any {
                it.type == "capture-done" && it.callId == "read-only-call"
            },
        )
        assertTrue(events.none { it.type == "capture-wait" })
    }

    @Test
    fun `completed bash capture refreshes imported paths`() {
        val root = temporary.root.toPath()
        val file = root.resolve("src/refreshed.txt")
        Files.createDirectories(file.parent)
        val afterBytes = "refreshed\n".toByteArray()
        Files.write(file, afterBytes)
        val afterVersion = sha256(afterBytes)
        val source = ReceiptSource(
            receipts = listOf(
                capture(
                    callId = "refresh-call",
                    file = file,
                    pathRaw = "src/refreshed.txt",
                    operation = "ADD",
                    beforeVersionId = MISSING_FILE_VERSION,
                    afterVersionId = afterVersion,
                ),
            ),
            versions = mapOf(afterVersion to afterBytes),
        )
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)
        val refreshed = mutableListOf<List<String>>()

        projectCompletedBash(
            ledger,
            "refresh-call",
            "turn",
            refreshFiles = { refreshed += it },
        )

        assertEquals(listOf(listOf(file.toString())), refreshed)
    }

    @Test
    fun `turn reconciliation imports a committed shell capture on its bound branch`() {
        val root = temporary.root.toPath()
        val file = root.resolve("bound.txt")
        val afterBytes = "bound\n".toByteArray()
        Files.write(file, afterBytes)
        val afterVersion = sha256(afterBytes)
        val source = ReceiptSource(
            receipts = listOf(
                capture(
                    callId = "bound-call",
                    file = file,
                    pathRaw = "bound.txt",
                    operation = "ADD",
                    beforeVersionId = MISSING_FILE_VERSION,
                    afterVersionId = afterVersion,
                ),
            ),
            versions = mapOf(afterVersion to afterBytes),
        )
        val ledger = FileChangeLedger.forDirectory(root.resolve("ledger"), "session", root, source)
        ledger.activateBranch("edit-branch")
        ledger.bindTurn(
            "bound-call",
            "turn",
            captureAdapter = FileChangeLedger.SHELL_CAPTURE_ADAPTER,
        )
        ledger.activateBranch("main")

        ledger.reconcilePendingCaptures("turn")

        assertEquals("main", ledger.activeBranchId())
        assertEquals("bound\n", ledger.projectTurn("edit-branch", "turn").single().afterText)
        assertTrue(ledger.projectTurn("main", "turn").isEmpty())
    }

    private fun projectCompletedBash(
        ledger: FileChangeLedger,
        callId: String,
        turnId: String,
        refreshFiles: (List<String>) -> Unit = {},
    ): ToolBusEvent.Updated {
        val conversation = ConversationThread("session")
        var completed: ToolBusEvent.Updated? = null
        val host = object : ToolCallHost {
            override fun currentSessionId() = "session"
            override fun replay() = false
            override fun activityId() = "activity"
            override fun turnIdFor(itemId: String) = turnId
            override fun publish(event: ToolBusEvent) {
                if (event is ToolBusEvent.Updated) {
                    completed = event
                    val shell = event.after as ConversationItem.Assistant.ToolItem.Shell
                    recordTerminalShellCapture(event, shell, ledger, refreshFiles = refreshFiles)
                }
            }
            override fun dispatchUi(action: () -> Unit) = action()
        }
        ToolCallProjection(conversation, host).apply(
            SessionUpdate.ToolCall(
                toolCallId = ToolCallId(callId),
                title = "bash",
                kind = ToolKind.EXECUTE,
                status = ToolCallStatus.COMPLETED,
                _meta = buildJsonObject { put("toolName", "bash") },
            ),
        )
        return requireNotNull(completed)
    }

    private fun capture(
        callId: String,
        file: Path,
        pathRaw: String,
        operation: String,
        beforeVersionId: String,
        afterVersionId: String,
    ) = ExternalFileCapture(
        captureId = "capture-$callId",
        messageId = "assistant-message",
        callId = callId,
        adapter = FileChangeLedger.SHELL_CAPTURE_ADAPTER,
        files = listOf(
            CaptureFileRecord(
                pathRaw = pathRaw,
                resolvedPath = file.toString(),
                beforeVersionId = beforeVersionId,
                intendedOperation = operation,
                operation = operation,
                afterVersionId = afterVersionId,
            ),
        ),
        notices = emptyList(),
        committed = true,
    )

    private fun ledgerEvents(root: Path): List<org.deveco.code.session.ledger.LedgerEvent> =
        FileLedgerStore(root.resolve("ledger"), 2L * 1024 * 1024, 50L * 1024 * 1024).readEvents()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class ReceiptSource(
        private val receipts: List<ExternalFileCapture>,
        private val versions: Map<String, ByteArray>,
    ) : FileCaptureSource {
        var readCount = 0
            private set

        override fun protocol(): FileCaptureProtocol = FileCaptureProtocol.fromCapabilities(version = 1, enabled = true)

        override fun find(sessionId: String, callId: String): ExternalFileCapture? =
            read { receipts.lastOrNull { it.callId == callId } }

        override fun all(sessionId: String): List<ExternalFileCapture> = read { receipts }

        override fun readVersion(sessionId: String, versionId: String): ByteArray? = versions[versionId]

        override fun incomplete(sessionId: String): List<FileLedgerNotice> = emptyList()

        private inline fun <T> read(block: () -> T): T {
            readCount++
            return block()
        }
    }
}
