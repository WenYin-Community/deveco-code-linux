package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionModelStore
import org.deveco.code.session.command.SessionCommands
import org.deveco.code.session.configuration.SessionOptions
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.IncompleteReason
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.deveco.code.session.update.SessionUpdateQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a settled turn with no visible outcome may still say.
 *
 * The read-back runs off the EDT, so every assertion waits for the UI callback
 * instead of trusting the state the event was published with.
 */
internal class TurnNoResponseListenerTest : LightPlatformTestCase() {

    private lateinit var service: AcpClientService
    private lateinit var context: SessionContext
    private lateinit var chatSession: ChatSession
    private val appended = mutableListOf<String>()

    @Volatile
    private var uiLatch: CountDownLatch? = null

    override fun setUp() {
        super.setUp()
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        service = AcpClientService(getProject())
        chatSession = ChatSession("session-1")
        context = SessionContext(
            chatSession = chatSession,
            project = getProject(),
            acp = service,
            sessionOptions = SessionOptions(
                service = service,
                modelStore = SessionModelStore(getProject()),
                sessionId = { "session-1" },
                isReady = { true },
                isHeadless = { false },
                isDisposed = { false },
                setStatus = {},
                settleStatus = {},
                reportError = { _, _ -> },
                dispatchUi = { action -> action() },
            ),
            sessionCommands = SessionCommands(getProject(), service, { "session-1" }, {}),
            sessionUpdateQueue = SessionUpdateQueue(isDisposed = { false }),
            runOnUi = { action ->
                action()
                uiLatch?.countDown()
            },
            onPermissionToolCall = {},
        )
    }

    fun testBlankAssistantStillGetsTheGenericNotice() {
        val activityId = seedTurn(ConversationItem.agent("AGENT-1", "   "))

        settle(activityId, ActivityResult.Completed)

        assertEquals(
            listOf(MyMessageBundle.message("session.error.noResponsePlain") + " (no model selected)"),
            appended,
        )
    }

    fun testARefusedTurnWithNoTextGetsTheRefusalNotice() {
        val activityId = seedTurn(ConversationItem.agent("AGENT-1", ""))

        settle(activityId, ActivityResult.Incomplete(IncompleteReason.REFUSED))

        assertEquals(listOf(MyMessageBundle.message("session.error.refused")), appended)
    }

    fun testVisibleOutcomesNeverGetTheGenericNotice() {
        assertSaysNothing(
            "assistant error",
            listOf(ConversationItem.agent("AGENT-1", "", state = AssistantContentState.Failed("boom"))),
            ActivityResult.Completed,
        )
        assertSaysNothing(
            "tool row",
            listOf(ToolItemTestFactory.create(id = "TOOL-1")),
            ActivityResult.Completed,
        )
        assertSaysNothing(
            "answered text",
            listOf(ConversationItem.agent("AGENT-1", "answer")),
            ActivityResult.Completed,
        )
        assertSaysNothing(
            "canonical failure",
            listOf(ConversationItem.agent("AGENT-1", "")),
            ActivityResult.Failed(ActivityError(name = "APIError", message = "boom")),
        )
        assertSaysNothing(
            "cancelled",
            listOf(ConversationItem.agent("AGENT-1", "")),
            ActivityResult.Cancelled(),
            waitForUi = false,
        )
    }

    /** Seeds one user turn and returns the activity that owns it. */
    private fun seedTurn(vararg assistantItems: ConversationItem): String {
        val input = ConversationInput.fromPrompt(
            id = "USER-1",
            prompt = Prompt(listOf(PromptPart.Text("prompt"))),
            createdAt = 10L,
        )
        chatSession.conversation.appendUser(input)
        assistantItems.forEach { chatSession.conversation.append(it) }
        return chatSession.conversation.activities.last().id
    }

    private fun assertSaysNothing(
        label: String,
        items: List<ConversationItem>,
        result: ActivityResult,
        waitForUi: Boolean = true,
    ) {
        appended.clear()
        val activityId = seedTurn(*items.toTypedArray())
        settle(activityId, result, waitForUi)
        assertTrue("$label must not add a generic notice", appended.isEmpty())
    }

    private fun settle(activityId: String, result: ActivityResult, waitForUi: Boolean = true) {
        val latch = CountDownLatch(1)
        uiLatch = latch
        val connection = getProject().messageBus.connect(testRootDisposable)
        try {
            TurnNoResponseListener(
                context = context,
                connection = connection,
                selectedModelId = { null },
                selectedProviderId = { null },
                appendError = { appended.add(it) },
                appendCreditError = { _, _ -> },
            )
            getProject().messageBus.publishTurnEvent(
                TurnEvent.Settled(
                    sessionId = "session-1",
                    activityId = activityId,
                    result = result,
                    userMessageId = "USER-1",
                    dispatched = true,
                    submittedFromComposer = true,
                ),
            )
            // The listener reads back off the EDT, so wait for its UI callback
            // instead of polling the notice list or sleeping a fixed interval.
            if (waitForUi) {
                assertTrue("listener did not reach its UI callback", latch.await(10, TimeUnit.SECONDS))
            }
        } finally {
            uiLatch = null
            connection.disconnect()
        }
    }
}
