package org.deveco.code.session.model.prompt

import org.deveco.code.session.model.command.slashCommandName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PromptTest {
    @Test
    fun `text only prompt does not require materialization`() {
        val prompt = PromptDraft().apply { text = "fix the test" }.snapshot()

        assertFalse(prompt.requiresMaterialization)
    }

    @Test
    fun `file attachment does not require materialization`() {
        val prompt = PromptDraft().apply {
            addFileAttachment("/tmp/notes.txt", "notes.txt")
        }.snapshot()

        assertFalse(prompt.requiresMaterialization)
    }

    @Test
    fun `uncached image requires materialization`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image(
                    path = "/tmp/image.png",
                    name = "image.png",
                    mimeType = "image/png",
                ),
            ),
        )

        assertTrue(prompt.requiresMaterialization)
    }

    @Test
    fun `cached image does not require materialization`() {
        val prompt = Prompt(
            listOf(
                PromptPart.Image(
                    path = "/does/not/exist.png",
                    name = "prepared.png",
                    mimeType = "image/jpeg",
                    initialBase64Content = "AQID",
                ),
            ),
        )

        assertFalse(prompt.requiresMaterialization)
    }

    @Test
    fun `display text falls back to typed text without an expanded snapshot`() {
        val typed = Prompt(parts = listOf(PromptPart.Text("fix the test")))

        assertEquals("fix the test", typed.displayText)
    }

    @Test
    fun `expanded text snapshot is presentation only and outside prompt identity`() {
        val typed = Prompt(
            parts = listOf(PromptPart.Text("/review app")),
            expandedTextSnapshot = "Review the app and report findings",
        )

        assertEquals("/review app", typed.text)
        assertEquals("Review the app and report findings", typed.displayText)
        assertEquals(Prompt(listOf(PromptPart.Text("/review app"))), typed)
    }

    @Test
    fun `file context before slash keeps the command literal`() {
        val draft = PromptDraft().apply {
            addFileAttachment("/tmp/notes.txt", "notes.txt")
            text = "/compact"
        }

        val prompt = draft.snapshot()

        assertTrue(prompt.parts.first() is PromptPart.ResourceLink)
        assertEquals("", prompt.firstText)
        assertNull(slashCommandName(prompt.firstText))
        assertEquals("/compact", prompt.text)
    }

    @Test
    fun `text before file context remains the command block`() {
        val prompt = PromptDraft().apply {
            text = "/compact"
            addFileAttachment("/tmp/notes.txt", "notes.txt")
        }.snapshot()

        assertTrue(prompt.parts.first() is PromptPart.Text)
        assertEquals("compact", slashCommandName(prompt.firstText))
    }

    @Test
    fun `file-only prompt has no command text`() {
        val prompt = PromptDraft().apply {
            addFileAttachment("/tmp/notes.txt", "notes.txt")
        }.snapshot()

        assertEquals("", prompt.firstText)
        assertNull(slashCommandName(prompt.firstText))
    }
}
