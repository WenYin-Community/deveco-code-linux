package org.deveco.code.session.model.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.ExperimentalComposeApi
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.isCreditExhaustedItem
import org.deveco.code.session.model.planSessionSnapshot
import org.deveco.code.session.model.PROVISIONAL_ERROR_ID_PREFIX
import org.deveco.code.session.model.interaction.InteractionState
import org.deveco.code.session.model.interaction.PermissionInteraction
import org.deveco.code.session.model.interaction.QuestionInteraction
import org.deveco.code.session.turn.UnownedTerminalErrorHandler
import org.deveco.code.session.update.TerminalTurnError
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalComposeApi::class)
internal class ConversationThreadTest {
    @Test
    fun `orphan terminal error placeholders are failed and idempotent by message id`() {
        val thread = ConversationThread("session-orphan")

        val placeholder = thread.appendOrphanTerminalError("msg_1", "The model response ended unexpectedly")

        assertTrue(placeholder != null)
        val item = thread.message("msg_1") as ConversationItem.Assistant.Text
        assertTrue(item.state is AssistantContentState.Failed)
        assertEquals("The model response ended unexpectedly", item.errorText)
        assertNull(thread.appendOrphanTerminalError("msg_1", "duplicate"))
        assertEquals(1, thread.items().count { it.id == "msg_1" })
    }

    @Test
    fun `a durable snapshot that projects the orphan failure deduplicates the placeholder`() {
        val thread = ConversationThread("session-orphan")
        thread.appendOrphanTerminalError("msg_1", "The model response ended unexpectedly")

        val plan = planSessionSnapshot(
            snapshot = listOf(
                serverUser("server-u1", created = 1),
                serverAssistant(
                    "msg_1",
                    parent = "server-u1",
                    created = 2,
                    completed = 3,
                    errorMessage = "The model response ended unexpectedly",
                ),
            ),
            previousItems = thread.items(),
        )

        val projected = plan.merged.filterIsInstance<ConversationItem.Assistant.Text>().filter { it.id == "msg_1" }
        assertEquals(1, projected.size)
        assertTrue(projected.single().state is AssistantContentState.Failed)
    }

    @Test
    fun `an orphan placeholder written during the failed turn stays out of the next turn`() {
        val thread = ConversationThread("session-order")
        thread.appendUser(ConversationInput.text("u1", "generate a game", createdAt = 1))
        thread.append(agent("AGENT-1", "", AssistantContentState.Streaming))
        val handler = UnownedTerminalErrorHandler(
            sessionId = { "session-order" },
            activityIdForMessage = { null },
            applyCanonicalTurnResult = { _, _, _ -> true },
            refreshSnapshot = {},
            addSystemMessage = {},
            appendOrphanFailedAssistant = { messageId, errorText ->
                thread.appendOrphanTerminalError(messageId, errorText)
            },
        )

        // The terminal error drains with the failed turn, before later replay
        // notifications continue the conversation.
        handler.handle(TerminalTurnError("msg_1", ActivityError(name = "APIError", message = "boom")))
        thread.appendUser(ConversationInput.text("u2", "continue", createdAt = 2))
        thread.append(agent("AGENT-2", "answer"))

        val placeholder = thread.message("msg_1") as ConversationItem.Assistant.Text
        assertTrue(placeholder.state is AssistantContentState.Failed)
        val ids = thread.items().map { it.id }
        assertTrue("placeholder must precede the next turn", ids.indexOf("msg_1") < ids.indexOf("u2"))
        val nextAgent = thread.message("AGENT-2") as ConversationItem.Assistant.Text
        assertTrue(nextAgent.state is AssistantContentState.Completed)
        val nextActivity = thread.activities.last { activity -> activity.items.any { it.id == "AGENT-2" } }
        assertTrue(
            "the next turn must not inherit the failed state",
            (nextActivity.state as? ActivityState.Finished)?.result !is ActivityResult.Failed,
        )
    }

    @Test
    fun `keeps authored slash invocation when the echo carries only arguments`() {
        val thread = ConversationThread("session-slash")

        thread.upsertUser(ConversationInput.text("u1", "/explore 分析工程"), sourceMessageId = "server-u1")
        val echoed = thread.upsertUser(
            ConversationInput.text("u1", "分析工程"),
            sourceMessageId = "server-u1",
        )

        assertEquals("/explore 分析工程", echoed.displayText)
        assertEquals("分析工程", echoed.text)
    }

    @Test
    fun `does not keep slash text when the echo differs from the arguments`() {
        val thread = ConversationThread("session-plain")

        thread.upsertUser(ConversationInput.text("u1", "/review diff"), sourceMessageId = "server-u1")
        val echoed = thread.upsertUser(
            ConversationInput.text("u1", "Review the changes in this workspace."),
            sourceMessageId = "server-u1",
        )

        assertEquals("Review the changes in this workspace.", echoed.displayText)
    }

    @Test
    fun `credit system notices carry the dedicated card flag`() {
        val thread = ConversationThread("session-1")

        val notice = thread.appendSystemMessage(
            title = "System",
            text = "积分不足，请领取后重试",
            creditExhausted = true,
        )

        assertTrue(notice.creditExhausted)
        assertTrue(isCreditExhaustedItem(notice))
    }

    @Test
    fun `source message origins survive restore and snapshot apply`() {
        val thread = ConversationThread("session-1")
        val input = ConversationInput.text("u1", "hello")

        thread.upsertUser(input, sourceMessageId = "server-user")
        thread.append(agent("a1", "answer"), sourceMessageId = "server-agent")

        assertEquals("server-user", thread.sourceMessageId("u1"))
        assertEquals("server-agent", thread.sourceMessageId("a1"))

        thread.restore(thread.items())
        assertEquals("server-user", thread.sourceMessageId("u1"))
        assertEquals("server-agent", thread.sourceMessageId("a1"))

        val snapshotAgent = agent("a2", "snapshot")
        thread.applySnapshot(
            messages = listOf(ConversationItem.user(input), snapshotAgent),
            origins = mapOf("u1" to "server-user-2", "a2" to "server-agent-2"),
        )

        assertEquals("server-user-2", thread.sourceMessageId("u1"))
        assertEquals("server-agent-2", thread.sourceMessageId("a2"))
        assertNull(thread.sourceMessageId("a1"))
    }

    @Test
    fun `system role makes compaction divider a turn boundary`() {
        val divider = ConversationItem.system(
            id = "divider",
            title = "",
            text = "",
            role = SystemRole.COMPACTION_DIVIDER,
        )
        val boundary = newTurnBoundary("turn")
        val notice = ConversationItem.system(id = "notice", title = "System", text = "text")

        assertTrue(divider.turnBoundary)
        assertTrue(divider.compactionDivider)
        assertTrue(boundary.turnBoundary)
        assertFalse(boundary.compactionDivider)
        assertFalse(notice.turnBoundary)
        assertFalse(notice.compactionDivider)
    }

