package org.deveco.code.session.tool

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.deveco.code.session.ledger.FileChangeLedger
import org.deveco.code.session.ledger.TestFileCaptureSource
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

internal class ToolPermissionCaptureTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `permission snapshot commits into the card of the event turn`() {
        val root = temporary.root.toPath()
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val ledger = FileChangeLedger.forDirectory(
            root.resolve("ledger"),
            "session",
            root,
            TestFileCaptureSource(),
        )
        val tracker = ToolEditTracker("session", root.toString())
        val request = SessionUpdate.ToolCallUpdate(
            toolCallId = ToolCallId("call"),
            title = "write",
            kind = ToolKind.EDIT,
            status = ToolCallStatus.PENDING,
            rawInput = buildJsonObject {
                put("filePath", JsonPrimitive("a.txt"))
                put("content", JsonPrimitive("after"))
            },
        )

        capturePermissionEdit(
            event = ToolBusEvent.PermissionRequested(
                sessionId = "session",
                activityId = "activity",
                turnId = "turn",
                toolCallId = "call",
                toolCall = request,
            ),
            editTracker = tracker,
            fileLedger = ledger,
            turnIdForItem = { error("the event turn must not be rescanned from the transcript") },
        )
        Files.writeString(file, "after")
        ledger.completeToolCall("call", "turn", "main")

        val change = ledger.projectTurn("main", "turn").single()
        assertEquals("a.txt", change.path)
        assertEquals("before", change.beforeText)
        assertEquals("after", change.afterText)
    }
}
