package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Paths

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

    @Test
    fun `local reports use an internal file source without widening the address bar`() {
        val source = Paths.get("project", "reports", "report.html").toAbsolutePath().normalize()
        val url = localFileBrowserUrl(source.toString())!!
        val sibling = localFileBrowserUrl(source.parent.resolve("report.css").toString())!!
        val outside = localFileBrowserUrl(source.parent.resolveSibling("secret.txt").toString())!!

        assertTrue(isLocalFileBrowserUrl(url))
        assertNull(normalizeAddress(url))
        assertEquals(url, externalBrowserAddress(url))
        assertTrue(isAllowedLocalBrowserFile(url, source.toString()))
        assertTrue(isAllowedLocalBrowserFile("$url#summary", source.toString()))
        assertTrue(isAllowedLocalBrowserFile("$url?view=full", source.toString()))
        assertTrue(isAllowedLocalBrowserFile(sibling, source.toString()))
        assertFalse(isAllowedLocalBrowserFile(outside, source.toString()))
        assertFalse(isAllowedLocalBrowserFile(localFileBrowserUrl(source.parent.toString())!!, source.toString()))
        assertTrue(shouldBlockLocalBrowserResource(sibling, source.toString(), null))
        assertFalse(shouldBlockLocalBrowserResource("https://example.com/report.css", source.toString(), null))
        assertFalse(shouldBlockLocalBrowserResource(outside, null, url))
        assertTrue(shouldBlockLocalBrowserResource(outside, source.toString(), url))
        assertTrue(
            shouldBlockLocalBrowserResource(localFileBrowserUrl(source.parent.toString())!!, source.toString(), url),
        )
        assertTrue(shouldBlockLocalBrowserResource("file:///%ZZ", source.toString(), url))
        assertFalse(shouldBlockLocalBrowserResource(sibling, source.toString(), url))
        assertTrue(shouldBlockLocalBrowserResource(sibling, source.toString(), "https://example.com/"))
        assertTrue(shouldBlockLocalBrowserResource(outside, source.toString(), "https://example.com/"))
        assertFalse(
            shouldBlockLocalBrowserResource("https://example.com/a.css", source.toString(), "https://example.com/"),
        )
        assertTrue(shouldBlockLocalBrowserResource(sibling, source.toString(), "about:blank"))
        assertTrue(shouldBlockLocalBrowserResource(sibling, source.toString(), ""))
        assertTrue(shouldBlockLocalBrowserResource(outside, source.toString(), url))
        assertFalse(isLocalReportDocument("about:blank", source.toString()))
        assertFalse(isLocalReportDocument("", source.toString()))
        assertFalse(isLocalReportDocument(null, source.toString()))
        assertTrue(isLocalReportDocument(url, source.toString()))
        assertFalse(isLocalReportDocument("https://example.com/", source.toString()))
        assertEquals(url, effectiveDocumentUrl(true, "https://example.com/", url, null))
        assertEquals("https://example.com/", effectiveDocumentUrl(true, "https://example.com/", null, url))
        assertEquals(url, effectiveDocumentUrl(false, "about:blank", "https://example.com/", url))
        assertEquals("https://example.com/", effectiveDocumentUrl(false, "https://example.com/", url, url))
    }
}
