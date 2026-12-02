package org.deveco.code.session.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

internal class SessionLifecycleStateTest {

    private fun detachedState(onIdle: () -> Unit): SessionLifecycleState =
        SessionLifecycleState(started = true, phase = SessionPhase.READY, hasAttachedEditor = false, onIdle = onIdle)

    @Test
    fun `a detached idle callback is claimed once`() {
        var calls = 0
        val first = detachedState { calls++ }.claimIdleCallback()
        first.callback?.invoke()
        assertEquals(1, calls)
        assertNull(first.state.onIdle)

        val second = first.state.claimIdleCallback()
        assertNull(second.callback)
        assertEquals(1, calls)
    }

    @Test
    fun `reattached and disposed sessions never run a pending idle callback`() {
        val attached = SessionLifecycleState(
            started = true,
            phase = SessionPhase.READY,
            hasAttachedEditor = true,
            onIdle = { error("attached sessions must not idle") },
        )
        assertNull(attached.claimIdleCallback().callback)

        val disposed = detachedState { error("disposed sessions must not idle") }
            .copy(phase = SessionPhase.DISPOSED, onIdle = null)
        assertNull(disposed.claimIdleCallback().callback)
    }

    @Test
    fun `attach clears a callback queued while headless`() {
        var calls = 0
        val attached = detachedState { calls++ }.copy(hasAttachedEditor = true, onIdle = null)
        val claim = attached.claimIdleCallback()

        assertNull(claim.callback)
        assertNotNull(claim.state)
        assertEquals(0, calls)
    }
}
