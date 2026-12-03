package org.deveco.code.session.model

import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeBlocksTest {
    @Test
    fun `uses the last code block from the latest assistant reply`() {
        val messages = listOf(
            agent("first", "```kotlin\nval first = 1\n```"),
            agent("latest", "Intro\n```kt\nval one = 1\n```\nText\n```ts\nconst two = 2\n```"),
        )

        assertEquals(
            MarkdownCodeBlock("ts", "const two = 2"),
            latestAssistantCodeBlock(messages),
        )
    }

    @Test
    fun `skips user and reasoning code blocks`() {
        val messages = listOf(
            ConversationItem.User(ConversationInput.text("user", "```kotlin\nuserCode()\n```")),
            ConversationItem.Assistant.Thought("thought", "```kotlin\nthoughtCode()\n```"),
            agent("assistant", "```kotlin\nassistantCode()\n```"),
        )

        assertEquals(
            MarkdownCodeBlock("kotlin", "assistantCode()"),
            latestAssistantCodeBlock(messages),
        )
    }

    @Test
    fun `returns null when no completed code fence exists`() {
        val messages = listOf(
            agent("plain", "No code here"),
            agent("unclosed", "```kotlin\nval unfinished = true"),
        )

        assertNull(latestAssistantCodeBlock(messages))
    }

    @Test
    fun `supports indented fences and tilde fences`() {
        val messages = listOf(
            agent("indented", "  ```java\n  int value = 1;\n  ```"),
            agent("tilde", "~~~python\nprint('ok')\n~~~"),
        )

        assertEquals(
            MarkdownCodeBlock("python", "print('ok')"),
            latestAssistantCodeBlock(messages),
        )
        assertEquals(
            MarkdownCodeBlock("java", "  int value = 1;"),
            markdownCodeBlocks(messages.first().text).single(),
        )
    }

    @Test
    fun `supports nested longer fences`() {
        val shortened = markdownCodeBlocks(
            "````markdown\n```kotlin\nval nested = true\n```\n````",
        )
        assertEquals(
            listOf(MarkdownCodeBlock("markdown", "```kotlin\nval nested = true\n```")),
            shortened,
        )

        val longerClose = markdownCodeBlocks("```kotlin\nval closed = true\n````")
        assertEquals(listOf(MarkdownCodeBlock("kotlin", "val closed = true")), longerClose)
    }

    @Test
    fun `keeps same-length nested fences inside a markdown block`() {
        val markdown = "```markdown\n" +
            "# 项目说明\n\n" +
            "## 代码示例\n" +
            "```ts\n" +
            "function greet() {}\n" +
            "```\n\n" +
            "## 表格\n" +
            "```"

        assertEquals(
            listOf(
                MarkdownCodeBlock(
                    "markdown",
                    "# 项目说明\n\n## 代码示例\n```ts\nfunction greet() {}\n```\n\n## 表格",
                ),
            ),
            markdownCodeBlocks(markdown),
        )
    }

    @Test
    fun `ignores invalid or deeply indented fences`() {
        assertEquals(emptyList<MarkdownCodeBlock>(), markdownCodeBlocks("```kotlin```\nnot code\n```"))
        assertEquals(emptyList<MarkdownCodeBlock>(), markdownCodeBlocks("    ```kotlin\nnot code\n    ```"))
    }

    @Test
    fun `reads the language token instead of fence metadata`() {
        assertEquals(
            MarkdownCodeBlock("ets", "let answer = 42"),
            markdownCodeBlocks("```ets title=\"Index.ets\"\nlet answer = 42\n```").single(),
        )
        assertEquals(
            MarkdownCodeBlock(null, "let answer = 42"),
            markdownCodeBlocks("```path=src/Index.ets\nlet answer = 42\n```").single(),
        )
    }

    private fun agent(id: String, text: String) = ConversationItem.Assistant.Text(id, text)
}
