package org.deveco.code.session.ui

import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.ui.messages.displayHeaderText
import org.deveco.code.session.ui.messages.headerText
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.deveco.code.session.ui.messages.tool.toolCallPresentation
import org.deveco.code.session.ui.messages.tool.toolCallTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class AgentProcessSectionTest {
    private fun tool(
        id: String,
        name: String? = null,
        kind: ToolKind? = null,
        title: String = id,
        status: ToolCallStatus? = ToolCallStatus.COMPLETED,
    ) = ConversationItem.tool(
        ToolItemTestFactory.create(
            id = id,
            title = title,
            name = name,
            kind = kind,
            status = status,
        ),
    )

    private fun indexed(vararg groups: MessageGroup) = groups.mapIndexed { index, group ->
        IndexedMessageGroup(index, group)
    }

    @Test
    fun `thoughts and tools share one independently collapsible activity batch`() {
        val thought = MessageGroup(ConversationItem.thought("t1", "thinking"))
        val readOne = MessageGroup(tool("read-1", name = "read"))
        val readTwo = MessageGroup(tool("read-2", name = "read"))
        val commentary = MessageGroup(ConversationItem.agent("a1", "commentary"))
        val readThree = MessageGroup(tool("read-3", name = "read"))

        val sections = agentProcessSections(indexed(thought, readOne, readTwo, commentary, readThree))

        assertEquals(3, sections.size)
        assertEquals(
            listOf(0, 1, 2),
            (sections[0] as AgentProcessSection.Batch).groups.map { it.index },
        )
        assertEquals(3, (sections[1] as AgentProcessSection.Group).group.index)
        assertEquals(
            listOf(4),
            (sections[2] as AgentProcessSection.Batch).groups.map { it.index },
        )
    }

    @Test
    fun `subagent groups keep their existing coordinated fold`() {
        val readOne = MessageGroup(tool("read-1", name = "read"))
        val subagents = MessageGroup(
            tool("task-1", name = "task", kind = ToolKind.THINK),
            listOf(tool("task-2", name = "task", kind = ToolKind.THINK)),
        )
        val readTwo = MessageGroup(tool("read-2", name = "read"))

        val sections = agentProcessSections(indexed(readOne, subagents, readTwo))

        assertEquals(1, sections.size)
        assertEquals(
            listOf(0, 1, 2),
            (sections[0] as AgentProcessSection.Batch).groups.map { it.index },
        )
    }

    @Test
    fun `failed tool is terminal and activity header falls back to summary`() {
        val thought = ConversationItem.thought(
            "t1",
            "completed thought",
            state = AssistantContentState.Completed,
        )
        val failed = tool(
            "failed",
            name = "bash",
            kind = ToolKind.EXECUTE,
            title = "ide_get_file_text_by_path",
            status = ToolCallStatus.FAILED,
        )
        val groups = indexed(MessageGroup(thought), MessageGroup(failed))

        assertNull(processActiveText(listOf(thought, failed)))
        assertEquals(
            MyMessageBundle.message("session.process.activity.mixed", 1, 1),
            activityBatchHeaderText(groups),
        )
    }

    @Test
    fun `running tool remains the current activity when a failure is present`() {
        val failed = tool(
            "failed",
            name = "bash",
            kind = ToolKind.EXECUTE,
            status = ToolCallStatus.FAILED,
        )
        val running = tool(
            "running",
            name = "bash",
            kind = ToolKind.EXECUTE,
            status = ToolCallStatus.IN_PROGRESS,
        )

        assertEquals(
            running.toolCallTitle(),
            processActiveText(listOf(failed, running)),
        )
    }

    @Test
    fun `running tool activity header reuses the tool card presentation`() {
        val running = tool(
            "running",
            name = "bash",
            kind = ToolKind.EXECUTE,
            status = ToolCallStatus.IN_PROGRESS,
        )
        val groups = indexed(MessageGroup(running))

        val header = activityBatchHeaderPresentation(groups) as ActivityHeaderPresentation.RunningTool

        assertEquals(running.toolCallPresentation().itemId, header.presentation.itemId)
        assertEquals(running.toolCallPresentation().state, header.presentation.state)
        assertEquals(running.toolCallTitle(), header.presentation.displayText())
        assertEquals(running.toolCallTitle(), activityBatchHeaderText(groups))
    }

    @Test
    fun `running shell activity header keeps the command detail`() {
        val command = "bash ticker.sh"
        val running = ConversationItem.tool(
            ToolItemTestFactory.create(
                id = "running-shell",
                name = "bash",
                kind = ToolKind.EXECUTE,
                status = ToolCallStatus.IN_PROGRESS,
                rawInput = buildJsonObject { put("command", command) },
            ),
        )
        val header = activityBatchHeaderPresentation(
            indexed(MessageGroup(running)),
        ) as ActivityHeaderPresentation.RunningTool

        assertEquals(command, header.presentation.detail)
        assertEquals(
            "${MyMessageBundle.message("command.running", "...")} $command",
            header.presentation.displayText(),
        )
    }

    @Test
    fun `completed and failed tools fall back to the static activity summary`() {
        val completed = MessageGroup(tool("completed", status = ToolCallStatus.COMPLETED))
        val failed = MessageGroup(tool("failed", status = ToolCallStatus.FAILED))

        assertTrue(
            activityBatchHeaderPresentation(indexed(completed)) is
                ActivityHeaderPresentation.Summary,
        )
        assertTrue(
            activityBatchHeaderPresentation(indexed(failed)) is
                ActivityHeaderPresentation.Summary,
        )
    }

    @Test
    fun `activity header presents running thought and fallback summary branches`() {
        val thought = ConversationItem.thought(
            "thought",
            "First line\nCurrent thought",
            state = AssistantContentState.Streaming,
        )
        val thoughtHeader = activityBatchHeaderPresentation(
            indexed(MessageGroup(thought)),
        ) as ActivityHeaderPresentation.RunningThought

        assertEquals("Current thought", thoughtHeader.text)

        val summary = activityBatchHeaderPresentation(
            indexed(
                MessageGroup(
                    ConversationItem.thought(
                        "completed-thought",
                        "done",
                        state = AssistantContentState.Completed,
                    ),
                ),
            ),
        ) as ActivityHeaderPresentation.Summary

        assertEquals(0, summary.toolCount)
        assertEquals(1, summary.thoughtCount)
    }

    @Test
    fun `streaming thought uses its content as the activity header without a prefix`() {
        val thought = ConversationItem.thought(
            "t1",
            "Inspecting the conversation state",
            state = AssistantContentState.Streaming,
        )

        assertEquals(
            "Inspecting the conversation state",
            activityBatchHeaderText(indexed(MessageGroup(thought))),
        )
    }

    @Test
    fun `finished thought headers use the first non-empty line`() {
        val completed = ConversationItem.thought(
            "completed",
            "\nFirst line\nSecond line",
            state = AssistantContentState.Completed,
        )
        val interrupted = ConversationItem.thought(
            "interrupted",
            "Cancelled first\nLater line",
            state = AssistantContentState.Interrupted(),
        )
        val failed = ConversationItem.thought(
            "failed",
            "Failed first\nLater line",
            state = AssistantContentState.Failed("error"),
        )
        val blank = ConversationItem.thought(
            "blank",
            " \n ",
            state = AssistantContentState.Completed,
        )

        assertEquals("First line", completed.headerText())
        assertEquals("Cancelled first", interrupted.headerText())
        assertEquals("Failed first", failed.headerText())
        assertEquals(MyMessageBundle.message("message.thinking"), blank.headerText())
        assertEquals(
            "First line",
            processHeaderText(listOf(completed)),
        )
    }

    @Test
    fun `expanded thought uses label while collapsed thought uses its summary`() {
        val thought = ConversationItem.thought(
            "thought",
            "Summary line\nDetailed content",
            state = AssistantContentState.Completed,
        )

        assertEquals("Summary line", thought.displayHeaderText(expanded = false))
        assertEquals("Thinking", thought.displayHeaderText(expanded = true))
    }

    @Test
    fun `collapsed merged thought uses the latest combined text`() {
        val thought = ConversationItem.thought(
            "thought",
            "Earlier line",
            state = AssistantContentState.Streaming,
        )

        assertEquals(
            "Latest combined line",
            thought.displayHeaderText(
                expanded = false,
                text = "Earlier line\nLatest combined line",
            ),
        )
    }

    @Test
    fun `terminal process defaults expanded for stopped and failed turns`() {
        assertEquals(false, processStartsExpanded(null))
        assertEquals(true, processStartsExpanded(TurnTerminalStatus("stopped", 1)))
        assertEquals(true, processStartsExpanded(TurnTerminalStatus("failed", 1, "error")))
    }

    @Test
    fun `process fold requires visible activity content`() {
        assertEquals(false, processHasVisibleActivity(emptyList()))
        assertEquals(
            false,
            processHasVisibleActivity(indexed(MessageGroup(ConversationItem.agent("blank", "")))),
        )
        assertEquals(
            true,
            processHasVisibleActivity(indexed(MessageGroup(ConversationItem.thought("thought", "thinking")))),
        )
        assertEquals(
            true,
            processHasVisibleActivity(indexed(MessageGroup(tool("running", status = ToolCallStatus.IN_PROGRESS)))),
        )
        assertEquals(
            true,
            processHasVisibleActivity(indexed(MessageGroup(ConversationItem.agent("body", "body")))),
        )
    }

    @Test
    fun `collapsed activity keeps completion slots outside the fold`() {
        val groups = indexed(
            MessageGroup(ConversationItem.thought("t1", "thinking")),
            MessageGroup(tool("read-1", name = "read")),
            MessageGroup(ConversationItem.agent("commentary", "commentary")),
            MessageGroup(tool("read-2", name = "read")),
        )

        listOf(true, false).forEach { expanded ->
            val placement = activitySlotPlacement(groups, expanded)
            assertEquals(groups, placement.inline + placement.afterFold)
            assertEquals(groups.size, (placement.inline + placement.afterFold).distinct().size)
            if (expanded) {
                assertEquals(groups, placement.inline)
                assertTrue(placement.afterFold.isEmpty())
            } else {
                assertTrue(placement.inline.isEmpty())
                assertEquals(groups, placement.afterFold)
            }
        }
    }

    @Test
    fun `process sections preserve activity order around text groups`() {
        val groups = indexed(
            MessageGroup(ConversationItem.thought("t1", "thinking")),
            MessageGroup(tool("read-1", name = "read")),
            MessageGroup(ConversationItem.agent("commentary", "commentary")),
            MessageGroup(ConversationItem.thought("t2", "more thinking")),
            MessageGroup(tool("read-2", name = "read")),
        )

        val sections = agentProcessSections(groups)

        assertEquals(
            listOf(
                AgentProcessSection.Batch(groups.subList(0, 2)),
                AgentProcessSection.Group(groups[2]),
                AgentProcessSection.Batch(groups.subList(3, 5)),
            ),
            sections,
        )
        assertEquals(
            groups,
            sections.flatMap { section ->
                when (section) {
                    is AgentProcessSection.Batch -> section.groups
                    is AgentProcessSection.Group -> listOf(section.group)
                }
            },
        )
    }

    @Test
    fun `revealing a folded tool expands its row and batch`() {
        val thought = MessageGroup(ConversationItem.thought("t1", "thinking"))
        val read = MessageGroup(tool("read-1", name = "read"))
        val answer = MessageGroup(ConversationItem.agent("answer", "answer"))
        val row = conversationRows(
            groupMessages(listOf(thought.parent, read.parent, answer.parent)),
        )
            .single() as ConversationRow.Process

        assertEquals(
            ConversationRowReveal(
                expandRow = true,
                batchKey = activityBatchKey(listOf(IndexedMessageGroup(0, thought), IndexedMessageGroup(1, read))),
            ),
            conversationRowReveal(row, groupIndex = 1),
        )
    }

    @Test
    fun `revealing a visible final body does not expand the activity fold`() {
        val thought = MessageGroup(ConversationItem.thought("t1", "thinking"))
        val answer = MessageGroup(ConversationItem.agent("answer", "answer"))
        val row = conversationRows(
            groupMessages(listOf(thought.parent, answer.parent)),
        )
            .single() as ConversationRow.Process

        assertEquals(
            ConversationRowReveal(expandRow = false),
            conversationRowReveal(row, groupIndex = 1),
        )
    }

    @Test
    fun `process fold and nested activity batch use distinct state keys`() {
        val thought = MessageGroup(ConversationItem.thought("t1", "thinking"))
        val read = MessageGroup(tool("read-1", name = "read"))
        val answer = MessageGroup(ConversationItem.agent("answer", "answer"))
        val row = conversationRows(
            groupMessages(listOf(thought.parent, read.parent, answer.parent)),
        )
            .single() as ConversationRow.Process
        val batch = agentProcessSections(row.activityGroups)
            .single() as AgentProcessSection.Batch

        assertNotEquals(row.activityRowId, activityBatchKey(batch.groups))
    }
}
