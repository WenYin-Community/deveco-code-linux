package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Test

class AttentionPolicyTest {

    private var now = 10_000L
    private var enabled = true
    private val policy = AttentionPolicy(enabled = { enabled }, now = { now })

    @Test
    fun `delivers the first event`() {
        assertEquals(AttentionDecision.Deliver, policy.decide(request(), watchingSession = false))
    }

    @Test
    fun `skips the session the user is watching`() {
        assertEquals(
            AttentionDecision.Skip("focused"),
            policy.decide(request(), watchingSession = true),
        )
    }

    @Test
    fun `collapses a duplicate inside the debounce window`() {
        policy.decide(request(), watchingSession = false)
        now += 500
        assertEquals(
            AttentionDecision.Skip("duplicate"),
            policy.decide(request(), watchingSession = false),
        )
    }

    @Test
    fun `re-allows the same event after the window`() {
        policy.decide(request(), watchingSession = false)
        now += AttentionPolicy.DEFAULT_DEDUPE_MS
        assertEquals(AttentionDecision.Deliver, policy.decide(request(), watchingSession = false))
    }

    @Test
    fun `treats different events for one session as distinct`() {
        policy.decide(request(AttentionEvent.DONE), watchingSession = false)
        assertEquals(
            AttentionDecision.Deliver,
            policy.decide(request(AttentionEvent.ERROR), watchingSession = false),
        )
    }

    @Test
    fun `different request ids with the same detail both deliver`() {
        policy.decide(request(AttentionEvent.PERMISSION, requestId = "permission-1"), watchingSession = false)
        assertEquals(
            AttentionDecision.Deliver,
            policy.decide(request(AttentionEvent.PERMISSION, requestId = "permission-2"), watchingSession = false),
        )
    }

    @Test
    fun `the same request id collapses`() {
        policy.decide(request(AttentionEvent.PERMISSION, requestId = "permission-1"), watchingSession = false)
        assertEquals(
            AttentionDecision.Skip("duplicate"),
            policy.decide(request(AttentionEvent.PERMISSION, requestId = "permission-1"), watchingSession = false),
        )
    }

    @Test
    fun `skips every event when disabled`() {
        enabled = false
        assertEquals(
            AttentionDecision.Skip("disabled"),
            policy.decide(request(), watchingSession = false),
        )
    }

    private fun request(event: AttentionEvent = AttentionEvent.DONE, requestId: String? = null) = AttentionRequest(
        event = event,
        sessionId = "ses_test",
        detail = "detail",
        requestId = requestId,
    )
}
