package org.deveco.code.session.model.conversation

import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

internal class ConversationTurnProjectionTest {
    @Test
    fun `suggestion ids use the latest user and deduplicate split replies through the anchor`() {
        val thread = ConversationThread("session")
        thread.append(ConversationItem.user("old", "previous"), sourceMessageId = "msg_old")
        thread.append(ConversationItem.agent("other", "earlier"), sourceMessageId = "msg_other")
        thread.append(ConversationItem.user("local", "question"), sourceMessageId = "msg_user")
        thread.append(ConversationItem.agent("first", "start"), sourceMessageId = "msg_first")
        thread.append(ConversationItem.thought("thought", "thinking"))
        thread.append(ConversationItem.agent("part", "more"), sourceMessageId = "msg_first")
        thread.append(ConversationItem.agent("last", "done"), sourceMessageId = "msg_last")
        thread.append(ConversationItem.agent("late", "background"), sourceMessageId = "msg_late")
        assertEquals(
            SuggestionMessageIds("msg_user", listOf("msg_first", "msg_last")),
            thread.suggestionMessageIds("last"),
        )
    }

    @Test
    fun `reply anchor requires a visible user`() {
        val thread = ConversationThread("session")
        assertNull(thread.latestReplyAnchor())

        thread.append(ConversationItem.user("internal", "notification", internalOnly = true))
        thread.append(ConversationItem.agent("reply", "background result"))
        assertNull(thread.latestReplyAnchor())
    }

    @Test
    fun `a new user message invalidates the previous reply until nonblank text arrives`() {
        val thread = ConversationThread("session")
        thread.append(ConversationItem.user("first", "question"))
        thread.append(ConversationItem.agent("reply", "answer"))
        assertEquals("reply", thread.latestReplyAnchor())

        thread.append(ConversationItem.user("second", "follow up"))
        thread.append(ConversationItem.thought("thought", "thinking"))
        thread.append(ConversationItem.agent("blank", " \n"))
        assertNull(thread.latestReplyAnchor())

        thread.append(ConversationItem.agent("partial", "first part"))
        thread.append(ConversationItem.agent("final", "last part"))
        thread.append(ConversationItem.agent("empty", ""))
        assertEquals("final", thread.latestReplyAnchor())
    }

    @Test
    fun `reply anchor does not cross into an internal-only activity`() {
        val thread = ConversationThread("session")
        thread.restore(
            listOf(
                ConversationItem.user("user", "question"),
                ConversationItem.agent("reply", "answer"),
                newTurnBoundary("turn"),
                ConversationItem.user("internal", "notification", internalOnly = true),
            ),
        )
        assertEquals(2, thread.activities.size)
        assertNull(thread.latestReplyAnchor())
    }

    @Test
    fun `reply lookup does not read items before the latest visible turn`() {
        val thread = ConversationThread("session")
        thread.restore(
            listOf(
                ConversationItem.user("first", "question"),
                ConversationItem.agent("old", "answer"),
                ConversationItem.user("second", "follow up"),
                ConversationItem.agent("latest", "new answer"),
            ),
        )
        val history = thread.activities.first().items
        var readHistory = false
        val anchor = Snapshot.observe(readObserver = { if (it === history) readHistory = true }) {
            thread.latestReplyAnchor()
        }
        assertEquals("latest", anchor)
        assertFalse(readHistory)
    }
}
