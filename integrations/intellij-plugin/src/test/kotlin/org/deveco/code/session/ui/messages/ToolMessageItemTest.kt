package org.deveco.code.session.ui.messages

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ToolMessageItemTest {
    @Test
    fun `render snapshot follows mutable task content`() {
        val item = ToolItemTestFactory.create(
            kind = ToolKind.THINK,
            status = ToolCallStatus.IN_PROGRESS,
            text = "",
        )

        val running = toolRenderSnapshot(item, emptyList())
        assertEquals(0, running.fileCount)
        assertNull(running.thinkBody)

        item.native = item.native.copy(
            status = ToolCallStatus.COMPLETED,
            content = listOf(ToolCallContent.Content(ContentBlock.Text("finished"))),
        )

        val completed = toolRenderSnapshot(item, emptyList())
        assertEquals(1, completed.fileCount)
        assertEquals("finished", completed.thinkBody)
    }

    @Test
    fun `non-think output is not parsed as task content`() {
        val item = ToolItemTestFactory.create(
            kind = ToolKind.EXECUTE,
            status = ToolCallStatus.COMPLETED,
            text = "large command output",
        )

        val snapshot = toolRenderSnapshot(item, emptyList())

        assertEquals(1, snapshot.fileCount)
        assertNull(snapshot.thinkBody)
    }
}
