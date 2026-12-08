package org.deveco.code.session.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class SessionLinkTest {
    @Test
    fun `http and mail links keep their executable schemes`() {
        assertEquals(
            SessionLinkTarget.Http("https://example.com/docs?q=1"),
            parseSessionLink("https://example.com/docs?q=1"),
        )
        assertEquals(
            SessionLinkTarget.Http("http://localhost:8080/path"),
            parseSessionLink("<http://localhost:8080/path>"),
        )
        assertEquals(
            SessionLinkTarget.Mail("mailto:developer@example.com"),
            parseSessionLink("mailto:developer@example.com"),
        )
        assertEquals(
            SessionLinkTarget.Mail("mailto:developer@example.com?subject=Hi"),
            parseSessionLink("mailto:developer@example.com?subject=Hi"),
        )
    }

    @Test
    fun `file links support hash and colon line ranges`() {
        assertEquals(
            SessionLinkTarget.File("src/Main.ets", 10, 20),
            parseSessionLink("src/Main.ets#L10-L20"),
        )
        assertEquals(
            SessionLinkTarget.File("src/Main.ets", 10, 10),
            parseSessionLink("src/Main.ets#L10"),
        )
        assertEquals(
            SessionLinkTarget.File("src/Main.ets", 10, 10),
            parseSessionLink("src/Main.ets:10:4"),
        )
        assertEquals(
            SessionLinkTarget.File("C:\\project\\Main.ets", 7, 7),
            parseSessionLink("C:\\project\\Main.ets:7"),
        )
    }

    @Test
    fun `unsafe and unknown schemes are rejected`() {
        assertNull(parseSessionLink("javascript:alert(1)"))
        assertNull(parseSessionLink("data:image/png;base64,AAAA"))
        assertNull(parseSessionLink("file:///C:/secret.txt"))
        assertNull(parseSessionLink("vscode://file/C:/secret.txt"))
        assertNull(parseSessionLink(""))
    }
}
