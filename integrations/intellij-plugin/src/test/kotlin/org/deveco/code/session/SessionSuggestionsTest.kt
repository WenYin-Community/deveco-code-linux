package org.deveco.code.session

import com.intellij.openapi.application.ApplicationManager
import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SharedAcpBackend
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.session.model.SessionPhase
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.TurnAdmissionResult
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.publishTurnEvent
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.deveco.code.settings.SUGGESTED_PROMPTS_SETTINGS_TOPIC
import org.deveco.code.settings.SuggestedPromptsSettingsStore
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class SessionSuggestionsTest : LightPlatformTestCase() {
    private lateinit var service: AcpClientService
    private lateinit var controller: SessionController
    private val controllers = mutableListOf<SessionController>()
    private val requests = mutableListOf<Request>()
    private var previouslyEnabled = true

    private class Request(val sessionId: String, val userMessageId: String, val assistantMessageIds: List<String>) {
        val response = CompletableFuture<List<String>>()
        lateinit var worker: Future<*>

        fun finish(vararg suggestions: String) {
            response.complete(suggestions.toList())
            awaitDelivery()
        }

        fun awaitDelivery() {
            worker.get(10, TimeUnit.SECONDS)
            UIUtil.dispatchAllInvocationEvents()
        }
    }

    override fun setUp() {
        super.setUp()
        previouslyEnabled = SuggestedPromptsSettingsStore.isEnabled()
        SuggestedPromptsSettingsStore.clearForTest()
        (ApplicationManager.getApplication() as ComponentManagerImpl).replaceServiceInstance(
            SharedAcpBackend::class.java,
            SharedAcpBackend(),
            testRootDisposable,
        )
        service = AcpClientService(getProject())
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            AcpClientService::class.java,
            service,
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            DevEcoSessionActions::class.java,
            DevEcoSessionActions(getProject()),
            testRootDisposable,
        )
        (getProject() as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            SessionViewStateStore(getProject()),
            testRootDisposable,
        )
        controller = openSession("first")
    }

    override fun tearDown() {
        try {
            controllers.forEach { it.dispose() }
            requests.forEach { it.response.complete(emptyList()) }
            requests.forEach { it.awaitDelivery() }
        } finally {
            SuggestedPromptsSettingsStore.writeEnabled(previouslyEnabled)
            super.tearDown()
        }
    }

    private fun openSession(id: String): SessionController {
        val application = ApplicationManager.getApplication()
        val started = LinkedBlockingQueue<Request>()
        var loadingHistory = true
        val session = SessionController(
            initialSessionId = id,
            service = service,
            modelStore = SessionModelStore(getProject()),
            restoredState = null,
            project = getProject(),
            background = dispatch@{ task ->
                if (loadingHistory) return@dispatch
                val worker = application.executeOnPooledThread(task)
                val request = checkNotNull(started.poll(10, TimeUnit.SECONDS))
                request.worker = worker
                requests += request
            },
            fetchSuggestions = { sessionId, _, userMessageId, assistantMessageIds ->
                val request = Request(sessionId, userMessageId, assistantMessageIds)
                started.add(request)
                request.response.get(10, TimeUnit.SECONDS)
            },
        )
        controllers += session
        session.markAttached()
        session.start()
        loadingHistory = false
        session.chatSession.updateLifecycle { it.copy(phase = SessionPhase.READY) }
        return session
    }

    private fun setEnabled(enabled: Boolean) {
        SuggestedPromptsSettingsStore.writeEnabled(enabled)
        ApplicationManager.getApplication().messageBus.syncPublisher(SUGGESTED_PROMPTS_SETTINGS_TOPIC)
            .onSuggestedPromptsEnabledChanged(enabled)
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun SessionController.reply(
        id: String = "reply",
        result: ActivityResult = ActivityResult.Completed,
        output: ConversationItem = ConversationItem.agent(id, "Answer"),
        userMessageId: String? = "msg_user_$id",
    ): TurnEvent.Settled {
        val input = ConversationInput.text("user-$id", "Question")
        val turn = conversationThread.admitTurn(input, ready = true, memoryLimitReached = false)
            as TurnAdmissionResult.Accepted
        getProject().messageBus.publishTurnEvent(TurnEvent.Started(sessionId, turn.activityId))
        conversationThread.bindSourceMessageId(input.id, userMessageId)
        conversationThread.append(output, sourceMessageId = "msg_assistant_$id")
        val stopped = result is ActivityResult.Cancelled
        if (stopped) stopSession()
        assertTrue(conversationThread.settleTurn(turn.activityId, result, stopped))
        val event = TurnEvent.Settled(
            sessionId = sessionId,
            activityId = turn.activityId,
            result = result,
            userMessageId = userMessageId,
            dispatched = result == ActivityResult.Completed,
            submittedFromComposer = true,
        )
        getProject().messageBus.publishTurnEvent(event)
        return event
    }

    private fun SessionController.switchBack() {
        markDetached {}
        markAttached()
        UIUtil.dispatchAllInvocationEvents()
    }

    fun testCompletedReplyRequestsAndDisplaysSuggestions() {
        controller.reply()
        val request = requests.single()
        assertEquals(controller.sessionId, request.sessionId)
        assertTrue(controller.suggestedPrompts.isEmpty())
        request.finish("Run tests", "Review changes")
        assertEquals(listOf("Run tests", "Review changes"), controller.suggestedPrompts)
    }

    fun testSuggestionRequestSendsServerMessageIds() {
        controller.reply()
        val request = requests.single()
        assertEquals("msg_user_reply", request.userMessageId)
        assertEquals(listOf("msg_assistant_reply"), request.assistantMessageIds)
        request.finish("Run tests")
        assertEquals(listOf("Run tests"), controller.suggestedPrompts)
    }

    fun testMissingSourceIdWaitsForMappingBeforeRequest() {
        controller.reply(userMessageId = null)
        assertTrue(requests.isEmpty())
        controller.conversationThread.bindSourceMessageId("user-reply", "msg_user_synced")
        controller.switchBack()
        assertEquals("msg_user_synced", requests.single().userMessageId)
    }

    fun testFailedReplyDoesNotRequestSuggestions() {
        controller.reply(result = ActivityResult.Failed(ActivityError(message = "Failure")))
        assertTrue(requests.isEmpty())
    }

    fun testStoppedReplyDoesNotRequestSuggestions() {
        controller.reply(result = ActivityResult.Cancelled())
        assertTrue(controller.conversationThread.isStopped)
        assertTrue(requests.isEmpty())
    }

    fun testQueuedPromptSuppressesSuggestions() {
        val queued = controller.enqueuePrompt("Next question")
        controller.reply()
        controller.removeQueuedPrompt(queued.id)
        assertTrue(requests.isEmpty())
    }

    fun testToolOnlyReplyDoesNotRequestSuggestions() {
        controller.reply(output = ToolItemTestFactory.create())
        assertTrue(requests.isEmpty())
    }

    fun testRepeatedCompletionRequestsOnlyOnce() {
        val event = controller.reply()
        getProject().messageBus.publishTurnEvent(event)
        requests.single().finish("Review changes")
        getProject().messageBus.publishTurnEvent(event)
        assertEquals(1, requests.size)
        assertEquals(listOf("Review changes"), controller.suggestedPrompts)
    }

    fun testSwitchDuringRequestKeepsOriginalRequest() {
        controller.reply()
        controller.switchBack()
        requests.single().finish("Run tests")
        assertEquals(listOf("Run tests"), controller.suggestedPrompts)
    }

    fun testSwitchDoesNotRetryFailedRequest() {
        controller.reply()
        val request = requests.single()
        request.response.completeExceptionally(IOException("Suggestion request failed"))
        request.awaitDelivery()
        controller.switchBack()
        assertEquals(1, requests.size)
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testSwitchDoesNotRetryEmptyResponse() {
        controller.reply()
        requests.single().finish()
        controller.switchBack()
        assertEquals(1, requests.size)
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testOlderResultCannotOverwriteNewTurnSuggestions() {
        controller.reply()
        controller.reply("next")
        assertEquals(2, requests.size)
        requests.last().finish("New suggestion")
        requests.first().finish("Old suggestion")
        assertEquals(listOf("New suggestion"), controller.suggestedPrompts)
    }

    fun testDisposedSessionDropsResult() {
        controller.reply()
        controller.dispose()
        requests.single().finish("Late suggestion")
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testReplacedReplyAnchorInvalidatesResult() {
        controller.reply()
        controller.conversationThread.append(ConversationItem.agent("replacement", "New answer"))
        requests.single().finish("Stale suggestion")
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testConcurrentSessionsKeepTheirOwnSuggestions() {
        val other = openSession("second")
        controller.reply()
        other.reply()
        assertEquals(listOf("first", "second"), requests.map { it.sessionId })
        requests.last().finish("Second suggestion")
        assertTrue(controller.suggestedPrompts.isEmpty())
        requests.first().finish("First suggestion")
        assertEquals(listOf("First suggestion"), controller.suggestedPrompts)
        assertEquals(listOf("Second suggestion"), other.suggestedPrompts)
    }

    fun testSwitchPreservesDisplayedSuggestions() {
        controller.reply()
        requests.single().finish("Build", "Run")
        controller.switchBack()
        assertEquals(1, requests.size)
        assertEquals(listOf("Build", "Run"), controller.suggestedPrompts)
    }

    fun testSuggestionsEnabledByDefault() {
        assertTrue(SuggestedPromptsSettingsStore.isEnabled())
    }

    fun testDisablingClearsDisplayedSuggestions() {
        controller.reply()
        requests.single().finish("Run tests")
        assertEquals(listOf("Run tests"), controller.suggestedPrompts)
        setEnabled(false)
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testDisabledSessionDoesNotRequestSuggestions() {
        setEnabled(false)
        controller.reply()
        assertTrue(requests.isEmpty())
    }

    fun testDisablingDropsInFlightResult() {
        controller.reply()
        setEnabled(false)
        requests.single().finish("Late suggestion")
        assertTrue(controller.suggestedPrompts.isEmpty())
    }

    fun testDisablingClearsDeferredRequestWhileDetached() {
        controller.markDetached {}
        controller.reply()
        assertTrue(requests.isEmpty())
        setEnabled(false)
        setEnabled(true)
        controller.markAttached()
        assertTrue(requests.isEmpty())
    }
}
