package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionAttentionClearedTest {

    private class RecordingSink : ToastSink {
        val closed = mutableListOf<String>()

        override fun show(
            xml: String,
            tag: String,
            key: String,
            onActivated: (ActivatedToast) -> Unit,
            onFailure: () -> Unit,
        ): Boolean = true

        override fun close(key: String) {
            closed += key
        }

        override fun closeAll() = Unit
    }

    @Test
    fun `closing a request closes the matching toast`() {
        val sink = RecordingSink()
        val notifier = ShimToastNotifier({ sink })
        // close() must not resolve the shim itself (it runs on the EDT), so the
        // toast has to exist first.
        notifier.notify(
            "t",
            "m",
            AttentionTarget("ses_1", requestId = "permission-1"),
            AttentionEvent.PERMISSION,
            listOf(AttentionChoice("allow", "Allow", isReject = false)),
        )

        notifier.close("permission-1")

        assertEquals(listOf("permission-1"), sink.closed)
    }
}
