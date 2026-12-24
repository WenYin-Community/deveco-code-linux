package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class TerminalOutputTailTest {
    @Test
    fun `keeps the bounded character tail and marks truncation`() {
        val output = projectTerminalTail(lines("0123456789", "abcdefghij"), maxChars = 12, maxLines = 200)

        assertEquals("9\nabcdefghij", output.text)
        assertTrue(output.truncated)
    }

    @Test
    fun `keeps only the bounded number of lines`() {
        val output = projectTerminalTail(lines("one", "two", "three"), maxChars = 200, maxLines = 2)

        assertEquals("two\nthree", output.text)
        assertTrue(output.truncated)
    }

    @Test
    fun `ignores trailing blank screen rows without claiming truncation`() {
        val output = projectTerminalTail(
            lines("result", "", "   ", ""),
            maxChars = 200,
            maxLines = 2,
            hasEarlierLines = false,
        )

        assertEquals("result", output.text)
        assertFalse(output.truncated)
    }

    @Test
    fun `does not split a soft-wrapped line with a newline`() {
        val output = projectTerminalTail(
            listOf(TextLine("prefix", wrapped = true), TextLine("suffix")),
            maxChars = 200,
            maxLines = 200,
        )

        assertEquals("prefixsuffix", output.text)
    }

    @Test
    fun `keeps a whole surrogate pair when the tail ends on it`() {
        val output = projectTerminalTail(lines("ab\uD83D\uDE00"), maxChars = 3, maxLines = 200)

        assertEquals("b\uD83D\uDE00", output.text)
        assertTrue(output.truncated)
    }

    @Test
    fun `drops an orphaned low surrogate instead of emitting broken text`() {
        val output = projectTerminalTail(lines("x\uD83D\uDE00y"), maxChars = 2, maxLines = 200)

        assertEquals("y", output.text)
        assertTrue(output.truncated)
    }

    @Test
    fun `returns an empty tail when only a split pair would fit`() {
        val output = projectTerminalTail(lines("x\uD83D\uDE00"), maxChars = 1, maxLines = 200)

        assertEquals("", output.text)
        assertTrue(output.truncated)
    }

    @Test
    fun `ignores trailing padding spaces of terminal rows`() {
        val output = projectTerminalTail(lines("hello     ", "world\t  "), maxChars = 200, maxLines = 200)

        assertEquals("hello\nworld", output.text)
        assertFalse(output.truncated)
    }

    @Test
    fun `removes jediterm wide character filler cells`() {
        assertEquals(
            "中文宽字符 😀",
            stripTerminalWideCharFillers("中\uE000文\uE000宽\uE000字\uE000符\uE000 \uD83D\uDE00"),
        )
        assertEquals("plain", stripTerminalWideCharFillers("plain"))
    }

    @Test
    fun `keeps an explicit selection instead of widening it to the screen tail`() {
        val output = projectTerminalSelection(
            "selected one\nselected two",
            maxChars = 200,
            maxLines = 200,
        )

        assertEquals("selected one\nselected two", output.text)
        assertFalse(output.truncated)
    }

    @Test
    fun `bounds an explicit selection by lines and characters`() {
        val byLines = projectTerminalSelection("one\ntwo\nthree", maxChars = 200, maxLines = 2)
        val byChars = projectTerminalSelection("0123456789", maxChars = 4, maxLines = 200)

        assertEquals("one\ntwo", byLines.text)
        assertTrue(byLines.truncated)
        assertEquals("0123", byChars.text)
        assertTrue(byChars.truncated)
    }

    @Test
    fun `does not split a surrogate pair at the selection character boundary`() {
        val output = projectTerminalSelection("abc\uD83D\uDE00tail", maxChars = 4, maxLines = 200)

        assertEquals("abc", output.text)
        assertTrue(output.truncated)
    }

    private fun lines(vararg text: String): List<TerminalTextLineView> = text.map(::TextLine)
}

private class TextLine(private val text: String, override val wrapped: Boolean = false) : TerminalTextLineView {
    override val length: Int get() = text.length

    override fun charAt(index: Int): Char = text[index]
}
