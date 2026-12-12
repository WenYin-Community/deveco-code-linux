package org.deveco.code.attention

import com.sun.jna.Pointer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MacToastTest {

    private fun choice(id: String, label: String, reject: Boolean = false) = AttentionChoice(id, label, reject)

    private fun target(sessionId: String, requestId: String? = null) =
        AttentionTarget(sessionId, "/work/project", "title", requestId)

    private val direct = Executor { runnable -> runnable.run() }

    // ── payload ──────────────────────────────────────────────────────────────

    @Test
    fun `builds a json payload with escaped values`() {
        val payload = macNotifyPayload(
            key = "permission-1",
            title = "A\"B",
            body = "line\nbreak\\",
            choices = emptyList(),
        )
        assertEquals(
            "{\"id\":\"permission-1\",\"title\":\"A\\\"B\",\"body\":\"line\\nbreak\\\\\"," +
                "\"actions\":[],\"reply\":false,\"placeholder\":\"\",\"submit\":\"\"}",
            payload,
        )
    }

    @Test
    fun `maps choices to answer actions`() {
        val payload = macNotifyPayload(
            key = "k",
            title = "t",
            body = "b",
            choices = listOf(choice("once", "Allow"), choice("deny", "Deny", reject = true)),
        )
        assertTrue(payload.contains("\"id\":\"answer:once\""))
        assertTrue(payload.contains("\"label\":\"Deny\""))
        assertTrue(payload.contains("\"destructive\":true"))
        // Completion/error notifications never ask for a reply.
        assertTrue(payload.contains("\"reply\":false"))
    }

    @Test
    fun `maps view details to an open action`() {
        val payload = macNotifyPayload(
            key = "k",
            title = "t",
            body = "b",
            choices = listOf(AttentionChoice("details", "View details", false, AttentionAction.Open)),
        )
        assertTrue(payload.contains("\"id\":\"open:details\""))
        assertFalse(payload.contains("answer:"))
    }

    @Test
    fun `uses the full action budget when there is no reply box`() {
        val payload = macNotifyPayload(
            key = "k",
            title = "t",
            body = "b",
            choices = listOf(choice("a", "A"), choice("b", "B"), choice("c", "C"), choice("d", "D")),
        )
        assertTrue(payload.contains("answer:d"))
    }

    @Test
    fun `keeps a rejection path when the budget truncates`() {
        val payload = macNotifyPayload(
            key = "k",
            title = "t",
            body = "b",
            choices = listOf(
                choice("a", "A"),
                choice("b", "B"),
                choice("c", "C"),
                choice("d", "D"),
                choice("e", "Later", reject = true),
            ),
        )
        assertTrue(payload.contains("answer:e"))
        assertFalse(payload.contains("answer:d"))
    }

    @Test
    fun `drops blank and duplicate choices`() {
        val payload = macNotifyPayload(
            key = "k",
            title = "t",
            body = "b",
            choices = listOf(
                choice("", "No id"),
                choice("a", " "),
                choice("dup", "First"),
                choice("dup", "Second"),
            ),
        )
        assertFalse(payload.contains("No id"))
        assertFalse(payload.contains("\"label\":\" \""))
        assertEquals(1, Regex("answer:dup").findAll(payload).count())
        assertTrue(payload.contains("\"label\":\"First\""))
    }

    // ── activation mapping ───────────────────────────────────────────────────

    @Test
    fun `parses the supported activation ids`() {
        assertEquals(AttentionAction.Open, macAction(MAC_ACTION_DEFAULT))
        assertEquals(AttentionAction.Open, macAction("open:details"))
        assertEquals(AttentionAction.Answer("once"), macAction("answer:once"))
    }

    @Test
    fun `ignores unknown activation ids`() {
        assertNull(macAction(MAC_ACTION_DISMISS))
        assertNull(macAction("open:"))
        assertNull(macAction("answer:"))
        assertNull(macAction(""))
        // A reply action from an older build is ignored, not routed.
        assertNull(macAction("reply"))
    }

    // ── delivery ─────────────────────────────────────────────────────────────

    @Test
    fun `skips delivery when the shim cannot load`() {
        val notifier = MacToastNotifier(libraryFactory = { null }, executor = direct)

        // No alternate backend: delivery is skipped when the shim cannot load.
        assertTrue(notifier.notify("t", "b", target("ses_1"), AttentionEvent.DONE))
    }

    @Test
    fun `stops after a failed show instead of re-posting elsewhere`() {
        val fake = FakeLibrary(showResult = 0L, error = "addRequest failed")
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)

        notifier.notify("t", "b", target("ses_1"), AttentionEvent.DONE)

        assertEquals(1, fake.showCalls)
    }

    @Test
    fun `init failure skips delivery`() {
        val fake = FakeLibrary(initResult = 1)
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)

        notifier.notify("t", "b", target("ses_1"), AttentionEvent.DONE)

        assertEquals(0, fake.showCalls)
    }

    @Test
    fun `close closes a notification queued just before shutdown`() {
        val initEntered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val fake = FakeLibrary(onInit = {
            initEntered.countDown()
            releaseInit.await(5, TimeUnit.SECONDS)
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val notifier = MacToastNotifier(libraryFactory = { fake }, executor = executor)
            notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.DONE)
            assertTrue(initEntered.await(5, TimeUnit.SECONDS))

            notifier.close()
            releaseInit.countDown()

            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals(listOf("req-1"), fake.closed)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `serializes close after an in-flight show`() {
        val showEntered = CountDownLatch(1)
        val releaseShow = CountDownLatch(1)
        val fake = FakeLibrary(onShow = {
            showEntered.countDown()
            releaseShow.await(5, TimeUnit.SECONDS)
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val notifier = MacToastNotifier(libraryFactory = { fake }, executor = executor)
            notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.PERMISSION)

            assertTrue(showEntered.await(5, TimeUnit.SECONDS))
            notifier.close("req-1")
            releaseShow.countDown()

            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("req-1"), fake.closed)
        } finally {
            executor.shutdownNow()
        }
    }

    // ── activation routing ───────────────────────────────────────────────────

    @Test
    fun `close before the shim resolves still removes the notification`() {
        val initEntered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val fake = FakeLibrary(onInit = {
            initEntered.countDown()
            releaseInit.await(5, TimeUnit.SECONDS)
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val notifier = MacToastNotifier(libraryFactory = { fake }, executor = executor)
            notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.PERMISSION)

            assertTrue(initEntered.await(5, TimeUnit.SECONDS))
            notifier.close("req-1")
            releaseInit.countDown()

            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("req-1"), fake.closed)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `rejects a dylib built for another ABI`() {
        assertTrue(macApiSupported(FakeLibrary()))
        assertFalse(macApiSupported(FakeLibrary(apiVersion = 1)))
        // A dylib without the version symbol must be rejected, not guessed at.
        assertFalse(macApiSupported(FakeLibrary().apply { versionMissing = true }))
    }

    @Test
    fun `routes an activation to the dispatcher`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)
        val routed = mutableListOf<AttentionAction>()
        notifier.dispatch = { _, action -> routed += action }

        val target = target("ses_1", requestId = "req-1")
        notifier.notify("t", "b", target, AttentionEvent.PERMISSION)
        fake.callback!!.invoke("req-1", "answer:once", null, null)

        assertEquals(listOf(AttentionAction.Answer("once")), routed)
        // An activated notification is also removed from Notification Center.
        assertEquals(listOf("req-1"), fake.closed)
    }

    @Test
    fun `ignores an activation after the notification was closed`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)
        val routed = mutableListOf<AttentionAction>()
        notifier.dispatch = { _, action -> routed += action }

        notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.DONE)
        notifier.close("req-1")
        fake.callback!!.invoke("req-1", MAC_ACTION_DEFAULT, null, null)

        assertTrue(routed.isEmpty())
    }

    @Test
    fun `a dismissal clears the target without dispatching`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)
        var dispatched = 0
        notifier.dispatch = { _, _ -> dispatched++ }

        notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.DONE)
        fake.callback!!.invoke("req-1", MAC_ACTION_DISMISS, null, null)
        fake.callback!!.invoke("req-1", MAC_ACTION_DEFAULT, null, null)

        assertEquals(0, dispatched)
    }

    @Test
    fun `dispose removes only notifications this notifier delivered`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)

        notifier.notify("t", "b", target("ses_1", requestId = "req-1"), AttentionEvent.DONE)
        notifier.notify("t", "b", target("ses_2", requestId = "req-2"), AttentionEvent.DONE)
        notifier.close("req-2")
        notifier.close()

        assertEquals(listOf("req-2", "req-1"), fake.closed)
    }

    @Test
    fun `a legacy reply activation is ignored instead of closing the notification`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)
        var dispatched = 0
        notifier.dispatch = { _, _ -> dispatched++ }
        notifier.notify("t", "b", target("ses_1"), AttentionEvent.DONE)

        val key = fake.shown.single()
        fake.callback!!.invoke(key, "reply", "hello", null)

        // No inline reply any more: the activation is dropped and nothing closes.
        assertEquals(0, dispatched)
        assertTrue(fake.closed.isEmpty())
    }

    @Test
    fun `close unregisters the native callback and shuts the executor down`() {
        val fake = FakeLibrary()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val notifier = MacToastNotifier(libraryFactory = { fake }, executor = executor)
            notifier.notify("t", "b", target("ses_1"), AttentionEvent.DONE)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertNotNull(fake.callback)

            notifier.close()

            assertTrue(executor.isShutdown)
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertNull(fake.callback)
            assertEquals(1, fake.shutdownCalls)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `caps the target ledger and removes the oldest notification`() {
        val fake = FakeLibrary()
        val notifier = MacToastNotifier(libraryFactory = { fake }, executor = direct)

        repeat(MAX_LIVE_TOASTS + 1) {
            notifier.notify("t", "m", target("ses_1"), AttentionEvent.DONE)
        }

        // The oldest delivery is removed from the center and the native ledger
        // before the 257th is added, so the map cannot grow past the cap.
        assertEquals(1, fake.closed.size)
        assertEquals(fake.shown.first(), fake.closed.single())
    }

    private class FakeLibrary(
        var initResult: Int = 0,
        var apiVersion: Int = 2,
        var showResult: Long = 1L,
        var error: String? = null,
        private val onShow: (() -> Unit)? = null,
        private val onInit: (() -> Unit)? = null,
    ) : MacNotifyLibrary {
        var callback: MacNotifyCallback? = null
        var showCalls = 0
        var versionMissing = false
        var shutdownCalls = 0
        val closed = mutableListOf<String>()
        val shown = mutableListOf<String>()

        override fun DevNotifyApiVersion(): Int =
            if (versionMissing) throw UnsatisfiedLinkError("DevNotifyApiVersion") else apiVersion

        override fun DevNotifyInit(appNameUtf8: String?): Int {
            onInit?.invoke()
            return initResult
        }

        override fun DevNotifyShow(jsonUtf8: String?): Long {
            showCalls++
            Regex("\"id\":\"([^\"]*)\"").find(jsonUtf8.orEmpty())?.let { shown += it.groupValues[1] }
            onShow?.invoke()
            return showResult
        }

        override fun DevNotifyClose(idUtf8: String?): Int {
            closed += idUtf8.orEmpty()
            return 0
        }

        override fun DevNotifyShutdown(): Int {
            shutdownCalls++
            return 0
        }

        override fun DevNotifySetCallback(callback: MacNotifyCallback?, user: Pointer?) {
            this.callback = callback
        }

        override fun DevNotifyLastError(): String? = error
    }
}