    @Test
    fun `compaction divider keeps the submitted turn start time`() {
        val divider = ConversationThread("session-1").appendCompactionDivider(createdAt = 123)

        assertEquals(123L, divider.createdAt)
    }

    @Test
    fun `apply replay metadata fills missing origins without overwriting`() {
        val thread = ConversationThread("session-1")
        thread.upsertUser(ConversationInput.text("u1", "hello"))
        thread.append(agent("a1", "answer"), sourceMessageId = "existing-origin")
        thread.append(agent("a2", "second answer"))

        val messages = listOf(
            serverUser("u1", created = 10),
            serverAssistant("a1", parent = "u1", created = 11, completed = 12),
            serverAssistant("a2", parent = "u1", created = 13, completed = 14),
        )

        thread.applyReplayMetadata(messages)

        assertEquals("u1", thread.sourceMessageId("u1"))
        assertEquals("existing-origin", thread.sourceMessageId("a1"))
        assertEquals("a2", thread.sourceMessageId("a2"))
    }

    @Test
    fun `apply replay metadata rebuilds subtask boundaries`() {
        val thread = ConversationThread("session-1")
        thread.upsertUser(ConversationInput.text("u1", "hello"))
        thread.append(agent("a1", "normal answer"))
        thread.append(agent("a2", "subtask answer"), sourceMessageId = "existing-a2")

        val messages = listOf(
            serverUser("u1", created = 10),
            serverAssistant("a1", parent = "u1", created = 11, completed = 12),
            serverUser("u2", created = 20, subtask = true),
            serverAssistant("a2", parent = "u2", created = 21, completed = 22),
        )

        thread.applyReplayMetadata(messages)

        val items = thread.items()
        val boundary = items.indexOfFirst { it is ConversationItem.System && it.id == "TURN-u2" }
        val subtaskAnswer = items.indexOfFirst { it.id == "a2" }
        assertTrue(boundary >= 0)
        assertTrue(boundary < subtaskAnswer)
        assertTrue((items[boundary] as ConversationItem.System).turnBoundary)
        assertEquals("existing-a2", thread.sourceMessageId("a2"))
    }

    @Test
    fun `subtask replay keeps live subagent bookkeeping for surviving items`() {
        val thread = ConversationThread("session-1")
        thread.upsertUser(ConversationInput.text("u1", "hello"))
        thread.append(
            ConversationItem.tool(
                ConversationItem.Assistant.ToolItem.Subagent(
                    native = SessionUpdate.ToolCall(
                        toolCallId = ToolCallId("1"),
                        title = "task",
                        kind = ToolKind.THINK,
                        status = ToolCallStatus.IN_PROGRESS,
                    ),
                ),
            ),
        )
        thread.subagentChildren["tool-1"] = "ses-child"
        thread.subagentStartedAtById["tool-1"] = 5_000
        thread.subagentModels["tool-1"] = "provider" to "model"
        thread.subagentChildren["tool-gone"] = "ses-gone"

        thread.applyReplayMetadata(
            listOf(
                serverUser("u1", created = 10),
                serverUser("u2", created = 20, subtask = true),
            ),
        )

        assertEquals("ses-child", thread.subagentChildren["tool-1"])
        assertEquals(5_000L, thread.subagentStartedAtById["tool-1"])
        assertEquals("provider" to "model", thread.subagentModels["tool-1"])
        assertNull(thread.subagentChildren["tool-gone"])
    }

