package org.deveco.code.session.model.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandTemplateTest {

    @Test
    fun `slashCommandName extracts the first token`() {
        assertEquals("analyze", slashCommandName("/analyze crash.log"))
        assertEquals("compact", slashCommandName("  /compact"))
        assertEquals("review", slashCommandName("/review\ncheck line 42"))
    }

    @Test
    fun `slashCommandName returns null for non-invocations`() {
        assertNull(slashCommandName("analyze crash.log"))
        assertNull(slashCommandName("@src/Foo.ets\n\n/analyze crash.log"))
        assertNull(slashCommandName("/"))
        assertNull(slashCommandName(""))
    }

    @Test
    fun `edit disabled commands are recognized only as slash invocations`() {
        assertTrue(isEditDisabledSlashCommand("/compact"))
        assertTrue(isEditDisabledSlashCommand("  /new"))
        assertFalse(isEditDisabledSlashCommand("11@ /compact"))
        assertFalse(isEditDisabledSlashCommand("/compact-other"))
    }

    @Test
    fun `slashCommandArgs extracts the remainder`() {
        assertEquals("status", slashCommandArgs("/debug status"))
        assertEquals("clear", slashCommandArgs("/debug  clear"))
        assertEquals("crash.log", slashCommandArgs("/analyze crash.log"))
        assertEquals("line 42", slashCommandArgs("/review\nline 42"))
    }

    @Test
    fun `slashCommandArgs is empty for bare commands and plain text`() {
        assertEquals("", slashCommandArgs("/compact"))
        assertEquals("", slashCommandArgs("/debug"))
        assertEquals("", slashCommandArgs("plain text"))
    }

    @Test
    fun `expandCommandTemplate injects raw arguments at the ARGUMENTS marker`() {
        assertEquals(
            "Create AGENTS.md\n\nfocus on build docs",
            expandCommandTemplate("Create AGENTS.md\n\n\$ARGUMENTS", "focus on build docs"),
        )
    }

    @Test
    fun `expandCommandTemplate leaves an empty ARGUMENTS marker blank`() {
        // Mirrors the server: $ARGUMENTS becomes the raw (empty) string; the
        // send path trims the result to match the persisted text.
        assertEquals(
            "Create AGENTS.md\n\n",
            expandCommandTemplate("Create AGENTS.md\n\n\$ARGUMENTS", ""),
        )
    }

    @Test
    fun `expandCommandTemplate appends arguments when the body has no placeholder`() {
        assertEquals(
            "Summarize the repo\n\nextra guidance",
            expandCommandTemplate("Summarize the repo", "extra guidance"),
        )
        assertEquals(
            "Summarize the repo",
            expandCommandTemplate("Summarize the repo", "   "),
        )
    }

    @Test
    fun `expandCommandTemplate fills numbered placeholders and the last absorbs the rest`() {
        assertEquals(
            "a=one b=two three",
            expandCommandTemplate("a=\$1 b=\$2", "one two three"),
        )
        assertEquals(
            "a=one b=",
            expandCommandTemplate("a=\$1 b=\$2", "one"),
        )
    }

    @Test
    fun `expandCommandTemplate keeps quoted arguments together`() {
        assertEquals(
            "file=two words rest",
            expandCommandTemplate("file=\$1 \$2", "\"two words\" rest"),
        )
    }

    @Test
    fun `hasShellSubstitution detects server-executed inline shell`() {
        assertTrue(hasShellSubstitution("state: !`git status` done"))
        assertFalse(hasShellSubstitution("no shell here \$ARGUMENTS"))
    }

    @Test
    fun `stripShellSubstitutions deletes inline shell blocks`() {
        assertEquals("state:  done", stripShellSubstitutions("state: !`git status` done"))
        assertEquals("no shell here \$ARGUMENTS", stripShellSubstitutions("no shell here \$ARGUMENTS"))
    }

    @Test
    fun `expandCommandTemplate treats a degenerate zero placeholder as missing`() {
        // "$0" yields a negative index; JS would stringify undefined here, but
        // arbitrary skill bodies can contain "$0" and must not crash subList /
        // index access — the reverse matcher expands every loaded body.
        assertEquals("a= b=one", expandCommandTemplate("a=\$0 b=\$1", "one"))
        assertEquals("run  done", expandCommandTemplate("run \$0 done", "x"))
    }
}
