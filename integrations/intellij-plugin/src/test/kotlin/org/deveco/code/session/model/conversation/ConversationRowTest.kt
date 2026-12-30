package org.deveco.code.session.model.conversation

import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConversationRowTest {
    @Test
    fun `only the final assistant text stays outside the turn process`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "first"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.thought("t2", "second"),
                ConversationItem.agent("answer-1", "answer"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-2")),
                ConversationItem.thought("t3", "third"),
                ConversationItem.agent("answer-2", "answer"),
            ),
        )

        val rows = conversationRows(groups)

        assertEquals(1, rows.size)
        val process = rows.single() as ConversationRow.Process
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), process.groups.map { it.index })
        assertEquals(listOf(0, 1, 2, 3, 4, 5), process.activityGroups.map { it.index })
        assertEquals(6, process.finalBody?.index)
    }

    @Test
    fun `assistant text followed by activity stays inside the process`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "before text"),
                ConversationItem.agent("intermediate", "intermediate answer"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
            ),
        )

        val process = conversationRows(groups).single() as ConversationRow.Process

        assertEquals(null, process.finalBody)
        assertEquals(listOf(0, 1, 2), process.activityGroups.map { it.index })
    }

    @Test
    fun `early text before activity does not become the final body`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.agent("early", "early answer", createdAt = 20),
                ConversationItem.thought("t1", "later thought", createdAt = 25),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("late", "late answer", createdAt = 30),
            ),
        )

        val process = conversationRows(groups).single() as ConversationRow.Process

        assertEquals(listOf(0, 1, 2), process.activityGroups.map { it.index })
        assertEquals(listOf(3), process.finalBodies.map { it.index })
        assertEquals("late", process.finalBody?.group?.parent?.id)
    }

    @Test
    fun `all trailing assistant text segments stay outside the process`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "thinking"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("answer-1", "first final segment"),
                ConversationItem.agent("answer-2", "second final segment"),
            ),
        )

        val process = conversationRows(groups).single() as ConversationRow.Process

        assertEquals(listOf(0, 1), process.activityGroups.map { it.index })
        assertEquals(listOf(2, 3), process.finalBodies.map { it.index })
    }

    @Test
    fun `users and actionable system messages remain standalone boundaries`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "first"),
                ConversationItem.user("u1", "prompt"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.system("s1", "Note", "note"),
            ),
        )

        val rows = conversationRows(groups, expandedTurnStartIndex = null, standaloneSystemIds = setOf("s1"))

        assertEquals(4, rows.size)
        assertEquals(listOf(0), rows[0].groups.map { it.index })
        assertEquals(listOf(1), rows[1].groups.map { it.index })
        assertEquals(listOf(2), rows[2].groups.map { it.index })
        assertEquals(listOf(3), rows[3].groups.map { it.index })
    }

    @Test
    fun `tool-only turn keeps the whole turn inside its process`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "first"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
            ),
        )

        val rows = conversationRows(groups)

        assertEquals(1, rows.size)
        val process = rows.single() as ConversationRow.Process
        assertEquals(listOf(0, 1), process.activityGroups.map { it.index })
        assertEquals(null, process.finalBody)
    }

    @Test
    fun `text-only terminal turn still gets one timed process row`() {
        val rows = conversationRows(
            groupMessages(
                listOf(ConversationItem.agent("answer", "only answer")),
            ),
        )

        val process = rows.single() as ConversationRow.Process
        assertEquals(emptyList<IndexedMessageGroup>(), process.activityGroups)
        assertEquals(0, process.finalBody?.index)
    }

    @Test
    fun `active turn remains expanded while previous turns are folded`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "first prompt"),
                ConversationItem.thought("t1", "first thinking"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("answer-1", "first answer"),
                ConversationItem.user("u2", "second prompt"),
                ConversationItem.thought("t2", "active thinking"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-2")),
                ConversationItem.agent(
                    "answer-2",
                    "streaming answer",
                    state = AssistantContentState.Streaming,
                ),
            ),
        )

        val rows = conversationRows(groups, expandedTurnStartIndex = 4)

        assertEquals(5, rows.size)
        assertEquals(listOf(0), rows[0].groups.map { it.index })
        assertTrue(rows[1] is ConversationRow.Process)
        assertEquals(listOf(1, 2, 3), rows[1].groups.map { it.index })
        assertEquals(listOf(4), rows[2].groups.map { it.index })
        assertTrue(rows[3] is ConversationRow.Activity)
        assertEquals(listOf(5, 6), rows[3].groups.map { it.index })
        assertEquals(listOf(7), rows[4].groups.map { it.index })
    }

    @Test
    fun `accepted permission joins activity while pending permission stays visible`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "prompt"),
                ConversationItem.thought("t1", "before permission"),
                ConversationItem.system("s1", "Authorized", "Always allow"),
                ConversationItem.thought("t2", "after permission"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent(
                    "answer",
                    "streaming",
                    state = AssistantContentState.Streaming,
                ),
            ),
        )

        val acceptedRows = conversationRows(groups, expandedTurnStartIndex = 0)
        assertEquals(3, acceptedRows.size)
        assertEquals(listOf(1, 2, 3, 4), acceptedRows[1].groups.map { it.index })

        val pendingRows = conversationRows(
            groups,
            expandedTurnStartIndex = 0,
            standaloneSystemIds = setOf("s1"),
        )
        assertEquals(5, pendingRows.size)
        assertEquals(listOf(1), pendingRows[1].groups.map { it.index })
        assertEquals(listOf(2), pendingRows[2].groups.map { it.index })
        assertEquals(listOf(3, 4), pendingRows[3].groups.map { it.index })
        assertEquals(listOf(5), pendingRows[4].groups.map { it.index })
    }

    @Test
    fun `cancelled turn uses the same timed process structure as completed`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "before stop"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent(
                    "answer",
                    "stopped answer",
                    state = AssistantContentState.Interrupted(),
                ),
            ),
        )

        val rows = conversationRows(groups)

        assertEquals(1, rows.size)
        val process = rows.single() as ConversationRow.Process
        assertEquals(listOf(0, 1), process.activityGroups.map { it.index })
        assertEquals(2, process.finalBody?.index)
    }

    @Test
    fun `failed turn uses the same timed process structure`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "before failure"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent(
                    "answer",
                    "failed answer",
                    state = AssistantContentState.Failed("model failed"),
                ),
            ),
        )

        val rows = conversationRows(groups)

        assertEquals(1, rows.size)
        val process = rows.single() as ConversationRow.Process
        assertEquals(listOf(0, 1), process.activityGroups.map { it.index })
        assertEquals(2, process.finalBody?.index)
    }

    @Test
    fun `completed cancelled and failed terminal turns share one row structure`() {
        val states = listOf(
            AssistantContentState.Completed,
            AssistantContentState.Interrupted(),
            AssistantContentState.Failed("model failed"),
        )

        states.forEach { state ->
            val process = conversationRows(
                groupMessages(
                    listOf(
                        ConversationItem.thought("t1", "before terminal"),
                        ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                        ConversationItem.agent("answer", "answer", state = state),
                    ),
                ),
            ).single() as ConversationRow.Process

            assertEquals(listOf(0, 1), process.activityGroups.map { it.index })
            assertEquals(2, process.finalBody?.index)
        }
    }

    @Test
    fun `interject and manual stop use the same terminal process presentation`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "prompt"),
                ConversationItem.thought("t1", "before interject"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent(
                    "answer-1",
                    "interjected",
                    state = AssistantContentState.Interrupted(),
                ),
                ConversationItem.user("u2", "new prompt"),
                ConversationItem.thought("t2", "before manual stop"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-2")),
                ConversationItem.agent(
                    "answer-2",
                    "stopped",
                    state = AssistantContentState.Interrupted(),
                ),
            ),
        )

        val rows = conversationRows(groups)

        assertEquals(4, rows.size)
        assertTrue(rows[1] is ConversationRow.Process)
        assertTrue(rows[3] is ConversationRow.Process)
    }

    @Test
    fun `terminal footer follows the final body when one exists`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "before failure"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent(
                    "answer",
                    "failed answer",
                    state = AssistantContentState.Failed("model failed"),
                ),
            ),
        )
        val anchors = turnFooterAnchors(groups)
        val process = conversationRows(groups).single() as ConversationRow.Process

        assertEquals("answer", anchors.terminalStatusByAnchorId.keys.single())
        assertEquals("answer", process.finalBody?.group?.parent?.id)
    }

    @Test
    fun `compaction divider starts the duration of its summary turn`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.system(
                    id = "compact-u1",
                    title = "",
                    text = "",
                    createdAt = 100,
                    role = SystemRole.COMPACTION_DIVIDER,
                ),
                ConversationItem.thought("summary-thought", "summarize", createdAt = 110, completedAt = 130),
                ConversationItem.agent("summary-answer", "summary", createdAt = 140, completedAt = 170),
            ),
        )

        val anchors = turnFooterAnchors(groups)

        assertEquals(70L, anchors.turnDurationByAnchorId.getValue("summary-thought"))
    }

    @Test
    fun `internal subtask boundary starts the duration of its turn`() {
        val groups = groupMessages(
            listOf(
                newTurnBoundary("review-subtask", createdAt = 100),
                ConversationItem.thought("review-thought", "review", createdAt = 110, completedAt = 130),
                ConversationItem.agent("review-answer", "review complete", createdAt = 140, completedAt = 170),
            ),
        )

        val anchors = turnFooterAnchors(groups)

        assertEquals(70L, anchors.turnDurationByAnchorId.getValue("review-thought"))
    }

    @Test
    fun `transcript timing can start before a hidden dispatch prompt`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("review-thought", "review", createdAt = 110, completedAt = 130),
                ConversationItem.agent("review-answer", "review complete", createdAt = 140, completedAt = 170),
            ),
        )

        val anchors = turnFooterAnchors(groups, initialTurnStartedAt = 100)

        assertEquals(70L, anchors.turnDurationByAnchorId.getValue("review-thought"))
    }

    @Test
    fun `stopped and failed footers without final body stay outside the activity fold`() {
        listOf(
            AssistantContentState.Interrupted(),
            AssistantContentState.Failed("model failed"),
        ).forEachIndexed { index, state ->
            val groups = groupMessages(
                listOf(
                    ConversationItem.thought("t$index", "before terminal"),
                    ConversationItem.tool(ToolItemTestFactory.create(id = "read-$index")),
                    ConversationItem.agent("answer-$index", "", state = state),
                ),
            )
            val anchors = turnFooterAnchors(groups)
            val process = conversationRows(groups).single() as ConversationRow.Process
            val footerAnchor = anchors.terminalStatusByAnchorId.keys.single()

            assertEquals(null, process.finalBody)
            assertTrue(process.activityGroups.any { it.group.parent.id == footerAnchor })
        }
    }

    @Test
    fun `interjection keeps both active activity segments out of the timed process`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "initial prompt"),
                ConversationItem.thought("t1", "before interject"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.user("u2", "interjection"),
                ConversationItem.thought("t2", "after interject"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-2")),
                ConversationItem.agent(
                    "answer",
                    "streaming",
                    state = AssistantContentState.Streaming,
                ),
            ),
        )

        val rows = conversationRows(groups, expandedTurnStartIndex = 0)

        assertEquals(5, rows.size)
        assertTrue(rows[1] is ConversationRow.Activity)
        assertEquals(listOf(1, 2), rows[1].groups.map { it.index })
        assertEquals(listOf(3), rows[2].groups.map { it.index })
        assertTrue(rows[3] is ConversationRow.Activity)
        assertEquals(listOf(4, 5), rows[3].groups.map { it.index })
        assertEquals(listOf(6), rows[4].groups.map { it.index })
        assertTrue(rows.none { it is ConversationRow.Process })
    }

    @Test
    fun `terminal process reuses the active activity row state key`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "before stop"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("answer", "stopped"),
            ),
        )

        val active = conversationRows(groups, expandedTurnStartIndex = 0)
            .filterIsInstance<ConversationRow.Activity>()
            .single()
        val terminal = conversationRows(groups).single() as ConversationRow.Process

        assertEquals(active.id, terminal.activityRowId)
    }

    @Test
    fun `active and terminal rows keep the same stable message anchor`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "prompt"),
                ConversationItem.thought("thought", "thinking"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("answer", "answer"),
            ),
        )

        val activeRows = conversationRows(groups, expandedTurnStartIndex = 0)
        val terminal = conversationRows(groups)[1] as ConversationRow.Process

        assertEquals("thought", activeRows[1].anchorMessageId)
        assertEquals(activeRows[1].anchorMessageId, terminal.anchorMessageId)
    }

    @Test
    fun `terminal fold resets an offset saved by the expanded activity row`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.user("u1", "prompt"),
                ConversationItem.thought("thought", "thinking"),
                ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                ConversationItem.agent("answer", "answer"),
            ),
        )
        val active = conversationRows(groups, expandedTurnStartIndex = 0)
        val terminal = conversationRows(groups)

        assertEquals(
            ConversationRowPosition(rowIndex = 1, offset = 0),
            resolveConversationRowPosition(
                rows = terminal,
                anchorMessageId = active[1].anchorMessageId,
                fallbackIndex = active.lastIndex,
                fallbackOffset = 180,
            ),
        )
    }

    @Test
    fun `standalone row keeps its saved offset`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "first"),
                    ConversationItem.user("u2", "second"),
                ),
            ),
        )

        assertEquals(
            ConversationRowPosition(rowIndex = 1, offset = 42),
            resolveConversationRowPosition(
                rows = rows,
                anchorMessageId = "u2",
                fallbackIndex = 0,
                fallbackOffset = 42,
            ),
        )
    }

    @Test
    fun `missing anchor falls back without a stale offset`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "first"),
                    ConversationItem.user("u2", "second"),
                ),
            ),
        )

        assertEquals(
            ConversationRowPosition(rowIndex = 1, offset = 0),
            resolveConversationRowPosition(
                rows = rows,
                anchorMessageId = "missing",
                fallbackIndex = 1,
                fallbackOffset = 42,
            ),
        )
    }

    @Test
    fun `anchor inside a folded process still resolves its row`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "first"),
                    ConversationItem.thought("thought", "thinking"),
                    ConversationItem.tool(ToolItemTestFactory.create(id = "read-1")),
                    ConversationItem.agent("answer", "answer"),
                ),
            ),
        )

        assertEquals(
            ConversationRowPosition(rowIndex = 1, offset = 0),
            resolveConversationRowPosition(
                rows = rows,
                anchorMessageId = "tool-read-1",
                fallbackIndex = 0,
                fallbackOffset = 80,
            ),
        )
    }

    @Test
    fun `legacy synthetic activity anchor resolves to the latest fold`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "first"),
                    ConversationItem.thought("thought", "thinking"),
                    ConversationItem.agent("answer", "answer"),
                ),
            ),
        )

        assertEquals(
            ConversationRowPosition(rowIndex = 1, offset = 0),
            resolveConversationRowPosition(
                rows = rows,
                anchorMessageId = "activity:thought",
                fallbackIndex = 0,
                fallbackOffset = 80,
            ),
        )
    }

    @Test
    fun `assistant row after user gets the reply spacing`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "prompt"),
                    ConversationItem.agent("a1", "reply"),
                ),
            ),
        )

        assertTrue(rows.isAssistantReplyAfterUser(1))
        assertFalse(rows.isAssistantReplyAfterUser(0))
    }

    @Test
    fun `consecutive user messages do not get the reply spacing`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "first"),
                    ConversationItem.user("u2", "second"),
                    ConversationItem.agent("a1", "reply"),
                ),
            ),
        )

        assertFalse(rows.isAssistantReplyAfterUser(1))
        assertTrue(rows.isAssistantReplyAfterUser(2))
    }

    @Test
    fun `standalone system card after user does not get the reply spacing`() {
        val rows = conversationRows(
            groupMessages(
                listOf(
                    ConversationItem.user("u1", "prompt"),
                    ConversationItem.system("s1", "Notice", "notice"),
                    ConversationItem.agent("a1", "reply"),
                ),
            ),
            expandedTurnStartIndex = null,
            standaloneSystemIds = setOf("s1"),
        )

        assertFalse(rows.isAssistantReplyAfterUser(1))
        assertFalse(rows.isAssistantReplyAfterUser(2))
    }
}
