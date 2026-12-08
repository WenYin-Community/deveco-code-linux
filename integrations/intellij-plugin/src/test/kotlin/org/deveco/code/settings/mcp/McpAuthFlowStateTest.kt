package org.deveco.code.settings.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain unit tests for [McpAuthFlowState] (the auth coordinator's extracted
 * generation/staleness transitions): start dedup, the cancel-cleanup window
 * that blocks a restart until the DELETE auth lands, the rules that keep a
 * cancelled or superseded flow's late completion silent and from releasing
 * the newer flow's waiting state, and the page-dispose reset.
 */
class McpAuthFlowStateTest {

    @Test
    fun beginTracksWaitingAndStampsAGeneration() {
        val flows = McpAuthFlowState()

        val generation = flows.begin("alpha")

        assertEquals(1, generation)
        assertTrue(flows.isWaiting("alpha"))
        assertTrue(flows.inFlight("alpha"))
        assertFalse(flows.inFlight("beta"))
    }

    @Test
    fun secondBeginWhileWaitingIsRefusedWithoutAStateChange() {
        val flows = McpAuthFlowState()
        flows.begin("alpha")

        assertNull(flows.begin("alpha"))

        assertEquals(1, flows.generationOf("alpha"))
        assertTrue(flows.isWaiting("alpha"))
    }

    @Test
    fun cancelBumpsGenerationAndOpensTheCleanupWindow() {
        val flows = McpAuthFlowState()
        val generation = requireNotNull(flows.begin("alpha"))

        assertTrue(flows.cancel("alpha"))

        assertEquals(generation + 1, flows.generationOf("alpha"))
        assertFalse(flows.isWaiting("alpha"))
        // The window keeps the row in its waiting state — the cancel stays
        // visible and「去认证」does not return until the DELETE lands.
        assertTrue(flows.inFlight("alpha"))
    }

    @Test
    fun restartIsBlockedUntilTheCleanupWindowCloses() {
        val flows = McpAuthFlowState()
        flows.begin("alpha")
        flows.cancel("alpha")

        assertNull(flows.begin("alpha"))

        flows.cancelCleanupDone("alpha")

        // The cancel already bumped the stamp to 2; the restart begins the
        // third generation.
        assertEquals(3, flows.begin("alpha"))
    }

    @Test
    fun cancelWithoutAFlowIsANoOp() {
        val flows = McpAuthFlowState()

        assertFalse(flows.cancel("alpha"))

        assertEquals(0, flows.generationOf("alpha"))
        assertFalse(flows.inFlight("alpha"))
    }

    @Test
    fun cancelledCompletionGoesSilent() {
        val flows = McpAuthFlowState()
        val generation = requireNotNull(flows.begin("alpha"))
        flows.cancel("alpha")

        val cancelled = !flows.isWaiting("alpha")
        val superseded = flows.generationOf("alpha") != generation
        flows.finish("alpha", generation)

        assertTrue(cancelled)
        assertTrue(superseded)
        // The row stays in flight until the DELETE auth lands, then releases.
        assertTrue(flows.inFlight("alpha"))
        flows.cancelCleanupDone("alpha")
        assertFalse(flows.inFlight("alpha"))
    }

    @Test
    fun supersededCompletionGoesSilentWhileTheNewFlowWaits() {
        val flows = McpAuthFlowState()
        val first = requireNotNull(flows.begin("alpha"))
        flows.finish("alpha", first)
        val second = requireNotNull(flows.begin("alpha"))

        // The first flow's late completion: the newer flow now waits, so it
        // is not cancelled — but the stamp moved, so it stays silent.
        val cancelled = !flows.isWaiting("alpha")
        val superseded = flows.generationOf("alpha") != first
        flows.finish("alpha", first)

        assertFalse(cancelled)
        assertTrue(superseded)
        assertEquals(first + 1, second)
        // The stale finish must not release the second flow's waiting state:
        // the row keeps its waiting UI and a second backend flow cannot start.
        assertTrue(flows.isWaiting("alpha"))
        assertNull(flows.begin("alpha"))
    }

    @Test
    fun finishWithTheCurrentGenerationReleasesTheWaitingState() {
        val flows = McpAuthFlowState()
        val generation = requireNotNull(flows.begin("alpha"))

        flows.finish("alpha", generation)

        assertFalse(flows.isWaiting("alpha"))
        assertFalse(flows.inFlight("alpha"))
    }

    @Test
    fun manualFallbackSharesTheInFlightStateWithTheAutoFlow() {
        val flows = McpAuthFlowState()
        val auto = requireNotNull(flows.begin("alpha"))

        // The manual fallback cannot start while the auto flow waits…
        assertNull(flows.begin("alpha"))

        // …and once it runs, it owns the row the same way, so a second auto
        // start is refused and a cancel still works during code entry.
        flows.finish("alpha", auto)
        flows.begin("alpha")
        assertTrue(flows.isWaiting("alpha"))
        assertTrue(flows.cancel("alpha"))
    }

    @Test
    fun resetReleasesWaitingAndCancellingButKeepsGenerationsMonotonic() {
        val flows = McpAuthFlowState()
        val first = requireNotNull(flows.begin("alpha"))
        flows.cancel("alpha")
        flows.begin("beta")
        val stampBeforeReset = flows.generationOf("alpha")

        // Dispose drops the completions that would release these; reset is
        // the defensive release for the waiting/cancelling entries only.
        flows.reset()

        assertFalse(flows.inFlight("alpha"))
        assertFalse(flows.inFlight("beta"))
        assertFalse(flows.isWaiting("beta"))
        // The generation counter survives — the next stamp CONTINUES the
        // numbering instead of restarting at 1.
        assertEquals(stampBeforeReset + 1, flows.begin("alpha"))
        // A completion captured before the reset stays silent: its stale
        // generation cannot match the post-reset stamp, so it must not
        // release the new flow's waiting state (no number collision).
        flows.finish("alpha", first)
        assertTrue(flows.isWaiting("alpha"))
        assertNull(flows.begin("alpha"))
    }
}
