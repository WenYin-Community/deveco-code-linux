package org.deveco.code.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.charset.StandardCharsets

internal class TextFileSnapshotTest {
    @Test
    fun `utf16 bom text decodes with both byte orders`() {
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "redir1\r\n".toByteArray(StandardCharsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "redir1\r\n".toByteArray(StandardCharsets.UTF_16BE)

        assertEquals(TextFileSnapshot.Text("redir1\r\n"), readTextFileSnapshot(le))
        assertEquals(TextFileSnapshot.Text("redir1\r\n"), readTextFileSnapshot(be))
    }

    @Test
    fun `malformed or non text utf16 bom stays binary`() {
        val prefix = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val embeddedNull = prefix + "a\u0000".toByteArray(StandardCharsets.UTF_16LE)
        val oddPayload = prefix + byteArrayOf(0x41, 0x00, 0x42)
        val loneSurrogate = prefix + byteArrayOf(0x00, 0xD8.toByte(), 0x41, 0x00)
        val utf32 = prefix + byteArrayOf(0x00, 0x00, 0x41, 0x00)

        listOf(embeddedNull, oddPayload, loneSurrogate, utf32).forEach {
            assertSame(TextFileSnapshot.BinaryOrOversized, readTextFileSnapshot(it))
        }
    }

    @Test
    fun `binary and invalid utf8 without bom stay binary`() {
        assertSame(TextFileSnapshot.BinaryOrOversized, readTextFileSnapshot(byteArrayOf(0x41, 0x00, 0x42)))
        assertSame(TextFileSnapshot.BinaryOrOversized, readTextFileSnapshot(byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals(TextFileSnapshot.Text("plain\r\n"), readTextFileSnapshot("plain\r\n".toByteArray()))
    }
}
