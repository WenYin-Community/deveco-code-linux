package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Core address-bar navigation and scheme safety. */
internal class BrowserAddressTest {
    @Test
    fun `bare hosts get https and explicit schemes are preserved`() {
        assertEquals("https://example.com", normalizeAddress("example.com"))
        assertEquals("https://example.com", normalizeAddress("  example.com  "))
        assertEquals("http://localhost:5173/", normalizeAddress("http://localhost:5173/"))
        assertEquals("https://example.com/a?b=c", normalizeAddress("https://example.com/a?b=c"))
        assertEquals("http://example.com/a", normalizeAddress("HTTP://example.com/a"))
    }

    @Test
    fun `non-web hostless and single-label inputs are rejected`() {
        assertNull(normalizeAddress(""))
        assertNull(normalizeAddress("   "))
        assertNull(normalizeAddress("file:///C:/work/secret.txt"))
        assertNull(normalizeAddress("javascript:alert(1)"))
        assertNull(normalizeAddress("about:blank"))
        assertNull(normalizeAddress("https://"))
        assertNull(normalizeAddress("src/main/Test.kt"))
        assertNull(normalizeAddress("README"))
        assertNull(normalizeAddress("C:/work/Test.ets"))
    }
}
