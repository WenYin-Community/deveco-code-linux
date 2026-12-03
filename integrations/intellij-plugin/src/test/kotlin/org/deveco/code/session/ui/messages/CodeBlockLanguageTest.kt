package org.deveco.code.session.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeBlockLanguageTest {
    @Test
    fun `shows friendly labels for known fence aliases`() {
        assertEquals("ArkTS", fenceLanguageLabel("ets"))
        assertEquals("TypeScript", fenceLanguageLabel("TS"))
        assertEquals("JavaScript", fenceLanguageLabel(" js "))
        assertEquals("Shell", fenceLanguageLabel("bash"))
        assertEquals("C++", fenceLanguageLabel("c++"))
        assertEquals("Text", fenceLanguageLabel("plaintext"))
    }

    @Test
    fun `keeps unknown fence language as its label`() {
        assertEquals("customlang", fenceLanguageLabel("customlang"))
        assertEquals("Some Language", fenceLanguageLabel("Some Language"))
    }

    @Test
    fun `hides the label for blank fences`() {
        assertNull(fenceLanguageLabel(null))
        assertNull(fenceLanguageLabel(""))
        assertNull(fenceLanguageLabel("   "))
    }

    @Test
    fun `reads the language token from fence metadata`() {
        assertEquals("kotlin", fenceLanguageToken("kotlin"))
        assertEquals("ets", fenceLanguageToken(" ets title=\"Index.ets\" "))
        assertEquals("python", fenceLanguageToken("python\tlinenos"))
        assertNull(fenceLanguageToken("title=\"Index.ets\""))
        assertNull(fenceLanguageToken("src/Main.kt"))
        assertNull(fenceLanguageToken(null))
        assertNull(fenceLanguageToken("   "))
    }

    @Test
    fun `parses fences with language metadata`() {
        val blocks = parseMarkdownBlocks(
            "Before\n```kotlin title=\"Main.kt\"\nval answer = 42\n```\nAfter",
        )

        assertEquals(3, blocks.size)
        assertEquals("kotlin", blocks[1].language)
        assertEquals("Main.kt", blocks[1].fileNameHint)
        assertEquals("val answer = 42", blocks[1].content)
        assertEquals("After", blocks[2].content)

        val hinted = parseMarkdownBlocks("```title=\"Main.kt\"\nval answer = 42\n```").single()
        assertNull(hinted.language)
        assertEquals("Main.kt", hinted.fileNameHint)
    }

    @Test
    fun `extracts file hints from fence metadata and bare paths`() {
        assertEquals("Main.kt", fenceFileHint("kotlin title=\"Main.kt\""))
        assertEquals("src/Foo.kt", fenceFileHint("kotlin path=src/Foo.kt"))
        assertEquals("src/App.ets", fenceFileHint("ets src/App.ets"))
        assertEquals("My Snippet", fenceFileHint("kotlin title=\"My Snippet\""))
        assertNull(fenceFileHint("kotlin linenos"))
        assertNull(fenceFileHint("kotlin {.numberLines}"))
        assertNull(fenceFileHint("kotlin https://example.com/src/Main.kt"))
        assertNull(fenceFileHint("kotlin file=\"https://example.com/Main.kt\""))
        assertNull(fenceFileHint(null))
        assertEquals("Main.kt", fenceFileLabel("src\\Main.kt"))
        assertNull(fenceFileLabel(".."))
    }

    @Test
    fun `parses tilde fences and longer backtick fences`() {
        val tilde = parseMarkdownBlocks("~~~kotlin\nval tilde = true\n~~~")
        assertEquals(1, tilde.size)
        assertEquals("kotlin", tilde[0].language)
        assertEquals("val tilde = true", tilde[0].content)

        val longer = parseMarkdownBlocks(
            "````markdown\n```kotlin\nval nested = true\n```\n````",
        )
        assertEquals(1, longer.size)
        assertEquals("markdown", longer[0].language)
        assertEquals("```kotlin\nval nested = true\n```", longer[0].content)

        val longerClose = parseMarkdownBlocks("```kotlin\nval closed = true\n````")
        assertEquals(1, longerClose.size)
        assertEquals("val closed = true", longerClose[0].content)
    }

    @Test
    fun `rejects backtick fences whose info string contains backticks`() {
        val markdown = "```kotlin```\nval notCode = true\n```"
        val blocks = parseMarkdownBlocks(markdown)

        assertEquals(1, blocks.size)
        assertEquals(MarkdownBlock.Type.TEXT, blocks[0].type)
        assertEquals(markdown, blocks[0].content)
    }

    @Test
    fun `leaves unclosed fences as markdown text`() {
        val blocks = parseMarkdownBlocks("```kotlin\nval unfinished = true")

        assertEquals(1, blocks.size)
        assertEquals(MarkdownBlock.Type.TEXT, blocks[0].type)
    }

    @Test
    fun `keeps nested fenced blocks inside the outer markdown block`() {
        val markdown = "```markdown\n" +
            "# 项目说明\n\n" +
            "## 代码示例\n" +
            "```ts\n" +
            "function greet() {}\n" +
            "```\n\n" +
            "## 表格\n" +
            "| 名称 | 类型 |\n" +
            "```"

        val blocks = parseMarkdownBlocks(markdown)

        assertEquals(1, blocks.size)
        assertEquals("markdown", blocks.single().language)
        assertEquals(true, blocks.single().content.contains("```ts"))
        assertEquals(true, blocks.single().content.contains("## 表格"))
    }

    @Test
    fun `recovers zero width escaped fences in a markdown document`() {
        val markdown = "```markdown\n" +
            "# ArkTS 示例\n\n" +
            "下面是一个使用 `@ComponentV2` 的计数页面：\n\n" +
            "\u200B```typescript\n" +
            "import { hilog } from '@kit.PerformanceAnalysisKit';\n\n" +
            "@Entry\n" +
            "@ComponentV2\n" +
            "struct CounterPage {\n" +
            "  build() {\n" +
            "    Text(`当前计数：\${this.count}`)\n" +
            "  }\n" +
            "}\n" +
            "\u200B```\n" +
            "```"

        val blocks = parseMarkdownBlocks(unwrapMarkdownDocumentFence(markdown))

        assertEquals(2, blocks.size)
        assertEquals(MarkdownBlock.Type.TEXT, blocks[0].type)
        assertEquals("# ArkTS 示例\n\n下面是一个使用 `@ComponentV2` 的计数页面：", blocks[0].content.trim())
        assertEquals(MarkdownBlock.Type.CODE, blocks[1].type)
        assertEquals("typescript", blocks[1].language)
        assertEquals(
            "import { hilog } from '@kit.PerformanceAnalysisKit';\n\n" +
                "@Entry\n" +
                "@ComponentV2\n" +
                "struct CounterPage {\n" +
                "  build() {\n" +
                "    Text(`当前计数：\${this.count}`)\n" +
                "  }\n" +
                "}",
            blocks[1].content,
        )
    }

    @Test
    fun `unwraps a markdown document fence before rendering`() {
        val markdown = "```markdown\n" +
            "# 标题\n\n" +
            "- [x] 完成\n" +
            "```\n" +
            "[turn_1fchar]"

        assertEquals(
            "# 标题\n\n- [x] 完成\n\n[turn_1fchar]",
            unwrapMarkdownDocumentFence(markdown),
        )
    }

    @Test
    fun `unwraps an unfinished markdown document fence while streaming`() {
        val markdown = "```markdown\n" +
            "# 标题\n\n" +
            "正文仍在生成"

        assertEquals(
            "# 标题\n\n正文仍在生成",
            unwrapMarkdownDocumentFence(markdown, allowUnclosed = true),
        )
    }

    @Test
    fun `streams markdown inside an unfinished document fence as blocks become complete`() {
        val partial = "```markdown\n" +
            "# 标题\n\n" +
            "正文\n\n" +
            "```ts\n" +
            "const value = 1\n" +
            "```\n\n" +
            "后续内容"

        val blocks = parseMarkdownBlocks(
            unwrapMarkdownDocumentFence(partial, allowUnclosed = true),
        )

        assertEquals(
            listOf(MarkdownBlock.Type.TEXT, MarkdownBlock.Type.CODE, MarkdownBlock.Type.TEXT),
            blocks.map { it.type },
        )
        assertEquals("ts", blocks[1].language)
        assertEquals("const value = 1", blocks[1].content)
    }

    @Test
    fun `keeps unfinished markdown fences intact outside streaming`() {
        val markdown = "```markdown\n# 标题\n\n正文仍在生成"

        assertEquals(markdown, unwrapMarkdownDocumentFence(markdown))
    }

    @Test
    fun `does not unwrap ordinary code fences`() {
        val markdown = "```ts\nconst answer = 42\n```"

        assertEquals(markdown, unwrapMarkdownDocumentFence(markdown))
    }

    @Test
    fun `uses a fence longer than any backtick run in the code`() {
        assertEquals(
            "````kotlin\n```\ninner\n```\n````",
            markdownCodeFence("```\ninner\n```", "kotlin"),
        )
    }

    @Test
    fun `maps fences to sensible scratch file extensions`() {
        assertEquals("ets", fenceFileExtension("ets"))
        assertEquals("ts", fenceFileExtension("typescript"))
        assertEquals("cpp", fenceFileExtension("C++"))
        assertEquals("cs", fenceFileExtension("c#"))
        assertEquals("sh", fenceFileExtension("zsh"))
        assertEquals("md", fenceFileExtension("markdown"))
        assertEquals("txt", fenceFileExtension(null))
        assertEquals("customlang", fenceFileExtension("customlang"))
        assertEquals("txt", fenceFileExtension("???"))
    }

    @Test
    fun `infers scratch language from a hinted file name`() {
        assertEquals("kotlin", fenceLanguageFromFileName("src/Main.kt"))
        assertEquals("ets", fenceLanguageFromFileName("App.ets"))
        assertEquals("typescript", fenceLanguageFromFileName("index.tsx")?.let(::fenceLanguageId))
        assertEquals("python", fenceLanguageFromFileName("script.py"))
        assertNull(fenceLanguageFromFileName("README"))
        assertNull(fenceLanguageFromFileName(null))
    }

    @Test
    fun `names scratch files after their language`() {
        assertEquals("snippet.ets", fenceScratchFileName("ets"))
        assertEquals("snippet.kt", fenceScratchFileName("kotlin"))
        assertEquals("snippet.txt", fenceScratchFileName(null))
        assertEquals("Main.kt", fenceScratchFileName("kotlin", "src/Main.kt"))
        assertEquals("Main.kt", fenceScratchFileName("kotlin", "src/Main"))
        assertEquals("Main.kt", fenceScratchFileName("kotlin", "Main.kt"))
        assertEquals("snippet.kt", fenceScratchFileName("kotlin", "Example"))
        assertEquals(".env", fenceScratchFileName("shell", ".env"))
    }
}
