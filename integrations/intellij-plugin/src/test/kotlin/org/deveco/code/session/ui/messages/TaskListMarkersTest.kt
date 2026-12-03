package org.deveco.code.session.ui.messages

import org.jetbrains.jewel.markdown.InlineMarkdown
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.jetbrains.jewel.markdown.processing.MarkdownProcessor
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskListMarkersTest {

    @Test
    fun `renders open and completed task items`() {
        assertEquals(
            """
                - ☐ Inspect the build
                - ☑ Verify the tests
                - ☑ Ship the change
            """.trimIndent(),
            renderTaskListMarkers(
                """
                    - [ ] Inspect the build
                    - [x] Verify the tests
                    - [X] Ship the change
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `supports ordered lists and block quotes`() {
        assertEquals(
            """
                > 1. ☐ First task
                > > - ☑ Nested task
                2. ☐ Second task
                - ☐ Parent task
                  - ☑ Nested task
            """.trimIndent(),
            renderTaskListMarkers(
                """
                    > 1. [ ] First task
                    > > - [x] Nested task
                    2. [ ] Second task
                    - [ ] Parent task
                      - [x] Nested task
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `leaves code and ordinary brackets unchanged`() {
        val markdown = """
            ```markdown
            - [ ] fenced task
            ```

                - [ ] indented task

            The literal markers [ ] and [x] are not a list.
            - Inline `[ ]` code is not a task marker.
            - [ ] Inspect `src/Main.kt:42`.
        """.trimIndent()

        assertEquals(
            """
                ```markdown
                - [ ] fenced task
                ```

                    - [ ] indented task

                The literal markers [ ] and [x] are not a list.
                - Inline `[ ]` code is not a task marker.
                - ☐ Inspect [`src/Main.kt:42`](<src/Main.kt:42>).
            """.trimIndent(),
            prepareMarkdownForRendering(markdown),
        )
    }

    @Test
    fun `checkboxes become list item text`() {
        val list = MarkdownProcessor()
            .processMarkdownDocument(renderTaskListMarkers("- [ ] Open\n- [x] Done"))
            .single() as MarkdownBlock.ListBlock.UnorderedList
        val itemText = list.children.map { item ->
            (item.children.single() as MarkdownBlock.Paragraph)
                .inlineContent
                .joinToString("") { inline -> (inline as InlineMarkdown.Text).content }
        }

        assertEquals(listOf("☐ Open", "☑ Done"), itemText)
    }
}
