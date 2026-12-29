package org.deveco.code.session.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class SessionLinkTest {
    @get:Rule
    val temp = TemporaryFolder()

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
            SessionLinkTarget.File("src/Main.ets", 10, 10, 4),
            parseSessionLink("src/Main.ets:10:4"),
        )
        assertEquals(
            SessionLinkTarget.File("src/Main.ets", 10, 10, 4),
            parseSessionLink("src/Main.ets#L10C4"),
        )
        assertEquals(
            SessionLinkTarget.File("C:\\project\\Main.ets", 7, 7),
            parseSessionLink("C:\\project\\Main.ets:7"),
        )
    }

    @Test
    fun `file uris decode paths and line column ranges`() {
        val file = temp.newFile("EntryAbility.ets")

        assertEquals(
            SessionLinkTarget.File(file.path, 10, 10, 4),
            parseSessionLink("${file.toURI()}#L10C4"),
        )
        assertEquals(
            SessionLinkTarget.File(file.path, 10, 20, 4),
            parseSessionLink("${file.toURI()}#L10C4-L20"),
        )
        assertEquals(
            SessionLinkTarget.File(file.path, 10, 10),
            parseSessionLink("${file.toURI()}#L10"),
        )
        assertEquals(
            SessionLinkTarget.File(file.path, 10, 10, 4),
            parseSessionLink("${file.toURI()}:10:4"),
        )
    }

    @Test
    fun `html page links have no line while source references keep their line`() {
        val page = parseSessionLink("docs/Report.HTML") as SessionLinkTarget.File
        val source = parseSessionLink("docs/report.html#L10") as SessionLinkTarget.File
        val markdown = parseSessionLink("docs/report.md") as SessionLinkTarget.File
        val uriPage = parseSessionLink("file:///C:/project/Report.HTML") as SessionLinkTarget.File

        assertTrue(page.isHtmlPage)
        assertFalse(source.isHtmlPage)
        assertFalse(markdown.isHtmlPage)
        assertTrue(uriPage.isHtmlPage)
    }

    @Test
    fun `unsafe and unknown schemes are rejected`() {
        assertNull(parseSessionLink("javascript:alert(1)"))
        assertNull(parseSessionLink("data:image/png;base64,AAAA"))
        assertNull(parseSessionLink("vscode://file/C:/secret.txt"))
        assertNull(parseSessionLink(""))
    }

    @Test
    fun `profiler jump links classify as ide actions`() {
        val link = "deveco-studio://profiler?%7B%22type%22%3A%22UNIT_RANGE_JUMP%22%7D"

        assertEquals(SessionLinkTarget.IdeAction(link), parseSessionLink(link))
        assertEquals(
            SessionLinkTarget.IdeAction("deveco-studio://profiler"),
            parseSessionLink("deveco-studio://profiler"),
        )
        assertNull(parseSessionLink("deveco-studio://Profiler.NavigationRequest?type=UNIT_RANGE_JUMP"))
        assertNull(parseSessionLink("deveco-studio://other?sessionID=1"))
        assertNull(parseSessionLink("deveco-studio://profilerx?sessionID=1"))
        assertNull(parseSessionLink("deveco-studio%3A%2F%2Fprofiler%3FsessionID%3D1"))
    }

    @Test
    fun `npm package specs are not file links`() {
        assertNull(parseSessionLink("@ohos/hypium@1.0.29"))
        assertNull(parseSessionLink("@ohos/hamock@1.0.0"))
        assertNull(parseSessionLink("@scope/package@^1.2.3"))
        assertNull(parseSessionLink("@scope/package@1.0.0-beta.1"))
    }

    @Test
    fun `percent encoded windows paths decode to file targets`() {
        assertEquals(
            SessionLinkTarget.File("D:\\HarmonyOS\\Gomoku\\entry\\src\\main\\ets\\model\\GomokuEngine.ets"),
            parseSessionLink("D:%5CHarmonyOS%5CGomoku%5Centry%5Csrc%5Cmain%5Cets%5Cmodel%5CGomokuEngine.ets"),
        )
        assertEquals(
            SessionLinkTarget.File("entry\\src\\Main.ets", 42, 42),
            parseSessionLink("entry%5Csrc%5CMain.ets:42"),
        )
        assertEquals(
            SessionLinkTarget.File("D:\\repo\\Main.ets", 7, 9),
            parseSessionLink("D:%5Crepo%5CMain.ets#L7-L9"),
        )
    }

    @Test
    fun `percent encoded spaces decode once and plus stays literal`() {
        assertEquals(
            SessionLinkTarget.File("entry/src/My File.ets"),
            parseSessionLink("entry/src/My%20File.ets"),
        )
        assertEquals(
            SessionLinkTarget.File("src/a+b.ets"),
            parseSessionLink("src/a+b.ets"),
        )
        assertEquals(
            SessionLinkTarget.File("src/100%20off.ets"),
            parseSessionLink("src/100%2520off.ets"),
        )
        assertEquals(
            SessionLinkTarget.File("src/broken%zz.ets"),
            parseSessionLink("src/broken%zz.ets"),
        )
    }

    @Test
    fun `encoded schemes cannot bypass the scheme policy`() {
        assertNull(parseSessionLink("javascript%3Aalert(1)"))
        assertNull(parseSessionLink("file%3A%2F%2F%2FC%3A%2Fsecret.txt"))
        assertNull(parseSessionLink("https%3A%2F%2Fexample.com"))
        assertNull(parseSessionLink("vscode%3A%2F%2Ffile%2FC%3A%2Fsecret.txt"))
    }

    @Test
    fun `external urls keep their original encoding`() {
        assertEquals(
            SessionLinkTarget.Http("https://example.com/a%20b?q=x+y&lang=%E4%B8%AD%E6%96%87"),
            parseSessionLink("https://example.com/a%20b?q=x+y&lang=%E4%B8%AD%E6%96%87"),
        )
        assertEquals(
            SessionLinkTarget.Mail("mailto:dev@example.com?subject=a%20b+c"),
            parseSessionLink("mailto:dev@example.com?subject=a%20b+c"),
        )
    }
}
