package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShimToastNotifierTest {

    private class FakeSink(private val succeed: Boolean) : ToastSink {
        val shows = mutableListOf<String>()

        override fun show(
            xml: String,
            tag: String,
            key: String,
            onActivated: (ActivatedToast) -> Unit,
            onFailure: () -> Unit,
        ): Boolean {
            shows += xml
            if (!succeed) onFailure()
            return true
        }

        override fun close(key: String) = Unit

        override fun closeAll() = Unit
    }

    private class SwitchableSink : ToastSink {
        var succeed = false
        val shows = mutableListOf<String>()

        override fun show(
            xml: String,
            tag: String,
            key: String,
            onActivated: (ActivatedToast) -> Unit,
            onFailure: () -> Unit,
        ): Boolean {
            shows += xml
            if (!succeed) onFailure()
            return true
        }

        override fun close(key: String) = Unit

        override fun closeAll() = Unit
    }

    /** A sink whose queue is already shut: `show` returns false without callbacks. */
    private class RejectingSink : ToastSink {
        override fun show(
            xml: String,
            tag: String,
            key: String,
            onActivated: (ActivatedToast) -> Unit,
            onFailure: () -> Unit,
        ): Boolean = false

        override fun close(key: String) = Unit

        override fun closeAll() = Unit
    }

    private class CapturingSink : ToastSink {
        var activated: ((ActivatedToast) -> Unit)? = null
        val closed = mutableListOf<String>()
        val keys = mutableListOf<String>()

        override fun show(
            xml: String,
            tag: String,
            key: String,
            onActivated: (ActivatedToast) -> Unit,
            onFailure: () -> Unit,
        ): Boolean {
            keys += key
            activated = onActivated
            return true
        }

        override fun close(key: String) {
            closed += key
        }

        override fun closeAll() = Unit
    }

    private fun target() = AttentionTarget("ses_1", projectPath = "C:\\work", requestId = "permission-1")

    private fun replyTarget() = AttentionTarget("ses_1", projectPath = "C:\\work")

    @Test
    fun `uses the sink on success`() {
        val sink = FakeSink(succeed = true)
        val notifier = ShimToastNotifier({ sink })

        assertTrue(notifier.notify("t", "m", target(), AttentionEvent.DONE))

        assertEquals(1, sink.shows.size)
        // A completion toast is informational: no input box, no send button.
        val xml = sink.shows.single()
        assertFalse(xml.contains("<input"))
        assertFalse(xml.contains("hint-inputId"))
        assertFalse(xml.contains("<actions>"))
    }

    @Test
    fun `reports failure through the sink callback without a shell fallback`() {
        val notifier = ShimToastNotifier({ FakeSink(succeed = false) })

        // Enqueueing succeeded, so the return value is true; the failure is
        // reported asynchronously and there is no shell fallback.
        assertTrue(notifier.notify("t", "m", target(), AttentionEvent.DONE))
    }

    @Test
    fun `retries the shim after a failure instead of disabling it`() {
        val sink = SwitchableSink()
        val notifier = ShimToastNotifier({ sink })

        repeat(4) { notifier.notify("t", "m", target(), AttentionEvent.DONE) }

        // Every attempt still goes through the shim; there is no failure
        // threshold that disables it for the session.
        assertEquals(4, sink.shows.size)

        // A transient failure recovers on the very next notification.
        sink.succeed = true
        assertTrue(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertEquals(5, sink.shows.size)
    }

    @Test
    fun `returns false when the sink cannot enqueue at all`() {
        val notifier = ShimToastNotifier({ RejectingSink() })

        // No onFailure callback can arrive when the queue is shut, so notify must
        // report the failure itself; otherwise the toast is silently lost.
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
    }

    @Test
    fun `a legacy reply activation degrades to a plain open`() {
        val sink = CapturingSink()
        val notifier = ShimToastNotifier({ sink })
        val routed = mutableListOf<AttentionAction>()
        notifier.dispatch = { _, action -> routed += action }
        notifier.notify("t", "m", replyTarget(), AttentionEvent.DONE)

        sink.activated!!.invoke(
            ActivatedToast("deveco-attention://open?sessionId=ses_1&reply=1", "next question"),
        )

        // Reply was removed: the typed text is dropped and the click only opens
        // the session. Nothing is closed behind the user's back.
        assertEquals(listOf(AttentionAction.Open), routed)
        assertTrue(sink.closed.isEmpty())
    }

    @Test
    fun `each delivery gets its own key so macOS re-alerts`() {
        val sink = CapturingSink()
        val notifier = ShimToastNotifier({ sink })

        notifier.notify("t", "m", replyTarget(), AttentionEvent.DONE)
        notifier.notify("t", "m", replyTarget(), AttentionEvent.DONE)

        // Reusing the identifier replaces the delivered notification without a
        // banner on macOS, so two completions must not share a key.
        assertEquals(2, sink.keys.distinct().size)
    }

    @Test
    fun `close clamps an over-long request id`() {
        val sink = CapturingSink()
        val notifier = ShimToastNotifier({ sink })
        // Resolve the sink first: close() must not trigger shim loading.
        notifier.notify("t", "m", target(), AttentionEvent.PERMISSION)
        val raw = "permission-" + "y".repeat(200)

        notifier.close(raw)

        // The toast was stored under the clamped key, so close must use it too.
        assertEquals(listOf(clampNotificationKey(raw)), sink.closed)
    }

    @Test
    fun `renders permission choices as buttons`() {
        val sink = FakeSink(succeed = true)
        val notifier = ShimToastNotifier({ sink })

        notifier.notify(
            "t",
            "m",
            target(),
            AttentionEvent.PERMISSION,
            listOf(
                AttentionChoice("allow_once", "允许", false),
                AttentionChoice("reject_once", "拒绝", true),
            ),
        )

        val xml = sink.shows.single()
        assertTrue(xml.contains("answer=allow_once"))
        assertTrue(xml.contains("answer=reject_once"))
        assertTrue(!xml.contains("<input id=\"input\""))
    }

    @Test
    fun `multi-line permission body splits into a headline and a second block`() {
        val sink = FakeSink(succeed = true)
        val notifier = ShimToastNotifier({ sink })

        notifier.notify(
            "t",
            "Permission required: bash\nrm -rf build",
            target(),
            AttentionEvent.PERMISSION,
            listOf(AttentionChoice("once", "Allow", false)),
        )

        val xml = sink.shows.single()
        assertTrue(xml.contains("<text>Permission required: bash</text>"))
        // The second line is its own text block; Windows ignores text styles on
        // top-level toast text, so no hint-style is emitted.
        assertTrue(xml.contains("<text>rm -rf build</text>"))
        assertFalse(xml.contains("hint-style"))
        // The actions budget is unaffected by the extra text element.
        assertTrue(xml.contains("answer=once"))
    }

    @Test
    fun `permission buttons render while completion toasts stay actionless`() {
        val sink = SwitchableSink().apply { succeed = true }
        val notifier = ShimToastNotifier({ sink })

        notifier.notify(
            "t",
            "m",
            target(),
            AttentionEvent.PERMISSION,
            listOf(AttentionChoice("once", "Allow", false)),
        )
        notifier.notify("t", "m", target(), AttentionEvent.DONE)

        val permission = sink.shows[0]
        assertTrue(permission.contains("answer=once"))
        assertFalse(permission.contains("<input"))
        // A DONE toast carries no controls at all.
        assertFalse(sink.shows[1].contains("<actions>"))
    }

    @Test
    fun `retries a failed shim resolution in the background`() {
        var now = 0L
        var factoryCalls = 0
        var ready: FakeSink? = null
        val queued = mutableListOf<Runnable>()
        val notifier =
            ShimToastNotifier(
                sinkFactory = {
                    factoryCalls++
                    ready
                },
                scheduleRetry = {
                    queued += it
                    true
                },
                clock = { now },
            )

        // The first delivery resolves and fails; the shim stays disabled.
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertEquals(1, factoryCalls)

        // Inside the backoff window nothing is retried.
        now = RETRY_DELAYS_MS[0] - 1
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertTrue(queued.isEmpty())

        // Due: resolution is handed to the pool, never run on the delivery path.
        now = RETRY_DELAYS_MS[0]
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertEquals(1, factoryCalls)
        assertEquals(1, queued.size)

        ready = FakeSink(succeed = true)
        queued.removeAt(0).run()

        assertEquals(2, factoryCalls)
        assertTrue(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertEquals(1, ready.shows.size)
    }

    @Test
    fun `bounds the background retries`() {
        var now = 0L
        var scheduleCalls = 0
        var factoryCalls = 0
        val queued = mutableListOf<Runnable>()
        val notifier =
            ShimToastNotifier(
                sinkFactory = {
                    factoryCalls++
                    null
                },
                scheduleRetry = {
                    scheduleCalls++
                    queued += it
                    true
                },
                clock = { now },
            )

        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        repeat(10) {
            now += RETRY_DELAYS_MS.last()
            notifier.notify("t", "m", target(), AttentionEvent.DONE)
            while (queued.isNotEmpty()) queued.removeAt(0).run()
        }

        // Initial attempt plus one per RETRY_DELAYS_MS slot; later deliveries
        // stay on the cached failure instead of re-extracting the DLL.
        assertEquals(1 + RETRY_DELAYS_MS.size, factoryCalls)
        assertEquals(RETRY_DELAYS_MS.size, scheduleCalls)
    }

    @Test
    fun `drops a shim that resolves after disposal`() {
        var now = 0L
        var ready: CloseAwareSink? = null
        val queued = mutableListOf<Runnable>()
        val notifier =
            ShimToastNotifier(
                sinkFactory = { ready },
                scheduleRetry = {
                    queued += it
                    true
                },
                clock = { now },
            )

        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        now = RETRY_DELAYS_MS[0]
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
        assertEquals(1, queued.size)

        notifier.close()
        ready = CloseAwareSink()
        queued.removeAt(0).run()

        // The retry must not resurrect a backend after the plugin was disposed.
        assertTrue(ready.closed)
        assertFalse(notifier.notify("t", "m", target(), AttentionEvent.DONE))
    }
}

/** A sink that reports whether the notifier released it on close. */
private class CloseAwareSink :
    ToastSink,
    AutoCloseable {
    var closed = false

    override fun show(
        xml: String,
        tag: String,
        key: String,
        onActivated: (ActivatedToast) -> Unit,
        onFailure: () -> Unit,
    ): Boolean = true

    override fun close(key: String) = Unit

    override fun closeAll() = Unit

    override fun close() {
        closed = true
    }
}