    @Test
    fun `finish replay attributes aborted and parented errors to the right activity`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "hello"))
        val aborted = agent("a1", "partial", state = AssistantContentState.Streaming)
        thread.append(aborted)
        val parented = agent("a2", "", state = AssistantContentState.Streaming)
        thread.append(parented)

        val messages = listOf(
            serverUser("u1", created = 10),
            serverAssistant(
                "a1",
                parent = "u1",
                created = 11,
                completed = 12,
                errorName = "MessageAbortedError",
            ),
            serverUser("u2", created = 20, subtask = true),
            serverAssistant(
                "a2",
                parent = "u2",
                created = 21,
                completed = 22,
                errorName = "APIError",
                errorMessage = "failed",
            ),
        )

        thread.applyReplayMetadata(messages)
        thread.finishReplay(messages)

        assertTrue(aborted.interrupted)
        assertEquals("failed", parented.errorText)
    }

    @Test
    fun `finish replay attributes errors after compaction divider`() {
        val thread = ConversationThread("session-1")
        thread.append(newTurnBoundary("TURN-u1"))
        val aborted = agent("a1", "partial", state = AssistantContentState.Streaming)
        thread.append(aborted)

        val messages = listOf(
            serverUser("u1", created = 10, compaction = true),
            serverAssistant(
                "a1",
                parent = "u1",
                created = 11,
                completed = 12,
                errorName = "MessageAbortedError",
            ),
        )

        thread.applyReplayMetadata(messages)
        thread.finishReplay(messages)

        assertTrue(aborted.interrupted)
    }

    @Test
    fun `snapshot apply does not finalize while prompting`() {
        val thread = ConversationThread("session-1")
        thread.beginTurn("turn")
        val streaming = agent("a1", "partial", state = AssistantContentState.Streaming)
        thread.append(streaming)

        thread.applySnapshot(
            messages = listOf(streaming),
            replayMessages = listOf(
                serverUser("u1", created = 10),
                serverAssistant("a1", parent = "u1", created = 11, completed = 12),
            ),
        )

        assertTrue(streaming.state is AssistantContentState.Streaming)
    }

    @Test
    fun `snapshot apply finalizes replay metadata and origins in one commit`() {
        val thread = ConversationThread("session-1")
        val user = user("u1", "hello")
        val streaming = agent("a1", "partial", state = AssistantContentState.Streaming)

        thread.applySnapshot(
            messages = listOf(user, streaming),
            replayMessages = listOf(
                serverUser("u1", created = 10),
                serverAssistant("a1", parent = "u1", created = 11, completed = 12),
            ),
        )

        assertTrue(streaming.isComplete)
        assertEquals(12L, streaming.completedAt)
        assertEquals("u1", thread.sourceMessageId("u1"))
        assertEquals("a1", thread.sourceMessageId("a1"))
    }

    @Test
    fun `visible user prompts start separate activities`() {
        val thread = ConversationThread("session-1")

        thread.append(user("u1", "first"))
        thread.append(agent("a1", "answer"))
        thread.append(user("u2", "second"))
        thread.append(agent("a2", "answer", AssistantContentState.Streaming))

        assertEquals(2, thread.activities.size)
        assertEquals(listOf("u1"), thread.activities[0].inputs.map { it.id })
        assertEquals(listOf("u2"), thread.activities[1].inputs.map { it.id })
        assertEquals(ActivityState.Finished(ActivityResult.Completed), thread.activities[0].state)
        assertEquals(ActivityState.Running, thread.activities[1].state)
        assertEquals(thread.activities[1].id, thread.activeActivityId)
    }

    @Test
    fun `interaction activity follows the latest activity outside a prompted turn`() {
        val thread = ConversationThread("session-1")

        assertNull(thread.interactionActivityId())

        thread.append(user("u1", "question"))
        assertEquals(thread.activities.single().id, thread.interactionActivityId())
    }

    @Test
    fun `interaction activity is owned by the admitted prompted turn`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "question", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted

        assertTrue(thread.isPrompting)
        assertEquals(admitted.activityId, thread.interactionActivityId())
    }

    @Test
    fun `streaming chunks preserve activity and row identity`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "question"))
        thread.append(agent("a1", "hel", AssistantContentState.Streaming))
        val activityBefore = thread.activities.single()
        val itemsBefore = activityBefore.items.toList()
        val groupsBefore = groupMessages(itemsBefore)
        val agentBefore = activityBefore.items.first { it.id == "a1" }

        thread.mutateMessage("a1") {
            (it as? ConversationItem.Assistant.Text)?.appendText("lo")
        }

        val activityAfter = thread.activities.single()
        assertSame(activityBefore, activityAfter)
        assertSame(agentBefore, activityAfter.items.first { it.id == "a1" })
        assertEquals(itemsBefore, activityAfter.items.toList())
        assertEquals(groupsBefore, groupMessages(activityAfter.items.toList()))
        assertEquals("hello", agentBefore.text)
        assertEquals(ActivityState.Running, activityAfter.state)
        assertEquals(1, thread.activities.size)
    }

    @Test
    fun `activity tracks independent response and user interaction liveness`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "question"))
        val activity = thread.activities.single()

        activity.beginResponseWait(100)
        activity.beginUserInteraction(110)
        activity.beginUserInteraction(120)

        assertEquals(120, activity.lastActivityAt)
        assertEquals(2, activity.pendingUserInteractions.get())

        activity.endUserInteraction(130)
        activity.markActivity(140)

        assertEquals(1, activity.pendingUserInteractions.get())
        assertEquals(140, activity.lastActivityAt)

        activity.finish(ActivityResult.Completed, completedAt = 150)

        assertEquals(0, activity.pendingUserInteractions.get())
        assertTrue(activity.completedAt != null)
    }

    @Test
    fun `agent identity cannot be changed by content mutation`() {
        val thread = ConversationThread("session-1")
        val agent = ConversationItem.agent("agent-1", "start", AssistantContentState.Streaming)
        thread.append(agent)

        thread.mutateMessage("agent-1") {
            (it as ConversationItem.Assistant.Text).appendText("-more")
        }

        assertEquals("agent-1", agent.id)
        assertEquals("start-more", agent.text)
        assertEquals("agent-1", thread.activities.single().items.single().id)
    }

    @Test
    fun `tool updates keep the initial item subtype`() {
        val thread = ConversationThread("session-1")
        val generic = ConversationItem.tool(
            ToolItemTestFactory.create(
                id = "call-1",
                title = "Inspect",
                kind = ToolKind.SEARCH,
                status = ToolCallStatus.IN_PROGRESS,
            ),
        )
        thread.append(generic)
        val activityBefore = thread.activities.single()

        thread.reduceToolUpdate(
            generic.id,
            SessionUpdate.ToolCallUpdate(
                toolCallId = ToolCallId("call-1"),
                kind = ToolKind.READ,
                status = ToolCallStatus.COMPLETED,
                locations = listOf(
                    com.agentclientprotocol.model.ToolCallLocation(path = "/project/Main.kt"),
                ),
                _meta = JsonObject(mapOf("toolName" to JsonPrimitive("read"))),
            ),
        )

        assertSame(activityBefore, thread.activities.single())
        assertEquals(1, activityBefore.items.size)
        assertTrue(activityBefore.items.single() is ConversationItem.Assistant.ToolItem.Generic)
        assertEquals(generic.id, activityBefore.items.single().id)
    }

    @Test
    fun `tool output update does not replace the containing activity or row structure`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "run"))
        thread.append(
            ConversationItem.tool(
                ToolItemTestFactory.create(
                    id = "call-1",
                    title = "Run tests",
                    kind = ToolKind.EXECUTE,
                    status = ToolCallStatus.IN_PROGRESS,
                ),
            ),
        )
        val activityBefore = thread.activities.single()
        val itemsBefore = activityBefore.items.toList()
        val groupsBefore = groupMessages(itemsBefore)
        val toolBefore = activityBefore.items.first { it.id == "tool-call-1" }
        val activitiesBefore = thread.activities.toList()

        thread.reduceToolUpdate(
            "tool-call-1",
            SessionUpdate.ToolCallUpdate(
                toolCallId = ToolCallId("call-1"),
                status = ToolCallStatus.COMPLETED,
            ),
        )

        assertSame(activityBefore, thread.activities.single())
        assertEquals(activitiesBefore, thread.activities.toList())
        assertEquals(itemsBefore, activityBefore.items.toList())
        assertEquals(groupsBefore, groupMessages(activityBefore.items.toList()))
        assertSame(toolBefore, activityBefore.items.first { it.id == "tool-call-1" })
        assertEquals(ToolCallStatus.COMPLETED, toolBefore.toolCall()?.status())
    }

    @Test
    fun `tool output update recomposes only the target item boundary`() = runBlocking {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "run"))
        thread.append(
            ConversationItem.tool(
                ToolItemTestFactory.create(
                    id = "call-1",
                    title = "First",
                    kind = ToolKind.EXECUTE,
                    status = ToolCallStatus.IN_PROGRESS,
                ),
            ),
        )
        thread.append(
            ConversationItem.tool(
                ToolItemTestFactory.create(
                    id = "call-2",
                    title = "Second",
                    kind = ToolKind.EXECUTE,
                    status = ToolCallStatus.IN_PROGRESS,
                ),
            ),
        )
        val counts = RecompositionCounts()
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val pump = launch(coroutineContext + clock, start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val frames = launch {
            while (isActive) {
                delay(10)
                clock.sendFrame(System.nanoTime())
            }
        }
        val composition = androidx.compose.runtime.Composition(TestApplier(), recomposer, coroutineContext)
        composition.setContent { RecompositionHarness(thread, counts) }
        awaitCount { counts.itemCounts["tool-call-1"] == 1 && counts.itemCounts["tool-call-2"] == 1 }
        val rootBefore = counts.root
        val activityBefore = counts.activity
        val groupBefore = counts.group
        val adjacentBefore = counts.itemCounts.getValue("tool-call-2")

        thread.reduceToolUpdate(
            "tool-call-1",
            SessionUpdate.ToolCallUpdate(
                toolCallId = ToolCallId("call-1"),
                status = ToolCallStatus.COMPLETED,
            ),
        )
        awaitCount { counts.itemCounts["tool-call-1"] == 2 }
        delay(50)

        assertEquals(rootBefore, counts.root)
        assertEquals(activityBefore, counts.activity)
        assertEquals(groupBefore, counts.group)
        assertEquals(adjacentBefore, counts.itemCounts["tool-call-2"])
        composition.dispose()
        pump.cancel()
        frames.cancel()
        recomposer.close()
    }

    @Test
    fun `file edits update only the target edit boundary`() = runBlocking {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "edit"))
        thread.append(
            ConversationItem.tool(
                ToolItemTestFactory.create(
                    id = "call-1",
                    name = "edit",
                    title = "Edit",
                    kind = ToolKind.EDIT,
                    status = ToolCallStatus.IN_PROGRESS,
                ),
            ),
        )
        val counts = RecompositionCounts()
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val pump = launch(coroutineContext + clock, start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val frames = launch {
            while (isActive) {
                delay(10)
                clock.sendFrame(System.nanoTime())
            }
        }
        val composition = androidx.compose.runtime.Composition(TestApplier(), recomposer, coroutineContext)
        composition.setContent { RecompositionHarness(thread, counts) }
        awaitCount { counts.fileEditCounts["tool-call-1"] == 1 }
        val rootBefore = counts.root
        val activityBefore = counts.activity
        val groupBefore = counts.group
        val contentBefore = counts.itemCounts.getValue("tool-call-1")

        thread.setFileEdits(
            "tool-call-1",
            listOf(org.deveco.code.session.tool.ToolEditTracker.FileEdit("/Main.kt", 2, 1)),
        )
        awaitCount { counts.fileEditCounts["tool-call-1"] == 2 }
        delay(50)

        assertEquals(rootBefore, counts.root)
        assertEquals(activityBefore, counts.activity)
        assertEquals(groupBefore, counts.group)
        assertEquals(contentBefore, counts.itemCounts["tool-call-1"])
        composition.dispose()
        pump.cancel()
        frames.cancel()
        recomposer.close()
    }

    @Test
    fun `assistant updates follow the newly active prompt`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))
        thread.append(agent("a1", "first answer"))
        thread.append(user("u2", "second"))

        thread.append(agent("a2", "second answer", AssistantContentState.Streaming))

        assertEquals(
            listOf("a1"),
            thread.activities[0].items.filterIsInstance<ConversationItem.Assistant.Text>().map { it.id },
        )
        assertEquals(
            listOf("a2"),
            thread.activities[1].items.filterIsInstance<ConversationItem.Assistant.Text>().map { it.id },
        )
    }

    @Test
    fun `steer input joins the active activity`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))

        thread.append(user("u2", "steer"), PromptDelivery.STEER)
        thread.append(agent("a1", "continued"))

        assertEquals(1, thread.activities.size)
        assertEquals(listOf("u1", "u2"), thread.activities.single().inputs.map { it.id })
        assertEquals(PromptDelivery.STEER, thread.activities.single().inputs.last().delivery)
    }

    @Test
    fun `queued input waits in the thread and starts a later activity when promoted`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))
        thread.append(agent("a1", "first answer"))
        val queued = input("u2", "next", delivery = PromptDelivery.QUEUE)
        thread.queueInput(queued)

        assertEquals(listOf("u2"), thread.pendingPrompts.map { it.id })
        assertTrue(thread.promoteQueuedInput("u2", user("u2", "next")))

        assertTrue(thread.pendingPrompts.isEmpty())
        assertEquals(2, thread.activities.size)
        assertEquals(PromptDelivery.QUEUE, thread.activities.last().inputs.single().delivery)
    }

    @Test
    fun `internal user message does not start a new activity`() {
        val thread = ConversationThread("session-1")

        thread.append(user("u1", "visible"))
        thread.append(user("u2", "background notification", internalOnly = true))
        thread.append(agent("a1", "answer"))

        assertEquals(1, thread.activities.size)
        assertEquals(listOf("u1"), thread.activities.single().inputs.map { it.id })
        assertEquals(3, thread.activities.single().items.size)
    }

    @Test
    fun `interruption and failure map to terminal activity results`() {
        val interrupted = ConversationThread("interrupted")
        interrupted.append(user("u1", "question"))
        interrupted.append(agent("a1", "partial", AssistantContentState.Streaming))
        interrupted.mutateMessage("a1") {
            (it as? ConversationItem.Assistant.Text)
                ?.setState(AssistantContentState.Interrupted("cancelled"))
        }

        val failed = ConversationThread("failed")
        failed.append(user("u1", "question"))
        failed.append(agent("a1", "failed", AssistantContentState.Failed("request failed")))

        val cancelledResult =
            (interrupted.activities.single().state as ActivityState.Finished).result as ActivityResult.Cancelled
        assertEquals("cancelled", cancelledResult.error?.message)
        val failedResult =
            (failed.activities.single().state as ActivityState.Finished).result as ActivityResult.Failed
        assertEquals("request failed", failedResult.error.message)
    }

    @Test
    fun `thought and tool items can be the final activity state`() {
        val thought = ConversationThread("thought").apply {
            append(user("u1", "question"))
            append(ConversationItem.thought("t1", "reasoning", AssistantContentState.Streaming))
            mutateMessage("t1") {
                (it as ConversationItem.Assistant.Thought).setState(AssistantContentState.Completed)
            }
        }
        assertEquals(ActivityState.Finished(ActivityResult.Completed), thought.activities.single().state)

        val tool = ConversationThread("tool").apply {
            append(user("u1", "question"))
            append(
                ConversationItem.tool(
                    ToolItemTestFactory.create(status = ToolCallStatus.IN_PROGRESS),
                ),
            )
        }
        assertEquals(ActivityState.Running, tool.activities.single().state)
        tool.finishActivity(tool.activities.single().id, ActivityResult.Cancelled())
        assertEquals(ActivityState.Finished(ActivityResult.Cancelled()), tool.activities.single().state)
    }

    @Test
    fun `failed tool does not fail activity and model can continue successfully`() {
        val thread = ConversationThread("session-1").apply {
            append(user("u1", "question"))
            append(
                ConversationItem.tool(
                    ToolItemTestFactory.create(status = ToolCallStatus.FAILED),
                ),
            )
        }
        assertEquals(ActivityState.Running, thread.activities.single().state)

        thread.append(agent("a1", "recovered"))

        assertEquals(ActivityState.Finished(ActivityResult.Completed), thread.activities.single().state)
    }

    @Test
    fun `display status matches develop turn footer semantics`() {
        assertEquals(null, ActivityState.Running.displayStatusCode())
        assertEquals(null, ActivityState.Stopping.displayStatusCode())
        assertEquals(null, ActivityState.Finished(ActivityResult.Completed).displayStatusCode())
        assertEquals("stopped", ActivityState.Finished(ActivityResult.Cancelled()).displayStatusCode())
        assertEquals(
            "failed",
            ActivityState.Finished(ActivityResult.Failed(ActivityError(message = "failed"))).displayStatusCode(),
        )
        IncompleteReason.entries.forEach { reason ->
            assertEquals(
                "failed",
                ActivityState.Finished(ActivityResult.Incomplete(reason)).displayStatusCode(),
            )
        }
        assertEquals(null, ActivityState.Finished(ActivityResult.Unknown).displayStatusCode())
    }

    @Test
    fun `released stop returns activity to running before terminal callback`() {
        val thread = ConversationThread("session-1").apply {
            append(user("u1", "question"))
            append(agent("a1", "partial", AssistantContentState.Streaming))
        }
        thread.markActiveActivityStopping()
        assertEquals(ActivityState.Stopping, thread.activities.single().state)

        thread.releaseActiveActivityStopping()

        assertEquals(ActivityState.Running, thread.activities.single().state)
    }

    @Test
    fun `later terminal item state replaces a prior finished result`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "question"))
        thread.append(agent("a1", "partial", AssistantContentState.Streaming))
        val activityId = thread.activities.single().id
        thread.finishActivity(activityId, ActivityResult.Incomplete(IncompleteReason.MAX_TOKENS))

        thread.mutateMessage("a1") {
            (it as? ConversationItem.Assistant.Text)?.setState(AssistantContentState.Interrupted("cancelled"))
        }

        assertEquals(
            ActivityState.Finished(ActivityResult.Cancelled(ActivityError(message = "cancelled"))),
            thread.activities.single().state,
        )
    }

    @Test
    fun `replay rebuilds boundaries and terminal results`() {
        val thread = ConversationThread("session-1")
        thread.restore(
            listOf(
                user("u1", "visible"),
                user("u2", "background", internalOnly = true),
                agent("a1", "answer"),
                newTurnBoundary("TURN-u3"),
                agent("a2", "subtask answer"),
            ),
        )
        thread.finalizeRestoredActivities()

        assertEquals(2, thread.activities.size)
        assertEquals(listOf("u1"), thread.activities[0].inputs.map { it.id })
        assertTrue(thread.activities[0].items[1] is ConversationItem.User)
        assertTrue(
            thread.activities[1].items.first().let {
                (it as ConversationItem.System).turnBoundary
            },
        )
        assertEquals(ActivityState.Finished(ActivityResult.Completed), thread.activities[1].state)
        assertEquals(thread.activities[1].id, thread.activeActivityId)
    }

    @Test
    fun `clear resets all conversation-owned state`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "question"))
        thread.queueInput(input("u2", "queued", delivery = PromptDelivery.QUEUE))
        thread.addPermissionInteraction(
            PermissionInteraction(
                id = "permission-1",
                state = InteractionState.PENDING,
                title = "Permission",
                message = "Allow",
                options = emptyList(),
            ),
        )
        thread.addQuestionInteraction(
            QuestionInteraction(
                id = "question-2",
                state = InteractionState.PENDING,
                title = "Question",
                message = "Choose",
                fields = emptyList(),
                selections = mutableStateMapOf(),
            ),
        )
        thread.addSubagent(
            SubagentLink(
                id = "subagent-1",
                parentActivityId = thread.activities.single().id,
                anchorItemId = "tool-task-1",
                childThreadId = "child-session",
                mode = SubagentMode.BACKGROUND,
            ),
        )

        thread.clear()

        assertTrue(thread.activities.isEmpty())
        assertTrue(thread.pendingPrompts.isEmpty())
        assertTrue(thread.permissionInteractions.isEmpty())
        assertTrue(thread.questionInteractions.isEmpty())
        assertTrue(thread.subagents.isEmpty())
        assertNull(thread.activeActivityId)
    }

    @Test
    fun `subagent and interaction state remain independently observable`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "delegate"))
        val link = SubagentLink(
            id = "subagent-1",
            parentActivityId = thread.activities.single().id,
            anchorItemId = "tool-task-1",
            childThreadId = "child-session",
            mode = SubagentMode.BACKGROUND,
        )
        thread.addSubagent(link)
        thread.addPermissionInteraction(
            PermissionInteraction(
                id = "permission-1",
                state = InteractionState.PENDING,
                title = "Permission",
                message = "Allow",
                options = emptyList(),
                activityId = link.parentActivityId,
            ),
        )

        thread.updatePermissionInteraction("permission-1") { it.copy(state = InteractionState.ACCEPTED) }

        assertEquals("child-session", thread.subagents.values.single().childThreadId)
        assertEquals(InteractionState.ACCEPTED, thread.permissionInteractions.values.single().state)
        assertTrue(thread.questionInteractions.isEmpty())
        assertFalse(thread.items().isEmpty())
    }

    @Test
    fun `item index follows move removal replacement and restore`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))
        thread.append(agent("a1", "answer"))
        thread.append(agent("a2", "later"))

        assertTrue(thread.moveMessageToEnd("a1"))
        assertEquals("a2", thread.items()[1].id)
        assertEquals("a1", thread.items()[2].id)
        assertEquals("a1", thread.message("a1")?.id)

        thread.replaceMessageAt("a2", agent("a2", "replaced"))
        assertEquals("replaced", thread.message("a2")?.text)

        thread.removeMessage("a1")
        assertNull(thread.message("a1"))
        assertEquals("a2", thread.message("a2")?.id)

        thread.restore(listOf(user("u2", "restored"), agent("a3", "answer")))
        assertEquals("restored", thread.message("u2")?.text)
        assertEquals("answer", thread.message("a3")?.text)
        assertNull(thread.message("a2"))
    }

    @Test
    fun `user upsert reuses the replay message identity`() {
        val thread = ConversationThread("session-1")
        val first = ConversationInput.text(id = "USER-1", text = "first", createdAt = 1)
        val second = ConversationInput.text(id = "USER-1", text = "first second", createdAt = 2)

        thread.upsertUser(first)
        thread.upsertUser(second)

        assertEquals(1, thread.activities.size)
        assertEquals("first second", thread.message("USER-1")?.text)
        assertEquals(2L, thread.message("USER-1")?.createdAt)
    }

    @Test
    fun `user upsert by source message id replaces the same row`() {
        val thread = ConversationThread("session-1")
        thread.upsertUser(
            input = ConversationInput.text(id = "USER-1", text = "first", createdAt = 1),
            sourceMessageId = "m1",
        )
        val second = thread.upsertUser(
            input = ConversationInput.text(id = "USER-2", text = "second", createdAt = 2),
            sourceMessageId = "m1",
        )

        assertEquals(1, thread.items().count { it is ConversationItem.User })
        assertEquals(1, thread.activities.size)
        assertEquals("USER-1", second.id)
        assertEquals("second", thread.message("USER-1")?.text)
        assertEquals(1L, second.createdAt)
    }

    @Test
    fun `turn admission is owned by the thread`() {
        val thread = ConversationThread("session-1")
        val input = ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1)

        assertEquals(
            TurnRejectionReason.SESSION_NOT_READY,
            (thread.admitTurn(
                input,
                ready = false,
                memoryLimitReached = false,
            ) as TurnAdmissionResult.Rejected)
                .reason,
        )
        assertEquals(
            TurnRejectionReason.CONTEXT_LIMIT_REACHED,
            (thread.admitTurn(
                input,
                ready = true,
                memoryLimitReached = true,
            ) as TurnAdmissionResult.Rejected)
                .reason,
        )
        assertEquals(0, thread.sendTick)

        val admitted = thread.admitTurn(input, ready = true, memoryLimitReached = false)
            as TurnAdmissionResult.Accepted
        assertEquals(0, admitted.visibleUserTurnOrdinal)
        assertEquals("USER-1", thread.activity(admitted.activityId)?.userAnchorId)
        assertEquals(admitted.activityId, thread.activeActivityId)
        assertTrue(thread.isFirstUserActivity(admitted.activityId))
        assertTrue(thread.isPrompting)
        assertEquals(1, thread.sendTick)
        assertEquals(
            TurnRejectionReason.TURN_IN_PROGRESS,
            (thread.admitTurn(
                ConversationInput.text(id = "USER-2", text = "later", createdAt = 2),
                ready = true,
                memoryLimitReached = false,
            ) as TurnAdmissionResult.Rejected).reason,
        )
        assertEquals(1, thread.sendTick)
    }

    @Test
    fun `internal-only admission keeps an anchor without visible user content`() {
        val thread = ConversationThread("session-1")
        val firstVisible = thread.admitTurn(
            ConversationInput.text(id = "USER-visible", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        assertEquals(0, firstVisible.visibleUserTurnOrdinal)
        thread.settleTurn(firstVisible.activityId, ActivityResult.Completed, stopped = false)

        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-hidden", text = "/review", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
            internalOnly = true,
        ) as TurnAdmissionResult.Accepted
        val activity = requireNotNull(thread.activity(admitted.activityId))

        assertEquals("USER-hidden", activity.userAnchorId)
        assertTrue(activity.inputs.isEmpty())
        assertTrue((activity.items.single() as ConversationItem.User).internalOnly)
        assertEquals(null, admitted.visibleUserTurnOrdinal)
        assertEquals(null, thread.visibleUserTurnOrdinal(admitted.activityId))
        assertFalse(thread.isFirstUserActivity(admitted.activityId))
        assertTrue(thread.isPrompting)
        thread.settleTurn(admitted.activityId, ActivityResult.Cancelled(), stopped = true)

        val nextVisible = thread.admitTurn(
            ConversationInput.text(id = "USER-next", text = "next", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        assertEquals(1, nextVisible.visibleUserTurnOrdinal)
    }

    @Test
    fun `successful admission completes a lingering streaming thought`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))
        val thought = thread.appendThoughtChunk(messageId = null, chunk = "thinking")
        assertTrue(thought.state is AssistantContentState.Streaming)

        thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "next", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        )

        assertTrue(thought.state is AssistantContentState.Completed)
    }

    @Test
    fun `rejected admission leaves a streaming thought unchanged`() {
        val thread = ConversationThread("session-1")
        thread.append(user("u1", "first"))
        val thought = thread.appendThoughtChunk(messageId = null, chunk = "thinking")

        val result = thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "next", createdAt = 2),
            ready = false,
            memoryLimitReached = false,
        )

        assertTrue(result is TurnAdmissionResult.Rejected)
        assertTrue(thought.state is AssistantContentState.Streaming)
    }

    @Test
    fun `only the active turn generation can settle`() {
        val thread = ConversationThread("session-1")
        val first = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "first", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted

        assertTrue(thread.settleTurn(first.activityId, ActivityResult.Completed, stopped = false))
        assertFalse(thread.isPrompting)
        assertFalse(thread.settleTurn(first.activityId, ActivityResult.Failed(ActivityError("late")), stopped = false))
        assertTrue(thread.isCurrentTurnRecovery(first.activityId))

        thread.invalidateTurn()
        assertFalse(thread.isCurrentTurnRecovery(first.activityId))
        val second = thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "second", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        assertEquals(1, second.visibleUserTurnOrdinal)
        assertFalse(thread.isCurrentTurn(first.activityId))
        assertTrue(thread.isCurrentTurn(second.activityId))
    }

    @Test
    fun `a late canonical completion cannot revive a cancelled turn`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "stop me", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "partial", AssistantContentState.Interrupted()))
        assertTrue(
            thread.settleTurn(admitted.activityId, ActivityResult.Cancelled(), stopped = true),
        )

        val applied = thread.applyCanonicalTurnResult(
            activityId = admitted.activityId,
            result = ActivityResult.Completed,
            completedAt = 9,
        )

        assertFalse("canonical must not revive a cancelled turn", applied)
        val activity = requireNotNull(thread.activity(admitted.activityId))
        assertEquals(ActivityState.Finished(ActivityResult.Cancelled()), activity.state)
        val item = thread.items().single { it.id == "AGENT-1" } as ConversationItem.Assistant.Text
        assertTrue(item.interrupted)
    }

    @Test
    fun `a late canonical failure cannot overwrite a completed turn`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "answer"))
        assertTrue(
            thread.settleTurn(admitted.activityId, ActivityResult.Completed, stopped = false),
        )

        val applied = thread.applyCanonicalTurnResult(
            activityId = admitted.activityId,
            result = ActivityResult.Failed(ActivityError(name = "APIError")),
            completedAt = 9,
        )

        assertFalse("a delivered reply must not become a late error", applied)
        val activity = requireNotNull(thread.activity(admitted.activityId))
        assertEquals(ActivityState.Finished(ActivityResult.Completed), activity.state)
        val item = thread.items().single { it.id == "AGENT-1" } as ConversationItem.Assistant.Text
        assertEquals(AssistantContentState.Completed, item.state)
    }

    @Test
    fun `a durable rebuild may replace the terminal the transcript showed`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "answer"))
        thread.settleTurn(admitted.activityId, ActivityResult.Cancelled(), stopped = true)

        val applied = thread.applyCanonicalTurnResult(
            activityId = admitted.activityId,
            result = ActivityResult.Completed,
            completedAt = 9,
            allowTerminalChange = true,
        )

        assertTrue(applied)
        val activity = requireNotNull(thread.activity(admitted.activityId))
        assertEquals(ActivityState.Finished(ActivityResult.Completed), activity.state)
    }

    @Test
    fun `a snapshot fetched before a prompt cannot replace the live turn`() {
        val thread = ConversationThread("session-1")
        val previous = listOf<ConversationItem>()
        val plan = planSessionSnapshot(
            snapshot = listOf(serverUser("server-old", created = 1)),
            previousItems = previous,
        )
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "partial", AssistantContentState.Streaming))

        // The load snapshot lands after the prompt started; it predates the turn.
        val applied = thread.applySnapshot(
            messages = plan.merged,
            origins = plan.origins,
            finalize = false,
        )

        assertFalse("a pre-prompt snapshot must not replace the live turn", applied)
        assertTrue("a snapshot must not orphan the active turn", thread.isCurrentTurn(admitted.activityId))
        assertEquals(admitted.activityId, thread.activeActivityId)
        val streaming = thread.items().single { it.id == "AGENT-1" } as ConversationItem.Assistant.Text
        assertTrue(streaming.state is AssistantContentState.Streaming)
        assertTrue(
            thread.settleTurn(admitted.activityId, ActivityResult.Completed, stopped = false),
        )
        assertFalse(thread.isPrompting)

        // Once the turn settles the same reconciliation is allowed through.
        assertTrue(thread.applySnapshot(messages = plan.merged, origins = plan.origins, finalize = false))
    }

    @Test
    fun `a direct restore keeps the active turn when its activity survives`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "partial", AssistantContentState.Streaming))

        thread.restore(thread.items())

        assertTrue(thread.isCurrentTurn(admitted.activityId))
        assertEquals(admitted.activityId, thread.activeActivityId)
        assertTrue(thread.settleTurn(admitted.activityId, ActivityResult.Completed, stopped = false))
    }

    @Test
    fun `a direct restore clears a turn the rebuild dropped`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )

        thread.restore(emptyList())

        assertFalse(thread.isPrompting)
    }

    @Test
    fun `complete last agent appends a completed placeholder after thought-only turn`() {
        val thread = ConversationThread("session-1")
        thread.append(ConversationItem.thought("t1", "thinking", AssistantContentState.Streaming))

        assertTrue(thread.completeLastAgentMessage(durationMs = 50))

        val agent = thread.items().last() as ConversationItem.Assistant.Text
        assertTrue(agent.state is AssistantContentState.Completed)
    }

    @Test
    fun `mark last agent interrupted appends placeholder when no agent exists`() {
        val thread = ConversationThread("session-1")

        val item = thread.markLastAgentInterrupted() ?: error("expected interrupted placeholder")

        assertTrue(item.state is AssistantContentState.Interrupted)
    }

    @Test
    fun `mark last agent with error appends failed placeholder when requested`() {
        val thread = ConversationThread("session-1")

        val item = thread.markLastAgentWithError("boom", appendPlaceholder = true)
            ?: error("expected failed placeholder")

        assertTrue(item.state is AssistantContentState.Failed)
        assertTrue(item.text.isEmpty())
    }

    @Test
    fun `credit exhaustion without output appends only the card and reports its type`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted

        thread.showCreditExhaustedForTurn(
            null,
            errorText = "积分已耗尽，充值后可继续使用",
            cloudMessage = "您的AI积分不足，请领取权益后重试",
        )

        val card = thread.items().single(::isCreditExhaustedItem)
        assertTrue(card is ConversationItem.System)
        assertTrue(card.id.startsWith(PROVISIONAL_ERROR_ID_PREFIX))
        assertEquals("您的AI积分不足，请领取权益后重试", card.text)
        assertTrue(thread.items().none { it is ConversationItem.Assistant.Text })
        assertEquals(
            ActivityState.Finished(
                ActivityResult.Failed(
                    ActivityError(
                        message = "您的AI积分不足，请领取权益后重试",
                        type = CREDIT_INSUFFICIENT_ERROR_TYPE,
                    ),
                ),
            ),
            thread.activity(admitted.activityId)?.state,
        )
    }

    @Test
    fun `composer credit notice follows only the latest user turn`() {
        val thread = ConversationThread("session-1")
        assertNull(thread.latestTurnCreditExhaustionNotice())

        val first = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.showCreditExhaustedForTurn(
            null,
            errorText = "积分已耗尽，充值后可继续使用",
            cloudMessage = "您的AI积分不足，请领取权益后重试",
        )
        assertEquals(
            "您的AI积分不足，请领取权益后重试",
            thread.latestTurnCreditExhaustionNotice()?.message,
        )

        thread.settleTurn(
            first.activityId,
            ActivityResult.Failed(
                ActivityError(
                    message = "您的AI积分不足，请领取权益后重试",
                    type = CREDIT_INSUFFICIENT_ERROR_TYPE,
                ),
            ),
            stopped = false,
        )
        thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "try again", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        )
        assertNull(thread.latestTurnCreditExhaustionNotice())
    }

    @Test
    fun `credit exhaustion with generated text uses the assistant footer only`() {
        val thread = ConversationThread("session-1")
        val admitted = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.append(agent("AGENT-1", "partial answer", AssistantContentState.Streaming))

        thread.showCreditExhaustedForTurn(null, "积分已耗尽，充值后可继续使用")

        val assistant = thread.items().filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals("partial answer", assistant.text)
        assertTrue(assistant.state is AssistantContentState.Failed)
        assertTrue(assistant.creditExhausted)
        assertTrue(thread.items().none(::isCreditExhaustedItem))
        assertEquals(
            "积分已耗尽，充值后可继续使用",
            thread.latestTurnCreditExhaustionNotice()?.message,
        )
        assertEquals(
            ActivityState.Finished(
                ActivityResult.Failed(
                    ActivityError(
                        message = "积分已耗尽，充值后可继续使用",
                        type = CREDIT_INSUFFICIENT_ERROR_TYPE,
                    ),
                ),
            ),
            thread.activity(admitted.activityId)?.state,
        )
    }

    @Test
    fun `credit exhaustion reuses a completed answer footer instead of adding a card`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.append(agent("AGENT-1", "finished answer"))

        thread.showCreditExhaustedForTurn(null, "积分已耗尽，充值后可继续使用")

        val assistant = thread.items().filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertTrue(assistant.state is AssistantContentState.Failed)
        assertTrue(assistant.creditExhausted)
        assertTrue(thread.items().none(::isCreditExhaustedItem))
    }

    @Test
    fun `credit exhaustion removes an empty generic failure placeholder`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.append(
            agent(
                "AGENT-1",
                "",
                AssistantContentState.Failed("generation failed"),
            ),
        )

        thread.showCreditExhaustedForTurn(null, "积分已耗尽，充值后可继续使用")

        assertTrue(thread.items().none { it is ConversationItem.Assistant.Text })
        assertEquals(1, thread.items().count(::isCreditExhaustedItem))
    }

    @Test
    fun `credit exhaustion replaces an empty credit failure placeholder with the card`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.markLastAgentWithError(
            errorText = "积分不足，请领取后重试",
            appendPlaceholder = true,
            errorType = CREDIT_INSUFFICIENT_ERROR_TYPE,
        )

        thread.showCreditExhaustedForTurn(null, "积分不足，请领取后重试")

        assertTrue(thread.items().none { it is ConversationItem.Assistant.Text })
        assertEquals(1, thread.items().count(::isCreditExhaustedItem))
    }

    @Test
    fun `credit exhaustion with a prior system card and empty placeholder keeps only the card`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.append(
            ConversationItem.system(
                id = "${PROVISIONAL_ERROR_ID_PREFIX}card",
                title = "System",
                text = "您的AI积分不足，请领取权益后重试",
                creditExhausted = true,
            ),
        )
        thread.markLastAgentWithError(
            errorText = "积分不足，请领取后重试",
            appendPlaceholder = true,
            errorType = CREDIT_INSUFFICIENT_ERROR_TYPE,
        )

        thread.showCreditExhaustedForTurn(null, "积分不足，请领取后重试")

        assertTrue(thread.items().none { it is ConversationItem.Assistant.Text })
        assertEquals(1, thread.items().count(::isCreditExhaustedItem))
    }

    @Test
    fun `credit exhaustion with output removes a card rendered before the footer`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.append(agent("AGENT-1", "partial answer", AssistantContentState.Streaming))
        thread.append(
            ConversationItem.system(
                id = "${PROVISIONAL_ERROR_ID_PREFIX}card",
                title = "System",
                text = "您的AI积分不足，请领取权益后重试",
                creditExhausted = true,
            ),
        )

        thread.showCreditExhaustedForTurn(null, "积分不足，请领取后重试")

        val assistant = thread.items().filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertTrue(assistant.creditExhausted)
        assertTrue(thread.items().none(::isCreditExhaustedItem))
    }

    @Test
    fun `credit exhaustion removes a generic no-response row from the same turn`() {
        val thread = ConversationThread("session-1")
        thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "hello", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        )
        thread.append(
            ConversationItem.system(
                id = "${PROVISIONAL_ERROR_ID_PREFIX}no-response",
                title = "System",
                text = "No response received",
            ),
        )

        thread.showCreditExhaustedForTurn(null, "积分不足，请领取后重试")

        val card = thread.items().single(::isCreditExhaustedItem)
        assertEquals("积分不足，请领取后重试", card.text)
    }

    @Test
    fun `credit exhaustion keeps a card from an earlier turn`() {
        val thread = ConversationThread("session-1")
        val first = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "first", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.showCreditExhaustedForTurn(null, "first credit error")
        thread.settleTurn(first.activityId, ActivityResult.Failed(ActivityError(message = "first credit error")), false)

        thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "second", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        )
        thread.showCreditExhaustedForTurn(null, "second credit error")

        val cards = thread.items().filter(::isCreditExhaustedItem)
        assertEquals(2, cards.size)
        assertEquals(listOf("first credit error", "second credit error"), cards.map { it.text })
    }

    @Test
    fun `late credit read-back does not leak into the next turn`() {
        val thread = ConversationThread("session-1")
        val first = thread.admitTurn(
            ConversationInput.text(id = "USER-1", text = "first", createdAt = 1),
            ready = true,
            memoryLimitReached = false,
        ) as TurnAdmissionResult.Accepted
        thread.settleTurn(first.activityId, ActivityResult.Completed, false)
        thread.admitTurn(
            ConversationInput.text(id = "USER-2", text = "second", createdAt = 2),
            ready = true,
            memoryLimitReached = false,
        )

        assertNull(thread.showCreditExhaustedForTurn(first.activityId, "late credit error"))
        assertTrue(thread.items().none(::isCreditExhaustedItem))
    }

    @Test
    fun `failed thought-only turn appends failed placeholder instead of completed`() {
        val thread = ConversationThread("session-1")
        thread.append(ConversationItem.thought("t1", "thinking", AssistantContentState.Streaming))

        assertFalse(thread.completeLastAgentMessage(durationMs = 50, appendPlaceholder = false))
        val item = thread.markLastAgentWithError("boom", appendPlaceholder = true)
            ?: error("expected failed placeholder")

        val agent = thread.items().last() as ConversationItem.Assistant.Text
        assertTrue(agent.state is AssistantContentState.Failed)
        assertSame(item, agent)
    }

    private fun user(id: String, text: String, internalOnly: Boolean = false) = ConversationItem.user(
        id = id,
        text = text,
        internalOnly = internalOnly,
    )

    private fun input(id: String, text: String, delivery: PromptDelivery) = ConversationInput.fromPrompt(
        id = id,
        prompt = org.deveco.code.session.model.prompt.Prompt(
            listOf(org.deveco.code.session.model.prompt.PromptPart.Text(text)),
        ),
        delivery = delivery,
        createdAt = 1,
    )

    private fun agent(id: String, text: String, state: AssistantContentState = AssistantContentState.Completed) =
        ConversationItem.agent(id = id, text = text, state = state)

    private fun serverUser(
        id: String,
        created: Long,
        subtask: Boolean = false,
        compaction: Boolean = false,
    ) = DevEcoHttpApi.SessionMessageTime(
        id = id,
        role = "user",
        createdAt = created,
        completedAt = created,
        hasSubtaskPart = subtask,
        hasCompactionPart = compaction,
        parts = if (subtask || compaction) emptyList() else listOf(serverTextPart(id)),
    )

    private fun serverAssistant(
        id: String,
        parent: String?,
        created: Long,
        completed: Long,
        errorName: String? = null,
        errorMessage: String? = null,
    ) = DevEcoHttpApi.SessionMessageTime(
        id = id,
        role = "assistant",
        createdAt = created,
        completedAt = completed,
        errorName = errorName,
        errorMessage = errorMessage,
        parentID = parent,
    )

    private fun serverTextPart(messageId: String) = DevEcoHttpApi.SessionPart(
        id = "$messageId-text",
        messageID = messageId,
        type = "text",
        data = buildJsonObject {
            put("type", "text")
            put("text", "hello")
        },
    )
}

