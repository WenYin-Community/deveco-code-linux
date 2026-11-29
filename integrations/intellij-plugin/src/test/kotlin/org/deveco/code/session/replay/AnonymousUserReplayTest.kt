package org.deveco.code.session.replay

import org.deveco.code.session.model.conversation.ConversationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class AnonymousUserReplayTest {
    @Test
    fun `consecutive anonymous text parts extend one row`() {
        val replay = AnonymousUserReplay()
        assertNull(replay.extendTarget(null, internalOnly = false))

        replay.endRun(messageId = null, internalOnly = false, isText = true)
        replay.started("USER-1")
        replay.endRun(messageId = null, internalOnly = false, isText = true)

        assertEquals("USER-1", replay.extendTarget(null, internalOnly = false))
        val first = ConversationItem.user(id = "USER-1", text = "first")
        assertEquals("first\n\nsecond", first.withAppendedText("second").text)
    }

    @Test
    fun `identified internal and non-text chunks end the anonymous run`() {
        val replay = AnonymousUserReplay()

        replay.started("USER-1")
        replay.endRun(messageId = "m1", internalOnly = false, isText = true)
        assertNull(replay.extendTarget(null, internalOnly = false))

        replay.started("USER-1")
        replay.endRun(messageId = null, internalOnly = true, isText = true)
        assertNull(replay.extendTarget(null, internalOnly = false))

        replay.started("USER-1")
        replay.endRun(messageId = null, internalOnly = false, isText = false)
        assertNull(replay.extendTarget(null, internalOnly = false))

        replay.started("USER-1")
        replay.reset()
        assertNull(replay.extendTarget(null, internalOnly = false))
    }
}
