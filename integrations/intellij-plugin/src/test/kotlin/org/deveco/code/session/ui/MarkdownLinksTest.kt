package org.deveco.code.session.ui

import org.deveco.code.session.model.parseFileUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MarkdownLinksTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `keeps safe external links unchanged`() {
        assertEquals(
            MarkdownLinkTarget.External("https://example.com/docs?q=one#L42"),
            resolveMarkdownLink("https://example.com/docs?q=one#L42", null),
        )
        assertEquals(
            MarkdownLinkTarget.External("http://localhost:3000"),
            resolveMarkdownLink("http://localhost:3000", null),
        )
        assertEquals(
            MarkdownLinkTarget.External("mailto:dev@example.com"),
            resolveMarkdownLink("mailto:dev@example.com", null),
        )
    }

    @Test
    fun `rejects unsafe or unsupported schemes`() {
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("javascript:alert(1)", null))
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("data:text/html,test", null))
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("vscode://file/tmp/Main.kt", null))
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("jetbrains://idea/navigate", null))
    }

    @Test
    fun `resolves profiler jump links as ide actions`() {
        val link = "deveco-studio://profiler/sessions/sessionid?sessionID=1&startTime=12121212"

        assertEquals(MarkdownLinkTarget.IdeAction(link), resolveMarkdownLink(link, null))
        assertEquals(
            MarkdownLinkTarget.IdeAction("deveco-studio://profiler"),
            resolveMarkdownLink("deveco-studio://profiler", null),
        )
        assertEquals(
            MarkdownLinkTarget.Ignore,
            resolveMarkdownLink("deveco-studio://other?sessionID=1", null),
        )
    }

    @Test
    fun `resolves relative links with line suffixes`() {
        val base = temp.newFolder("project").absolutePath

        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 42),
            resolveMarkdownLink("src/Main.kt:42", base),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 12, 20),
            resolveMarkdownLink("src/Main.kt#L12-L20", base),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 12, 20),
            resolveMarkdownLink("src/Main.kt#L12-20", base),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "docs/My File.md").path, 7, 7, 3),
            resolveMarkdownLink("docs/My%20File.md:7:3", base),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 12, 20, 4),
            resolveMarkdownLink("src/Main.kt#L12C4-L20", base),
        )
    }

    @Test
    fun `resolves absolute file links and file URIs`() {
        val file = temp.newFile("Main.kt")
        val fileUri = file.toURI().toString() + "#L9-L14"

        assertEquals(
            MarkdownLinkTarget.LocalFile(file.path, 9, 14),
            resolveMarkdownLink(fileUri, null),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(file.path, 9, 14, 5),
            resolveMarkdownLink(file.toURI().toString() + "#L9C5-L14", null),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(file.path, 9, 9, 2),
            resolveMarkdownLink(file.toURI().toString() + ":9:2", null),
        )
        assertEquals(
            MarkdownLinkTarget.LocalFile(file.path, 3),
            resolveMarkdownLink("${file.path}:3", null),
        )
    }

    @Test
    fun `ignores anchors and relative links without a project base`() {
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("#install", null))
        assertEquals(MarkdownLinkTarget.Ignore, resolveMarkdownLink("src/Main.kt:8", null))
    }

    @Test
    fun `file uris keep encoded query and fragment characters in file names`() {
        val base = temp.newFolder("encoded-project").toPath()
        val baseUri = base.toUri().toString().trimEnd('/')

        assertEquals(
            MarkdownLinkTarget.LocalFile(base.resolve("report#1.html").toString(), 1, 1),
            resolveMarkdownLink("$baseUri/report%231.html", null),
        )
        assertTrue(parseFileUri("$baseUri/report%3F1.html")?.path.orEmpty().endsWith("report?1.html"))
        assertEquals(
            MarkdownLinkTarget.LocalFile(base.resolve("report#L10").toString(), 1, 1),
            resolveMarkdownLink("$baseUri/report%23L10", null),
        )
    }

    @Test
    fun `normalizes reversed line ranges to the starting line`() {
        val base = temp.newFolder("range-project").absolutePath

        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 20, 20),
            resolveMarkdownLink("src/Main.kt#L20-L12", base),
        )
    }
}
