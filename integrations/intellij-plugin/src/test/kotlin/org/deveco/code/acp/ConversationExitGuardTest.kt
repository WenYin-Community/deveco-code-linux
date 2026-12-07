package org.deveco.code.acp

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationExitGuardTest {

    @Test
    fun `running count dedups sessions shared by prompt and subagent sets`() {
        assertEquals(3, runningSessionsCount(listOf("a", "b"), setOf("b", "c")))
    }

    @Test
    fun `running count is zero when nothing is in flight`() {
        assertEquals(0, runningSessionsCount(emptyList(), emptySet()))
        assertEquals(1, runningSessionsCount(emptyList(), setOf("c")))
    }
}
