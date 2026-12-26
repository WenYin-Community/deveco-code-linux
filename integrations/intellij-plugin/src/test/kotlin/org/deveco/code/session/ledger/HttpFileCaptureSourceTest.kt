package org.deveco.code.session.ledger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class HttpFileCaptureSourceTest {
    @Test
    fun `only protocol version one enables capture`() {
        assertEquals(
            FileCaptureProtocol(version = 1, captureEnabled = true, known = true, reachable = true),
            FileCaptureProtocol.fromCapabilities(version = 1, enabled = true),
        )
        assertEquals(
            FileCaptureProtocol(version = 2, captureEnabled = false, known = false, reachable = true),
            FileCaptureProtocol.fromCapabilities(version = 2, enabled = true),
        )
    }

    @Test
    fun `http source finds latest capture by call and reports incomplete state`() {
        val first = capture("one", callId = "call", committed = true)
        val second = capture("two", callId = "call", committed = false)
        val source = HttpFileCaptureSource(
            protocol = { FileCaptureProtocol(1, true, true, true) },
            receipts = { listOf(first, second) },
            version = { _, _ -> null },
        )

        assertEquals("two", source.find("session", "call")?.captureId)
        assertNull(source.find("session", "missing"))
        assertEquals(
            listOf(FileLedgerNotice("a.txt", FileLedgerNoticeReason.CAPTURE_INCOMPLETE)),
            source.incomplete("session"),
        )
    }

    @Test
    fun `http source delegates protocol and version reads`() {
        val versions = mutableListOf<Pair<String, String>>()
        val source = HttpFileCaptureSource(
            protocol = { FileCaptureProtocol(1, false, true, true) },
            receipts = { emptyList() },
            version = { sessionId, versionId ->
                versions += sessionId to versionId
                byteArrayOf(1, 2, 3)
            },
        )

        assertArrayEquals(byteArrayOf(1, 2, 3), source.readVersion("session", "v1"))
        assertEquals(FileCaptureProtocol(1, false, true, true), source.protocol())
        assertEquals(listOf("session" to "v1"), versions)
    }

    private fun capture(captureId: String, callId: String, committed: Boolean) = ExternalFileCapture(
        captureId = captureId,
        messageId = "turn",
        callId = callId,
        adapter = "edit",
        files = listOf(CaptureFileRecord(pathRaw = "a.txt")),
        notices = emptyList(),
        committed = committed,
    )
}
