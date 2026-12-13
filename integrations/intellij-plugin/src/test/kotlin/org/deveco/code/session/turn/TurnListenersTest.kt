package org.deveco.code.session.turn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Turn-end credit read-back: which durable failures become the credit card. */
class TurnListenersTest {
    @Test
    fun `a structured credit type becomes the card for any provider`() {
        // Decision 3: a third-party gateway's structured credit code is the same failure,
        // so the read-back must not gate on `deveco` — the snapshot path never did, and
        // gating here made the IDE show a generic footer for the same payload.
        assertEquals("积分不足", creditReadBackMessage("CreditInsufficient" to "积分不足"))
        assertEquals("积分不足", creditReadBackMessage("CreditAccountUnavailable" to "积分不足"))
        assertEquals("积分不足", creditReadBackMessage("CreditServiceUnavailable" to "积分不足"))
    }

    @Test
    fun `a non-credit failure keeps its generic footer`() {
        assertNull(creditReadBackMessage("RateLimited" to "slow down"))
        assertNull(creditReadBackMessage(null))
    }
}