private class RecompositionCounts {
    var root: Int = 0
    var activity: Int = 0
    var group: Int = 0
    val itemCounts = mutableMapOf<String, Int>()
    val fileEditCounts = mutableMapOf<String, Int>()
}

private class TestApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit

    override fun insertBottomUp(index: Int, instance: Unit) = Unit

    override fun remove(index: Int, count: Int) = Unit

    override fun move(from: Int, to: Int, count: Int) = Unit

    override fun onClear() = Unit
}

@Composable
private fun RecompositionHarness(thread: ConversationThread, counts: RecompositionCounts) {
    SideEffect { counts.root++ }
    thread.activities.toList().forEach { activity ->
        key(activity.id) {
            SideEffect { counts.activity++ }
            val groups by remember(activity) {
                derivedStateOf {
                    groupMessages(activity.items.toList())
                        .filterNot { (it.parent as? ConversationItem.System)?.turnBoundary == true }
                }
            }
            groups.forEach { group ->
                key(group.parent.id) {
                    SideEffect { counts.group++ }
                    ItemContentBoundary(group.parent, counts)
                    group.children.forEach { child ->
                        ItemContentBoundary(child, counts)
                    }
                }
            }
        }
    }
}

@Composable
private fun ItemContentBoundary(item: ConversationItem, counts: RecompositionCounts) {
    SideEffect { counts.itemCounts[item.id] = counts.itemCounts.getOrDefault(item.id, 0) + 1 }
    item.text
    FileEditBoundary(item, counts)
}

@Composable
private fun FileEditBoundary(item: ConversationItem, counts: RecompositionCounts) {
    SideEffect { counts.fileEditCounts[item.id] = counts.fileEditCounts.getOrDefault(item.id, 0) + 1 }
    (item as? ConversationItem.Assistant.ToolItem.FileMutation)?.fileEdits?.size
}

private suspend fun awaitCount(predicate: () -> Boolean) {
    withTimeout(2_000) {
        while (!predicate()) delay(10)
    }
}
