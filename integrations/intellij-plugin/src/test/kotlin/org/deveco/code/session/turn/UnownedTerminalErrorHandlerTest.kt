package org.deveco.code.session.turn

import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.update.TerminalTurnError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Attribution and dedupe of terminal errors no active turn accepted. */
internal class UnownedTerminalErrorHandlerTest {
    @Test
    fun `a real assistant id attributes the failure to its own activity`() {
        val fixture = Fixture(activityIdForMessage = { "activity-1" })

        fixture.handle(TerminalTurnError("agent-1", ActivityError(name = "APIError", message = "gateway rejected")))

        assertEquals(listOf("unowned-terminal-error"), fixture.refreshes)
        assertEquals(listOf(Triple("activity-1", "agent-1", "gateway rejected")), fixture.applied)
        // No session-level notice may stand in for durable attribution.
        assertTrue(fixture.systemMessages.isEmpty())
    }

    @Test
    fun `a synthetic live id falls back to one session-level notice`() {
        val fixture = Fixture(activityIdForMessage = { error("must not look up a synthetic id") })

        fixture.handle(TerminalTurnError("error-77", ActivityError(name = "APIError", message = "boom")))

        assertEquals(listOf("unowned-terminal-error"), fixture.refreshes)
        assertTrue(fixture.applied.isEmpty())
        assertEquals(listOf("boom"), fixture.systemMessages)
    }

    @Test
    fun `a real id no activity claims projects a local failed placeholder instead of a notice`() {
        val fixture = Fixture(activityIdForMessage = { null })

        fixture.handle(TerminalTurnError("agent-9", ActivityError(name = "APIError", message = "boom")))

        // The snapshot refresh is best-effort; the placeholder keeps the failure
        // visible even when no projection ever lands, and the server id lets a
        // later durable snapshot deduplicate it away.
        assertEquals(listOf("unowned-terminal-error"), fixture.refreshes)
        assertTrue(fixture.applied.isEmpty())
        assertEquals(listOf("agent-9" to "boom"), fixture.orphanPlaceholders)
        assertTrue(fixture.systemMessages.isEmpty())
    }

    @Test
    fun `a blank id falls back to one session-level notice`() {
        val fixture = Fixture(activityIdForMessage = { error("must not look up a blank id") })

        fixture.handle(TerminalTurnError("", ActivityError(name = "APIError")))

        assertEquals(listOf("APIError"), fixture.systemMessages)
    }

    @Test
    fun `an orphan placeholder falls back to the error name when the message is blank`() {
        val fixture = Fixture(activityIdForMessage = { null })

        fixture.handle(TerminalTurnError("agent-9", ActivityError(name = "APIError")))

        assertEquals(listOf("agent-9" to "APIError"), fixture.orphanPlaceholders)
    }

    @Test
    fun `a repeated synthetic notice is shown once and a cleared session accepts it again`() {
        val fixture = Fixture(activityIdForMessage = { error("must not look up a synthetic id") })
        val terminal = TerminalTurnError("error-1", ActivityError(name = "APIError", message = "boom"))

        fixture.handle(terminal)
        fixture.handle(terminal)

        assertEquals(listOf("boom"), fixture.systemMessages)
        assertEquals(listOf("unowned-terminal-error"), fixture.refreshes)

        fixture.handler.clear()
        fixture.handle(terminal)

        assertEquals(listOf("boom", "boom"), fixture.systemMessages)
    }

    @Test
    fun `an already settled activity is not overwritten and gets no notice`() {
        val fixture = Fixture(activityIdForMessage = { "activity-1" }, applyResult = { false })

        fixture.handle(TerminalTurnError("agent-1", ActivityError(name = "APIError", message = "boom")))

        assertEquals(listOf(Triple("activity-1", "agent-1", "boom")), fixture.applied)
        assertTrue(fixture.systemMessages.isEmpty())
    }

    @Test
    fun `an exhausted canonical read is announced once per turn`() {
        val fixture = Fixture(activityIdForMessage = { null })

        fixture.handler.showCanonicalUnavailable("activity-1", "user-1")
        fixture.handler.showCanonicalUnavailable("activity-1", "user-1")
        fixture.handler.showCanonicalUnavailable("activity-2", "user-2")

        assertEquals(2, fixture.systemMessages.size)
        assertTrue(fixture.applied.isEmpty())
    }

    private class Fixture(
        private val activityIdForMessage: (String) -> String?,
        private val applyResult: (String) -> Boolean = { true },
    ) {
        val refreshes = mutableListOf<String>()
        val applied = mutableListOf<Triple<String, String, String>>()
        val systemMessages = mutableListOf<String>()
        val orphanPlaceholders = mutableListOf<Pair<String, String>>()

        val handler = UnownedTerminalErrorHandler(
            sessionId = { "session-1" },
            activityIdForMessage = activityIdForMessage,
            applyCanonicalTurnResult = { activityId, messageId, error ->
                applied.add(Triple(activityId, messageId, error.message.orEmpty()))
                applyResult(activityId)
            },
            refreshSnapshot = { refreshes.add(it) },
            addSystemMessage = { systemMessages.add(it) },
            appendOrphanFailedAssistant = { messageId, errorText ->
                orphanPlaceholders.add(messageId to errorText)
            },
            log = Logger.getInstance(UnownedTerminalErrorHandlerTest::class.java),
        )

        fun handle(terminal: TerminalTurnError) = handler.handle(terminal)
    }
}
