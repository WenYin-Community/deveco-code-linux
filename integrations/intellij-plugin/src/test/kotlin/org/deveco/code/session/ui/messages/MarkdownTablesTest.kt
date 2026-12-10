package org.deveco.code.session.ui.messages

import org.deveco.code.session.ui.createSessionMarkdownProcessor
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTablesTest {

    @Test
    fun `separates a table directly following a heading`() {
        val markdown = """
            **结构一览**
            | 部分 | 内容 |
            |---|---|
            | entry | UIAbility |
        """.trimIndent()

        assertEquals(
            """
                **结构一览**

                | 部分 | 内容 |
                |---|---|
                | entry | UIAbility |
            """.trimIndent(),
            separateMarkdownTables(markdown),
        )
    }

    @Test
    fun `separates a table from following text`() {
        val markdown = """
            | Name | Status |
            |---|---|
            | Build | Pass |
            Done.
        """.trimIndent()

        assertEquals(
            """
                | Name | Status |
                |---|---|
                | Build | Pass |

                Done.
            """.trimIndent(),
            separateMarkdownTables(markdown),
        )
    }

    @Test
    fun `leaves fenced code unchanged`() {
        val markdown = """
            ```text
            Heading
            | Name | Status |
            |---|---|
            ```
        """.trimIndent()

        assertEquals(markdown, separateMarkdownTables(markdown))
    }

    @Test
    fun `adjacent table parses as a table block`() {
        val blocks = createSessionMarkdownProcessor().processMarkdownDocument(
            prepareMarkdownForRendering(
                """
                    **结构一览**
                    | 部分 | 内容 |
                    |---|---|
                    | entry | UIAbility |
                """.trimIndent(),
            ),
        )

        assertEquals(2, blocks.size)
        assertTrue(blocks.last() is MarkdownBlock.CustomBlock)
    }
}
