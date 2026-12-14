package org.deveco.code.session.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTableTextTest {
    @Test
    fun `serializes rendered tables back to markdown`() {
        val table = MarkdownDocumentParser.parse(
            """
            | 项 | 值 |
            | :- | -: |
            | Bundle | `com.example.app` |
            | 名称 | a \| b |
            """.trimIndent(),
        ).single() as MarkdownBlockNode.Table

        assertEquals(
            """
            | 项 | 值 |
            | :--- | ---: |
            | Bundle | `com.example.app` |
            | 名称 | a \| b |
            """.trimIndent(),
            tableToMarkdown(table),
        )
    }
}
