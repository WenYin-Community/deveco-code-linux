package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttentionKeysTest {

    @Test
    fun `keeps a request id that fits the windows tag limit`() {
        val key = notificationKey(AttentionTarget("ses_1", requestId = "permission-1"), AttentionEvent.PERMISSION)
        assertEquals("permission-1", key)
    }

    @Test
    fun `clamps a request id longer than the windows tag limit`() {
        val key = notificationKey(AttentionTarget("ses_1", requestId = "p".repeat(200)), AttentionEvent.PERMISSION)
        assertTrue("length=${key.length}", key.length <= 64)
        assertTrue(key.startsWith("deveco-"))
    }

    @Test
    fun `a new key per delivery so macOS re-alerts`() {
        val target = AttentionTarget("ses_1")
        val first = notificationKey(target, AttentionEvent.DONE)
        val second = notificationKey(target, AttentionEvent.DONE)

        // Reusing the identifier makes macOS replace the delivered notification
        // without a banner, so every delivery gets its own key.
        assertNotEquals(first, second)
        assertNotEquals(first, notificationKey(target, AttentionEvent.ERROR))
        assertNotEquals(first, notificationKey(AttentionTarget("ses_2"), AttentionEvent.DONE))
        assertTrue("length=${first.length}", first.length <= 64)
        assertTrue(first.startsWith("deveco-"))
    }

    @Test
    fun `clamping a raw request id matches the notification key`() {
        val raw = "permission-" + "x".repeat(120)
        val target = AttentionTarget("ses_1", requestId = raw)

        assertEquals(notificationKey(target, AttentionEvent.PERMISSION), clampNotificationKey(raw))
        assertEquals("short-id", clampNotificationKey("short-id"))
        // Idempotent: the notifier clamps both on show and on close.
        assertEquals(clampNotificationKey(raw), clampNotificationKey(clampNotificationKey(raw)))
    }

    @Test
    fun `a long session id still produces a usable key`() {
        val long = "ses_" + "x".repeat(300)
        val key = notificationKey(AttentionTarget(long), AttentionEvent.ERROR)
        assertTrue("length=${key.length}", key.length <= 64)
    }
}
