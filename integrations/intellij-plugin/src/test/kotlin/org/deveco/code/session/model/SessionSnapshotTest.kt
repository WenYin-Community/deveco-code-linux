package org.deveco.code.session.model

import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.SystemRole
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.model.conversation.locations
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.model.conversation.turnFooterAnchors
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.devecoContextUri
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SessionSnapshotTest {

    @Test
    fun `snapshot preserves a local tool missing from durable messages`() {
        val tool = ToolItemTestFactory.create(
            id = "tool-local-missing",
            kind = ToolKind.THINK,
            status = ToolCallStatus.COMPLETED,
        )
        val snapshot = listOf(
            user("u1", 10),
            assistant("a1", "u1", 20, 30, parts = listOf(text("p1", "a1", "reply"))),
        )

        val plan = planSessionSnapshot(snapshot = snapshot, previousItems = listOf(tool))

        assertEquals(1, plan.merged.count { it is ConversationItem.User })
        assertEquals(1, plan.merged.count { it is ConversationItem.Assistant.Text })
        assertEquals(listOf(tool.id), plan.merged.filterIsInstance<ToolItem>().map { it.id })
    }

    @Test
    fun `aborted assistant without parts still renders an interrupted turn`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "MessageAbortedError",
                    errorMessage = "aborted",
                ),
            ),
        )

        val agent = rendered.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals("a1", agent.id)
        assertTrue(agent.interrupted)
        assertEquals(null, agent.errorText)
        assertEquals(30L, agent.completedAt)
    }

    @Test
    fun `terminal failure without parts restores failed footer reason`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                ),
            ),
        )

        val agent = rendered.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals("APIError", agent.errorText)
        assertTrue(agent.isComplete)
    }

    @Test
    fun `credit exhaustion without text keeps a durable card after snapshot reconciliation`() {
        val previous = listOf(
            ConversationItem.user("USER-live", "prompt"),
            ConversationItem.system("PROVISIONAL-ERROR-ordinary", "System", "ordinary error"),
            ConversationItem.system(
                "${PROVISIONAL_ERROR_ID_PREFIX}1",
                "System",
                MyMessageBundle.message("session.error.creditExhausted"),
            ),
        )
        val rendered = renderSessionSnapshot(
            snapshot = listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "积分已耗尽，请充值后继续使用 (insufficient_credit)",
                ),
            ),
            localUsers = previous.take(1),
            previousItems = previous,
        )

        val merged = mergeSnapshotItems(rendered, previous, snapshotLocalSystemRows(previous))

        val creditCards = merged.filter(::isCreditExhaustedItem)
        assertEquals(1, creditCards.size)
        assertEquals("${SNAPSHOT_SYSTEM_ID_PREFIX}a1", creditCards.single().id)
        assertEquals(MyMessageBundle.message("session.error.creditExhausted"), creditCards.single().text)
    }

    @Test
    fun `legacy localized credit notice keeps the card without treating it as cloud text`() {
        val localized = MyMessageBundle.message("session.error.creditExhausted")
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = localized,
                ),
            ),
        )

        val card = rendered.single(::isCreditExhaustedItem) as ConversationItem.System
        assertFalse(card.creditExhausted)
        assertEquals(localized, card.text)
    }

    @Test
    fun `provisional credit card survives an early snapshot without the error`() {
        val previous = listOf(
            ConversationItem.user("USER-live", "prompt"),
            ConversationItem.system(
                "${PROVISIONAL_ERROR_ID_PREFIX}1",
                "System",
                MyMessageBundle.message("session.error.creditExhausted"),
            ),
        )
        val rendered = renderSessionSnapshot(listOf(user("u1", 10)), localUsers = previous.take(1))

        val merged = mergeSnapshotItems(rendered, previous, snapshotLocalSystemRows(previous))

        assertEquals(1, merged.count(::isCreditExhaustedItem))
        assertTrue(merged.none { it.id == "PROVISIONAL-ERROR-ordinary" })
        assertEquals("${PROVISIONAL_ERROR_ID_PREFIX}1", merged.single(::isCreditExhaustedItem).id)
    }

    @Test
    fun `durable credit card replaces its provisional counterpart`() {
        val previous = listOf(
            ConversationItem.system(
                "${PROVISIONAL_ERROR_ID_PREFIX}1",
                "System",
                MyMessageBundle.message("session.error.creditExhausted"),
            ),
        )
        val rendered = listOf(
            ConversationItem.system(
                "${SNAPSHOT_SYSTEM_ID_PREFIX}a1",
                "System",
                MyMessageBundle.message("session.error.creditExhausted"),
            ),
        )

        val merged = mergeSnapshotItems(rendered, previous, snapshotLocalSystemRows(previous))

        assertEquals(listOf("${SNAPSHOT_SYSTEM_ID_PREFIX}a1"), merged.filter(::isCreditExhaustedItem).map { it.id })
    }

    @Test
    fun `credit exhaustion after partial output stays on the assistant footer`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "积分已耗尽，请充值后继续使用 (insufficient_credit)",
                    parts = listOf(text("p1", "a1", "partial answer")),
                ),
            ),
        )

        assertEquals(0, rendered.count(::isCreditExhaustedItem))
        val agent = rendered.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals("partial answer", agent.text)
        assertTrue(isCreditExhaustedError(agent.errorText))
    }

    @Test
    fun `structured credit error after partial output keeps the footer card`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "积分不足，请领取后重试",
                    errorType = "CreditInsufficient",
                    parts = listOf(text("p1", "a1", "partial answer")),
                ),
            ),
        )

        assertEquals(0, rendered.count(::isCreditExhaustedItem))
        val agent = rendered.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals("partial answer", agent.text)
        assertTrue(agent.creditExhausted)
        assertTrue(isCreditExhaustedError(agent.errorText, agent.creditExhausted))

        val status = turnFooterAnchors(groupMessages(rendered)).terminalStatusByAnchorId.getValue("a1")
        assertTrue(status.creditExhausted)
        assertEquals("积分不足，请领取后重试", status.creditMessage)
    }

    @Test
    fun `real credit error without output restores a durable card with the cloud message`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "积分不足，请领取后重试",
                    errorType = "CreditInsufficient",
                ),
            ),
        )

        val card = rendered.single(::isCreditExhaustedItem)
        assertEquals("积分不足，请领取后重试", card.text)
    }

    @Test
    fun `CreditExhausted type without the legacy marker still restores the friendly card`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "账户额度状态异常，请稍后再试",
                    errorType = "CreditExhausted",
                ),
            ),
        )

        // The structured type decides, so the marker-less cloud text becomes the
        // card body instead of leaking as a generic error line.
        val card = rendered.single(::isCreditExhaustedItem) as ConversationItem.System
        assertTrue(card.creditExhausted)
        assertEquals("账户额度状态异常，请稍后再试", card.text)
        assertNull(localizedCreditExhaustedError(card.text))
    }

    @Test
    fun `code-only credit failure restores the localized card`() {
        // A body that only carries `error.code` normalizes to the canonical type; the
        // gateway's canonical English summary must not become the card text.
        assertEquals(
            "CreditInsufficient",
            DevEcoHttpApi.gatewayErrorType("""{"error":{"code":"insufficient_credit"}}"""),
        )
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = 30,
                    errorName = "APIError",
                    errorMessage = "AI credits are unavailable",
                    errorType = "CreditInsufficient",
                ),
            ),
        )

        val card = rendered.single(::isCreditExhaustedItem) as ConversationItem.System
        assertTrue(card.creditExhausted)
        assertEquals(MyMessageBundle.message("session.error.creditExhausted"), card.text)
    }

    @Test
    fun `durable credit card removes a live generic failure placeholder from the same turn`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 10)
        val liveError = ConversationItem.agent(
            id = "AGENT-live",
            text = "",
            state = AssistantContentState.Failed("积分不足，请领取后重试"),
            createdAt = 30,
            completedAt = 30,
        )
        val snapshot = listOf(
            user("u1", 10),
            assistant(
                id = "a1",
                parentID = "u1",
                created = 20,
                completed = 30,
                errorName = "APIError",
                errorMessage = "积分不足，请领取后重试",
                errorType = "CreditInsufficient",
            ),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = listOf(localUser, liveError),
            previousOrigins = mapOf(localUser.id to "u1"),
        )

        assertEquals(1, plan.merged.count(::isCreditExhaustedItem))
        assertTrue(plan.merged.none { it is ConversationItem.Assistant.Text && it.errorText != null })
    }

    @Test
    fun `durable credit card removes a live placeholder without origin mapping`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 10)
        val liveError = ConversationItem.agent(
            id = "AGENT-live",
            text = "",
            state = AssistantContentState.Failed("积分不足，请领取后重试"),
            createdAt = 30,
            completedAt = 30,
        )
        val snapshot = listOf(
            user("u1", 10),
            assistant(
                id = "a1",
                parentID = "u1",
                created = 20,
                completed = 30,
                errorName = "APIError",
                errorMessage = "积分不足，请领取后重试",
                errorType = "CreditInsufficient",
            ),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = listOf(localUser, liveError),
        )

        assertEquals(1, plan.merged.count(::isCreditExhaustedItem))
        assertTrue(plan.merged.none { it is ConversationItem.Assistant.Text && it.errorText != null })
    }

    @Test
    fun `assistant credit footer replaces a live credit card from the same turn`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 10)
        val liveCard = ConversationItem.system(
            id = "PROVISIONAL-ERROR-live",
            title = "System",
            text = "积分不足，请领取后重试",
            creditExhausted = true,
            createdAt = 30,
        )
        val snapshot = listOf(
            user("u1", 10),
            assistant(
                id = "a1",
                parentID = "u1",
                created = 20,
                completed = 30,
                errorName = "APIError",
                errorMessage = "积分不足，请领取后重试",
                errorType = "CreditInsufficient",
                parts = listOf(text("p1", "a1", "partial answer")),
            ),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = listOf(localUser, liveCard),
            previousOrigins = mapOf(localUser.id to "u1"),
        )

        assertEquals(0, plan.merged.count(::isCreditExhaustedItem))
        val agent = plan.merged.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertTrue(agent.creditExhausted)
        assertEquals("partial answer", agent.text)
    }

    @Test
    fun `credit card does not remove a generic failure from another turn`() {
        val firstUser = ConversationItem.user("USER-a", "first", createdAt = 10)
        val firstError = ConversationItem.agent(
            id = "AGENT-a",
            text = "",
            state = AssistantContentState.Failed("network failed"),
            createdAt = 20,
            completedAt = 20,
        )
        val secondUser = ConversationItem.user("USER-b", "second", createdAt = 30)
        val snapshot = listOf(
            user("u1", 10),
            user("u2", 30),
            assistant(
                id = "a2",
                parentID = "u2",
                created = 40,
                completed = 50,
                errorName = "APIError",
                errorMessage = "积分不足，请领取后重试",
                errorType = "CreditInsufficient",
            ),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = listOf(firstUser, firstError, secondUser),
            previousOrigins = mapOf(firstUser.id to "u1", secondUser.id to "u2"),
        )

        assertEquals(
            1,
            plan.merged.count { it is ConversationItem.Assistant.Text && it.errorText == "network failed" },
        )
        assertEquals(1, plan.merged.count(::isCreditExhaustedItem))
    }

    @Test
    fun `mid-stream assistant snapshot stays streaming`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    id = "a1",
                    parentID = "u1",
                    created = 20,
                    completed = null,
                    parts = listOf(text("p1", "a1", "still streaming")),
                ),
            ),
        )

        val agent = rendered.filterIsInstance<ConversationItem.Assistant.Text>().single()
        assertEquals(AssistantContentState.Streaming, agent.state)
        assertEquals(0L, agent.completedAt)
        println("EVIDENCE PR1811-V2-SNAP-04 state=${agent.state} completedAt=${agent.completedAt}")
    }

    @Test
    fun `a stale snapshot cannot regress a finished tool call`() {
        val completed = planSessionSnapshot(toolSnapshot("completed"), previousItems = emptyList())
        val stale = planSessionSnapshot(toolSnapshot("pending"), previousItems = completed.merged)

        val afterCompleted = completed.merged.filterIsInstance<ToolItem>().single()
        val afterStale = stale.merged.filterIsInstance<ToolItem>().single()

        assertEquals(ToolCallStatus.COMPLETED, afterCompleted.native.status)
        assertEquals(
            "a late pending snapshot must not reopen a finished call",
            ToolCallStatus.COMPLETED,
            afterStale.native.status,
        )
        println("EVIDENCE PR1811-V2-SNAP-15 status=${afterStale.native.status}")
    }

    @Test
    fun `assistant message is ordered by parent rather than delayed creation time`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                user("u2", 20),
                assistant("a1", "u1", 30, 40, parts = listOf(text("p1", "a1", "answer one"))),
                assistant("a2", "u2", 25, 35, parts = listOf(text("p2", "a2", "answer two"))),
            ),
        )

        assertEquals(listOf("USER-u1", "a1", "USER-u2", "a2"), rendered.map { it.id })
    }

    @Test
    fun `parentless assistant keeps chronological order before a later parented assistant`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant("early", null, 20, 21, parts = listOf(text("p1", "early", "early answer"))),
                assistant("late", "u1", 30, 31, parts = listOf(text("p2", "late", "late answer"))),
            ),
        )

        assertEquals(listOf("USER-u1", "early", "late"), rendered.map { it.id })
        assertEquals(
            listOf("early answer", "late answer"),
            rendered.filterIsInstance<ConversationItem.Assistant.Text>().map { it.text },
        )
    }

    @Test
    fun `parentless assistant between users stays with the earlier turn`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                user("u2", 30),
                assistant("early", null, 20, 21, parts = listOf(text("p1", "early", "early answer"))),
                assistant("late", "u2", 40, 41, parts = listOf(text("p2", "late", "late answer"))),
            ),
        )

        assertEquals(listOf("USER-u1", "early", "USER-u2", "late"), rendered.map { it.id })
    }

    @Test
    fun `live to snapshot handover preserves parentless assistant order`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 10)
        val early = ConversationItem.agent("early", "early answer", createdAt = 20, completedAt = 21)
        val late = ConversationItem.agent("late", "late answer", createdAt = 30, completedAt = 31)
        val plan = planSessionSnapshot(
            snapshot = listOf(
                user("u1", 10),
                assistant("early", null, 20, 21, parts = listOf(text("p1", "early", "early answer"))),
                assistant("late", "u1", 30, 31, parts = listOf(text("p2", "late", "late answer"))),
            ),
            previousItems = listOf(localUser, early, late),
            previousOrigins = mapOf(localUser.id to "u1"),
        )

        assertEquals(
            listOf("early answer", "late answer"),
            plan.merged.filterIsInstance<ConversationItem.Assistant.Text>().map { it.text },
        )
    }

    @Test
    fun `assistant parts keep their durable reasoning text and tool order`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    "a1",
                    "u1",
                    20,
                    40,
                    parts = listOf(
                        reasoning("reason-1", "a1", "first thought"),
                        text("text-1", "a1", "first answer"),
                        reasoning("reason-2", "a1", "second thought"),
                        text("text-2", "a1", "second answer"),
                    ),
                ),
            ),
        )

        assertEquals(
            listOf("thought-a1", "a1", "thought-a1-reason-2", "agent-a1-text-2"),
            rendered.drop(1).map { it.id },
        )
        assertTrue(rendered[1] is ConversationItem.Assistant.Thought)
        assertTrue(rendered[2] is ConversationItem.Assistant.Text)
        assertTrue(rendered[3] is ConversationItem.Assistant.Thought)
        assertTrue(rendered[4] is ConversationItem.Assistant.Text)
    }

    @Test
    fun `synthetic user rows do not shift visible prompt decorations`() {
        val attachment = PromptPart.Image("/tmp/diagram.png", "diagram.png", "image/png")
        val rendered = renderSessionSnapshot(
            snapshot = listOf(
                user("u1", 10, "first"),
                user(
                    "internal",
                    20,
                    parts = listOf(
                        text("internal-part", "internal", "background notification", synthetic = true),
                    ),
                ),
                user("u2", 30, "second"),
            ),
            originalTexts = mapOf(0 to "original first", 1 to "original second"),
            attachments = mapOf(0 to listOf(attachment)),
        )

        val visibleUsers = rendered.filterIsInstance<ConversationItem.User>().filterNot { it.internalOnly }
        assertEquals(listOf("original first", "original second"), visibleUsers.map { it.text })
        assertEquals(listOf(attachment), visibleUsers.first().attachments)
        val internal = rendered.filterIsInstance<ConversationItem.User>().single { it.id == "USER-internal" }
        assertTrue(internal.internalOnly)
        assertEquals(
            "background notification",
            internal.input.prompt.parts.filterIsInstance<PromptPart.Text>().single().text,
        )
    }

    @Test
    fun `snapshot reuses live ids for user and first reasoning segment`() {
        val localUser = ConversationItem.user("USER-live", "prompt")
        val rendered = renderSessionSnapshot(
            snapshot = listOf(
                user("u1", 10),
                assistant(
                    "a1",
                    "u1",
                    20,
                    30,
                    parts = listOf(
                        reasoning("reason-1", "a1", "thinking"),
                        text("text-1", "a1", "answer"),
                    ),
                ),
            ),
            localUsers = listOf(localUser),
        )

        assertEquals(listOf("USER-live", "thought-a1", "a1"), rendered.map { it.id })
    }

    @Test
    fun `mention context attachments restore their display title`() {
        val uri = devecoContextUri("task", "ses_target", "简单问候")
        val resource = DevEcoHttpApi.SessionPart(
            id = "resource",
            messageID = "u1",
            type = "text",
            data = buildJsonObject {
                put("type", "text")
                put("text", "<deveco_chat_session_references/>")
                putJsonObject("metadata") {
                    putJsonObject("deveco") { put("uri", uri) }
                }
            },
        )

        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, parts = listOf(resource))),
        )

        val attachment = rendered.filterIsInstance<ConversationItem.User>().single().attachments.single()
        assertEquals("简单问候", attachment.promptName())
    }

    @Test
    fun `snapshot matches the local user by source message id`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 5)
        val projection = renderSessionSnapshotWithOrigins(
            snapshot = listOf(user("u1", 10)),
            localUsers = listOf(localUser),
            localOrigins = mapOf("USER-live" to "u1"),
        )

        val users = projection.items.filterIsInstance<ConversationItem.User>()
        assertEquals(1, users.size)
        assertEquals("USER-live", users.single().id)
        assertEquals("u1", projection.origins["USER-live"])
    }

    @Test
    fun `source matched local user wins over a different ordinal`() {
        val localAttachment = PromptPart.Image("/tmp/local.png", "local.png", "image/png")
        val ordinalAttachment = PromptPart.Image("/tmp/ordinal.png", "ordinal.png", "image/png")
        val localUser = ConversationItem.user(
            input = ConversationInput.fromPrompt(
                id = "USER-local",
                prompt = Prompt(listOf(PromptPart.Text("local second"), localAttachment)),
                createdAt = 25,
            ),
        )
        val projection = renderSessionSnapshotWithOrigins(
            snapshot = listOf(user("u1", 10), user("u2", 20)),
            localUsers = listOf(localUser),
            localOrigins = mapOf("USER-local" to "u2"),
            originalTexts = mapOf(0 to "wrong first", 1 to "ordinal second"),
            attachments = mapOf(0 to listOf(ordinalAttachment), 1 to listOf(ordinalAttachment)),
        )

        val users = projection.items.filterIsInstance<ConversationItem.User>()
        val first = users.single { projection.origins[it.id] == "u1" }
        val second = users.single { projection.origins[it.id] == "u2" }
        // The rejected ordinal slot must not graft u2's payload onto u1.
        assertEquals("prompt", first.text)
        assertTrue(first.attachments.isEmpty())
        assertEquals("local second", second.text)
        assertEquals(listOf(localAttachment), second.attachments)
    }

    @Test
    fun `duplicate local rows for one source collapse on snapshot projection`() {
        val first = ConversationItem.user("USER-1", "prompt", createdAt = 1)
        val duplicate = ConversationItem.user("USER-2", "prompt", createdAt = 2)
        val plan = planSessionSnapshot(
            snapshot = listOf(user("u1", 10)),
            previousItems = listOf(first, duplicate),
            previousOrigins = mapOf("USER-1" to "u1", "USER-2" to "u1"),
        )

        assertEquals(1, plan.merged.count { it is ConversationItem.User })
        assertEquals("USER-1", plan.merged.single().id)
    }

    @Test
    fun `local extras with an already rendered source are dropped`() {
        val local = ConversationItem.user("USER-local", "prompt")
        val plan = planSessionSnapshot(
            snapshot = listOf(user("u1", 10)),
            previousItems = listOf(local),
            previousOrigins = mapOf("USER-local" to "u1"),
        )

        assertEquals(1, plan.merged.size)
        assertEquals("USER-local", plan.merged.single().id)
    }

    @Test
    fun `local system rows are reinserted at their previous timeline position`() {
        val previous = listOf(
            ConversationItem.user("USER-1", "prompt"),
            ConversationItem.system("LOCAL-ERROR", "System", "send failed"),
            ConversationItem.agent("a1", "answer"),
        )
        val rendered = listOf(
            ConversationItem.user("USER-1", "authoritative prompt"),
            ConversationItem.agent("a1", "authoritative answer"),
        )

        val merged = mergeSnapshotItems(rendered, previous, listOf(previous[1]))

        assertEquals(listOf("USER-1", "LOCAL-ERROR", "a1"), merged.map { it.id })
    }

    @Test
    fun `edit file rollback notice survives a snapshot after the edited turn is resent`() {
        val noticeText = "files were not rolled back"
        val noticeId = "LOCAL-NOTICE-1"
        val previous = listOf(
            ConversationItem.user("USER-1", "edited prompt"),
            ConversationItem.system(noticeId, "System", noticeText),
        )
        val snapshot = listOf(
            user("u1", 10, text = "edited prompt"),
            assistant("a1", "u1", 20, 30, parts = listOf(text("p1", "a1", "reply"))),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = previous,
            previousOrigins = mapOf("USER-1" to "u1"),
        )

        assertEquals(listOf("USER-1", noticeId, "a1"), plan.merged.map { it.id })
        assertEquals(noticeText, (plan.merged[1] as ConversationItem.System).text)
    }

    @Test
    fun `local terminal error card survives an authoritative snapshot`() {
        val snapshot = listOf(
            user("u1", 10),
            assistant("a1", "u1", 20, 30, parts = listOf(text("p1", "a1", "reply"))),
        )
        val failed = ConversationItem.agent(
            id = "err-1",
            text = "working ",
            state = AssistantContentState.Failed("HTTP 500 after retries"),
            createdAt = 20,
            completedAt = 25,
        )

        val first = planSessionSnapshot(snapshot, previousItems = listOf(failed))
        val errors = first.merged.filterIsInstance<ConversationItem.Assistant.Text>()
            .filter { it.errorText != null }
        assertEquals(1, errors.size)
        assertEquals("err-1", errors.single().id)
        assertEquals("HTTP 500 after retries", errors.single().errorText)

        val second = planSessionSnapshot(snapshot, previousItems = first.merged)
        assertEquals(
            1,
            second.merged.filterIsInstance<ConversationItem.Assistant.Text>().count { it.errorText != null },
        )
    }

    @Test
    fun `durable terminal error replaces a live error placeholder in the same turn`() {
        val localUser = ConversationItem.user("USER-live", "prompt", createdAt = 10)
        val liveError = ConversationItem.agent(
            id = "AGENT-live",
            text = "",
            state = AssistantContentState.Failed("mock backend failure"),
            createdAt = 30,
            completedAt = 30,
        )
        val snapshot = listOf(
            user("u1", 10),
            assistant("a1", "u1", 20, 25, errorName = "APIError", errorMessage = "mock backend failure"),
        )

        val plan = planSessionSnapshot(
            snapshot = snapshot,
            previousItems = listOf(localUser, liveError),
            previousOrigins = emptyMap(),
        )
        val errors = plan.merged.filterIsInstance<ConversationItem.Assistant.Text>()
            .filter { it.errorText != null }
        assertEquals(1, errors.size)
        assertEquals("a1", errors.single().id)
    }

    @Test
    fun `failed tool keeps status error text and path from durable state`() {
        val state = buildJsonObject {
            put("status", "error")
            putJsonObject("input") {
                put("filePath", "/workspace/Main.ets")
            }
            put("error", "compile failed")
            putJsonObject("time") {
                put("start", 12)
                put("end", 34)
            }
        }
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    "a1",
                    "u1",
                    20,
                    40,
                    parts = listOf(
                        DevEcoHttpApi.SessionPart(
                            "p1",
                            "a1",
                            "tool",
                            buildJsonObject {
                                put("callID", "call-1")
                                put("tool", "edit")
                                put("state", state)
                            },
                        ),
                    ),
                ),
            ),
        )

        val tool = rendered.filterIsInstance<ToolItem>().single()
        assertEquals("tool-call-1", tool.id)
        assertEquals(ToolCallStatus.FAILED, tool.status())
        assertNull(tool.native.kind)
        assertEquals("compile failed", tool.text)
        assertEquals("/workspace/Main.ets", tool.locations().single().path)
    }

    @Test
    fun `tool snapshot preserves the tool metadata`() {
        val state = buildJsonObject {
            put("status", "completed")
            put("output", "file content")
            putJsonObject("time") {
                put("start", 12)
                put("end", 34)
            }
        }
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10),
                assistant(
                    "a1",
                    "u1",
                    20,
                    40,
                    parts = listOf(
                        DevEcoHttpApi.SessionPart(
                            "p1",
                            "a1",
                            "tool",
                            buildJsonObject {
                                put("callID", "call-1")
                                put("tool", "read")
                                put("state", state)
                            },
                        ),
                    ),
                ),
            ),
        )

        val tool = rendered.filterIsInstance<ToolItem>().single()
        assertEquals("read", tool.name())
    }

    @Test
    fun `user rendering prefers plugin cached display text with attachments and file references`() {
        val attachment = PromptPart.Image("/tmp/diagram.png", "diagram.png", "image/png")
        val reference = FileReference(
            java.nio.file.Path.of("src/Main.ets").toAbsolutePath().toString(),
            1,
            1,
        )
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "expanded prompt body")),
            originalTexts = mapOf(0 to "original prompt"),
            attachments = mapOf(0 to listOf(attachment)),
            fileReferences = mapOf(0 to listOf(reference)),
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("original prompt", message.text)
        assertEquals("original prompt", message.displayText)
        assertEquals("original prompt", message.pluginCachedDisplayText)
        assertEquals(listOf(attachment), message.attachments)
        assertEquals(listOf(reference), message.fileReferences)
    }

    @Test
    fun `snapshot restores external resource without leaking its text into the prompt body`() {
        val id = "u-resource"
        val uri = "file:///tmp/workspace.json"
        val content = """{"currentWorkspaceId":"ws_default"}"""
        val rendered = renderSessionSnapshot(
            snapshot = listOf(
                user(
                    id = id,
                    created = 10,
                    parts = listOf(
                        text("$id-text", id, "这几个文件分别是什么功能呢？"),
                        DevEcoHttpApi.SessionPart(
                            id = "$id-resource",
                            messageID = id,
                            type = "text",
                            data = buildJsonObject {
                                put("type", "text")
                                put("text", content)
                                putJsonObject("metadata") {
                                    putJsonObject("deveco") {
                                        put("uri", uri)
                                    }
                                }
                            },
                        ),
                    ),
                ),
            ),
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("这几个文件分别是什么功能呢？", message.text)
        assertEquals("这几个文件分别是什么功能呢？", message.displayText)
        val attachment = message.attachments.single() as PromptPart.Resource.Text
        assertEquals(uri, attachment.uri)
        assertEquals(content, attachment.text)
    }

    @Test
    fun `same file with distinct ranges survives snapshot replay`() {
        val path = java.nio.file.Path.of("src/Main.ets").toAbsolutePath().toString()
        val references = listOf(
            FileReference(path, 1, 5, "first range"),
            FileReference(path, 10, 20, "second range"),
        )
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "expanded prompt body")),
            originalTexts = mapOf(0 to "typed prompt"),
            fileReferences = mapOf(0 to references),
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("typed prompt", message.text)
        assertEquals("typed prompt", message.displayText)
        assertEquals("typed prompt", message.pluginCachedDisplayText)
        assertEquals(references, message.fileReferences)
        assertEquals(
            listOf("first range", "second range"),
            message.input.prompt.parts
                .filterIsInstance<PromptPart.Resource.Text>()
                .map { it.text },
        )
    }

    @Test
    fun `new session snapshot restores typed text through the expansion matcher`() {
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "expanded skill text")),
            restoreTypedText = { text ->
                text.takeIf { it == "expanded skill text" }?.let { "/skill typed" }
            },
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("/skill typed", message.text)
        assertEquals("/skill typed", message.displayText)
        assertNull(message.input.prompt.expandedTextSnapshot)
    }

    @Test
    fun `snapshot keeps a local skill prompt compact when skill text matches`() {
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "expanded skill text")),
            localUsers = listOf(ConversationItem.user("USER-live", "/skill typed", createdAt = 10)),
            restoreTypedText = { text ->
                text.takeIf { it == "expanded skill text" }?.let { "/skill typed" }
            },
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("/skill typed", message.text)
        assertEquals("/skill typed", message.displayText)
        assertNull(message.input.prompt.expandedTextSnapshot)
    }

    @Test
    fun `new session snapshot keeps command expansion when no skill matches`() {
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "expanded init text")),
        )

        val message = rendered.filterIsInstance<ConversationItem.User>().single()
        assertEquals("expanded init text", message.text)
        assertEquals("expanded init text", message.displayText)
    }

    @Test
    fun `user-only snapshot keeps an early stopped prompt visible`() {
        val rendered = renderSessionSnapshot(
            snapshot = listOf(user("u1", 10, "stopped before the model answered")),
        )

        val message = rendered.single()
        assertTrue(message is ConversationItem.User)
        assertEquals("stopped before the model answered", message.text)
    }

    @Test
    fun `compaction part is restored as the turn divider`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10, parts = listOf(compaction("compact-1", "u1"))),
                assistant("a1", "u1", 20, 30, parts = listOf(text("p1", "a1", "summary"))),
            ),
        )

        val divider = rendered.first() as ConversationItem.System
        assertEquals("TURN-u1", divider.id)
        assertTrue(divider.turnBoundary)
        assertTrue(divider.compactionDivider)
        // The summary answer belongs to the NEW turn after the divider.
        assertEquals(listOf("TURN-u1", "a1"), rendered.map { it.id })
    }

    @Test
    fun `subtask turn copies only its own answer`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user("u1", 10, "do something"),
                assistant("a1", "u1", 20, 30, parts = listOf(text("p1", "a1", "first answer"))),
                user("u2", 40, parts = listOf(subtask("subtask-1", "u2"))),
                assistant("a2", "u2", 50, 60, parts = listOf(text("p2", "a2", "second answer"))),
            ),
        )

        val boundary = rendered.filterIsInstance<ConversationItem.System>().single()
        assertEquals("TURN-u2", boundary.id)
        assertTrue(boundary.internalOnly)
        assertEquals(40L, boundary.createdAt)
        assertEquals(
            "second answer",
            org.deveco.code.session.model.conversation.collectTurnAgentText(
                rendered,
                rendered.single { it.id == "a2" },
            ),
        )
        assertEquals(
            "first answer",
            org.deveco.code.session.model.conversation.collectTurnAgentText(
                rendered,
                rendered.single { it.id == "a1" },
            ),
        )
    }

    @Test
    fun `marker-only debug turn renders an invisible boundary`() {
        val rendered = renderSessionSnapshot(
            listOf(user("u1", 10, parts = listOf(debugState("debug-1", "u1")))),
        )

        val boundary = rendered.single() as ConversationItem.System
        assertEquals("TURN-u1", boundary.id)
        assertTrue(boundary.turnBoundary)
        assertTrue(boundary.internalOnly)
    }

    @Test
    fun `sticky debug enter keeps its internal row behind the boundary`() {
        val rendered = renderSessionSnapshot(
            listOf(
                user(
                    "u1",
                    10,
                    parts = listOf(
                        text("t1", "u1", "/debug agent", synthetic = true),
                        debugState("debug-1", "u1"),
                    ),
                ),
            ),
        )

        assertEquals(listOf("TURN-u1", "USER-u1"), rendered.map { it.id })
        assertTrue((rendered.last() as ConversationItem.User).internalOnly)
    }

    @Test
    fun `local turn markers are dropped in favor of snapshot projections`() {
        val messages = listOf(
            ConversationItem.system(
                id = "TURN-COMPACT-1",
                title = "",
                text = "",
                role = SystemRole.COMPACTION_DIVIDER,
            ),
            org.deveco.code.session.model.conversation.newTurnBoundary("TURN-2"),
            ConversationItem.system("LOCAL-ERROR", "System", "send failed"),
            ConversationItem.system("${SNAPSHOT_SYSTEM_ID_PREFIX}retry-1", "System", "retry"),
            ConversationItem.system("${PROVISIONAL_ERROR_ID_PREFIX}1", "System", "provisional"),
            ConversationItem.agent("AGENT-1", "text"),
        )

        assertEquals(listOf("LOCAL-ERROR"), snapshotLocalSystemRows(messages).map { it.id })
    }

    private fun user(
        id: String,
        created: Long,
        text: String = "prompt",
        parts: List<DevEcoHttpApi.SessionPart> = listOf(text("$id-part", id, text)),
    ) = DevEcoHttpApi.SessionMessageTime(
        id = id,
        role = "user",
        createdAt = created,
        completedAt = created,
        parts = parts,
    )

    private fun assistant(
        id: String,
        parentID: String?,
        created: Long,
        completed: Long?,
        errorName: String? = null,
        errorMessage: String? = null,
        errorType: String? = null,
        parts: List<DevEcoHttpApi.SessionPart> = emptyList(),
    ) = DevEcoHttpApi.SessionMessageTime(
        id = id,
        role = "assistant",
        createdAt = created,
        completedAt = completed,
        errorName = errorName,
        errorMessage = errorMessage,
        errorType = errorType,
        parentID = parentID,
        parts = parts,
    )

    private fun text(id: String, messageID: String, value: String, synthetic: Boolean = false) =
        DevEcoHttpApi.SessionPart(
            id = id,
            messageID = messageID,
            type = "text",
            data = buildJsonObject {
                put("type", "text")
                put("text", value)
                if (synthetic) put("synthetic", true)
            },
        )

    private fun reasoning(id: String, messageID: String, value: String) = DevEcoHttpApi.SessionPart(
        id = id,
        messageID = messageID,
        type = "reasoning",
        data = buildJsonObject {
            put("type", "reasoning")
            put("text", value)
        },
    )

    private fun compaction(id: String, messageID: String) = DevEcoHttpApi.SessionPart(
        id = id,
        messageID = messageID,
        type = "compaction",
        data = buildJsonObject {
            put("type", "compaction")
            put("auto", true)
        },
    )

    private fun subtask(id: String, messageID: String) = DevEcoHttpApi.SessionPart(
        id = id,
        messageID = messageID,
        type = "subtask",
        data = buildJsonObject { put("type", "subtask") },
    )

    private fun debugState(id: String, messageID: String) = DevEcoHttpApi.SessionPart(
        id = id,
        messageID = messageID,
        type = "debug-state",
        data = buildJsonObject {
            put("type", "debug-state")
            put("state", "status")
        },
    )

    private fun toolSnapshot(status: String): List<DevEcoHttpApi.SessionMessageTime> = listOf(
        user("u1", 10),
        DevEcoHttpApi.SessionMessageTime(
            id = "a1",
            role = "assistant",
            createdAt = 11,
            completedAt = 12,
            parentID = "u1",
            parts = listOf(
                DevEcoHttpApi.SessionPart(
                    id = "tool-part",
                    messageID = "a1",
                    type = "tool",
                    data = buildJsonObject {
                        put("type", "tool")
                        put("callID", "call-1")
                        put("tool", "read")
                        putJsonObject("state") {
                            put("status", status)
                            put("title", "Read Main.ets")
                        }
                    },
                ),
            ),
        ),
    )
}
