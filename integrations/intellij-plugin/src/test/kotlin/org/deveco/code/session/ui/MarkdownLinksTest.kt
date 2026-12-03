package org.deveco.code.session.ui

import org.junit.Assert.assertEquals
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
            MarkdownLinkTarget.LocalFile(File(base, "docs/My File.md").path, 7),
            resolveMarkdownLink("docs/My%20File.md:7:3", base),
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
    fun `normalizes reversed line ranges to the starting line`() {
        val base = temp.newFolder("range-project").absolutePath

        assertEquals(
            MarkdownLinkTarget.LocalFile(File(base, "src/Main.kt").path, 20, 20),
            resolveMarkdownLink("src/Main.kt#L20-L12", base),
        )
    }
}
